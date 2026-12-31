package chat.haydn.shared

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Files in a chat between two people go straight from phone to phone when both are there. The first phone offers the
 * file in the chat, the other answers by itself, and the encrypted file goes over a WebRTC connection between them. Only
 * when the other phone says that it has the whole file, the message with its key follows. In every other case the file
 * goes over the servers, as always. Like in a call, both phones see each other's IP address, so this is off while somebody
 * hides theirs, and it ends if somebody begins to. It never goes through a call server. For large files there is `PassedOn.kt` then.
 */
internal class DirectFiles(private val appContext: Context, private val ways: DirectWays) {
    /** What the other phones answered, by chat and offer. */
    private val answers = ConcurrentHashMap<String, CompletableDeferred<String>>()
    val tries = DirectTries()
    /** One after the other, so that several photos don't slow each other down. */
    val sending = Mutex()
    val receiving = Mutex()
    /** The chat whose nodes are read all the time now, because a file waits for an answer there while no server answers. */
    @Volatile var chatOnNodes: String? = null

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).setEnableInternalTracer(false).createInitializationOptions(),
        )
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    fun answered(conversationId: String, transferIdHex: String, sdp: String) {
        answers["$conversationId|$transferIdHex"]?.complete(sdp)
    }

    /**
     * The pieces of a file that the other phone doesn't have yet: it says so first, and then once for each piece that
     * it kept. At most [PIECES_AHEAD] are on their way, so neither phone needs much memory.
     */
    suspend fun sendPieces(
        conversationId: String, transferIdHex: String, count: Int, addressServers: List<String>,
        offer: suspend (String) -> Unit, piece: (Int) -> ByteArray?, moved: (through: Int) -> Unit = {}, answerMs: Long = ANSWER_MS,
        /** The other phone is there, but doesn't want the file now. */
        refused: () -> Unit = {},
    ): Boolean {
        val key = "$conversationId|$transferIdHex"
        val answer = CompletableDeferred<String>().also { answers[key] = it }
        val link = linkTo(conversationId, addressServers) ?: return false.also { answers.remove(key) }
        // Which pieces it has, and one word for each that it kept.
        link.arriving.expect((count + 7) / 8 + count.toLong())
        try {
            offer(link.describe(null) ?: return false)
            val sdp = withTimeoutOrNull(answerMs) { answer.await() }
            if (sdp?.isEmpty() == true) refused()
            if (sdp.isNullOrEmpty() || !link.accept(sdp)) return false
            if (withTimeoutOrNull(CONNECT_MS) { link.open.await() } != true) return false
            val missing = link.next()?.takeIf { it.size == (count + 7) / 8 }?.let { PieceMap(count, it).missing } ?: return false
            var through = count - missing.size
            var ahead = 0
            suspend fun kept(): Boolean = (link.next()?.contentEquals(KEPT) == true).also { if (it) { ahead--; through++ } }
            for (index in missing) {
                if (ahead == PIECES_AHEAD && !kept()) return false
                val sealed = piece(index) ?: return false
                for (part in PieceParts.split(index, sealed)) if (!link.stream(part)) return false
                ahead++
                moved(through)
            }
            while (ahead > 0) if (!kept()) return false
            return true
        } finally {
            answers.remove(key)
            link.close()
        }
    }

    /**
     * The other side of [sendPieces]. [had] are the pieces that are here already. After each piece, [goesOn] hears which ones
     * are still missing, and can stop there.
     */
    suspend fun receivePieces(
        conversationId: String, offered: String, file: FileParts, had: PieceMap, addressServers: List<String>,
        answer: suspend (String) -> Unit, keep: (Int, ByteArray) -> Boolean, moved: (through: Int) -> Unit = {}, answerMs: Long = ANSWER_MS,
        goesOn: suspend (missing: List<Int>) -> Boolean = { true },
        /** Hears at the end how many bytes really came, whatever they were. */
        came: (Long) -> Unit = {},
    ): Boolean {
        val link = linkTo(conversationId, addressServers) ?: return false
        val missing = had.missing
        link.arriving.expect(PieceParts.bytesFor(file, missing))
        try {
            answer(link.describe(offered) ?: return false)
            if (withTimeoutOrNull(answerMs + CONNECT_MS) { link.open.await() } != true) return false
            if (!link.stream(had.toBytes())) return false
            if (!takeAll(file, missing, link::next, { index, sealed -> keep(index, sealed) && link.stream(KEPT) }, moved, goesOn)) return false
            // The last word is still on its way when the connection closes too early. The other phone closes it.
            withTimeoutOrNull(GOODBYE_MS) { link.closed.await() }
            return true
        } finally {
            link.close()
            came(link.arriving.all)
        }
    }

    /** Null if this phone hides its address from that chat. */
    private fun linkTo(conversationId: String, addressServers: List<String>): Link? {
        val link = Link(addressServers)
        link.way = ways.begin(conversationId, link::cut) ?: return null.also { link.close() }
        return link
    }

    private inner class Link(addressServers: List<String>) {
        var way: DirectWays.Open? = null
        private var isClosed = false
        val open = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Unit>()
        private val parts = Channel<ByteArray>(Channel.UNLIMITED)
        val arriving = ArrivingBytes(MOST_WAITING_BYTES)
        private val foundOutside = CompletableDeferred<Unit>()
        private val looksOutsideMs = if (addressServers.isNotEmpty()) ADDRESS_MS else OWN_ADDRESS_MS
        private val connection: PeerConnection
        private val channel: DataChannel

        init {
            val servers = addressServers.map { PeerConnection.IceServer.builder("stun:$it").createIceServer() }
            val config = PeerConnection.RTCConfiguration(servers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            connection = checkNotNull(factory.createPeerConnection(config, Watcher())) { "no connection" }
            // Both sides know it without asking, so nobody can open another one.
            channel = connection.createDataChannel("file", DataChannel.Init().apply { negotiated = true; id = 0 })
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(before: Long) = Unit
                override fun onStateChange() {
                    when (channel.state()) {
                        DataChannel.State.OPEN -> open.complete(true)
                        DataChannel.State.CLOSED -> ended()
                        else -> Unit
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    val size = buffer.data.remaining()
                    // The other phone waits for this one to keep things. One that doesn't could fill the memory, or use up mobile data.
                    if (!arriving.came(size)) return ended()
                    parts.trySend(ByteArray(size).also(buffer.data::get))
                }
            })
        }

        private suspend fun nextPart(): ByteArray? = parts.receiveCatching().getOrNull()?.also { arriving.looked(it.size) }

        private fun ended() {
            open.complete(false)
            closed.complete(Unit)
            parts.close()
        }

        /** An offer, or the answer to [offered], with every address this phone has. One message instead of many. */
        suspend fun describe(offered: String?): String? {
            if (offered != null && !accept(offered, SessionDescription.Type.OFFER)) return null
            val mine = made { if (offered == null) connection.createOffer(it, MediaConstraints()) else connection.createAnswer(it, MediaConstraints()) } ?: return null
            if (!set { connection.setLocalDescription(it, mine) }) return null
            withTimeoutOrNull(looksOutsideMs) { foundOutside.await() }
            if (closed.isCompleted) return null
            return withContext(Dispatchers.IO) { connection.localDescription?.description }
        }

        suspend fun accept(sdp: String, type: SessionDescription.Type = SessionDescription.Type.ANSWER): Boolean =
            set { connection.setRemoteDescription(it, SessionDescription(type, sdp)) }

        /** What the other phone says next, null if it stopped. */
        suspend fun next(): ByteArray? = withTimeoutOrNull(STALL_MS) { nextPart() }

        /** One part after the other, as fast as the connection takes them. */
        suspend fun stream(part: ByteArray): Boolean {
            var moved = System.nanoTime()
            var waiting = channel.bufferedAmount()
            while (waiting >= BUFFERED_BYTES) {
                if (closed.isCompleted || System.nanoTime() - moved > STALL_MS * 1_000_000) return false
                delay(5)
                val now = channel.bufferedAmount()
                if (now < waiting) moved = System.nanoTime()
                waiting = now
            }
            return !closed.isCompleted && channel.send(DataChannel.Buffer(ByteBuffer.wrap(part), true))
        }

        /** Whoever uses this link still has to [close] it. */
        @Synchronized fun cut() {
            ended()
            if (!isClosed) runCatching { connection.close() }
        }

        /** Not on WebRTC's own thread, which it waits for. */
        @Synchronized fun close() {
            if (isClosed) return
            isClosed = true
            way?.let(ways::over)
            ended()
            runCatching { channel.unregisterObserver() }
            runCatching { channel.close() }
            runCatching { channel.dispose() }
            runCatching { connection.dispose() }
        }

        private suspend fun made(make: (SdpObserver) -> Unit): SessionDescription? {
            val done = CompletableDeferred<SessionDescription?>()
            make(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) { done.complete(sdp) }
                override fun onCreateFailure(error: String?) { done.complete(null) }
                override fun onSetSuccess() = Unit
                override fun onSetFailure(error: String?) = Unit
            })
            return done.await()
        }

        private suspend fun set(set: (SdpObserver) -> Unit): Boolean {
            val done = CompletableDeferred<Boolean>()
            set(object : SdpObserver {
                override fun onSetSuccess() { done.complete(true) }
                override fun onSetFailure(error: String?) { done.complete(false) }
                override fun onCreateSuccess(sdp: SessionDescription) = Unit
                override fun onCreateFailure(error: String?) = Unit
            })
            return done.await()
        }

        private inner class Watcher : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                if (" typ srflx" in candidate.sdp.orEmpty()) foundOutside.complete(Unit)
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) ended()
            }
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
        }
    }

    companion object {
        /** How long an answer may take to come back. */
        const val ANSWER_MS = 5_000L
        /** Over Quilibrium nodes alone. A phone that has another chat open looks there every 15 seconds. */
        const val ANSWER_FROM_NODES_MS = 45_000L
        /** How long finding an address outside the own network may take. */
        const val ADDRESS_MS = 1_500L
        const val OWN_ADDRESS_MS = 400L
        const val CONNECT_MS = 5_000L
        /** Nothing moves any more. */
        const val STALL_MS = 8_000L
        const val GOODBYE_MS = 3_000L
        const val BUFFERED_BYTES = 1024 * 1024L
        private const val PIECES_AHEAD = 3
        private const val MOST_WAITING_BYTES = (PIECES_AHEAD + 1) * 4L * 1024 * 1024
        private val KEPT = byteArrayOf(1)
    }
}

/** Puts the [missing] pieces together from what [next] gives. False if it ends too early, or if [goesOn] says no after a piece. */
internal suspend fun takeAll(
    file: FileParts, missing: List<Int>, next: suspend () -> ByteArray?, keep: suspend (Int, ByteArray) -> Boolean,
    moved: (through: Int) -> Unit, goesOn: suspend (missing: List<Int>) -> Boolean,
): Boolean {
    val incoming = PieceParts(file, missing)
    var through = 0
    while (!incoming.isDone) {
        val (index, sealed) = incoming.add(next() ?: return false) ?: continue
        if (!keep(index, sealed)) return false
        moved(++through)
        if (!incoming.isDone && !goesOn(missing.drop(through))) return false
    }
    return true
}

/** One offered file. Its key comes later, but the list in its first part says what all others have to be. */
internal class IncomingFile(private val offer: EventKind.FileOffer, kept: (Int) -> ByteArray?) {
    val pieces = requireNotNull(FilePieces.of(offer.sizeBytes.toLong())) { "Not the size of a file" }
    private var list: FilePieces.PieceList? = null

    /** What came before a break, or from a server. */
    val had = PieceMap(pieces.count).also { map -> for (part in 0 until pieces.count) if (kept(part)?.let { isRight(part, it) } == true) map.add(part) }

    fun isRight(part: Int, sealed: ByteArray): Boolean =
        if (part == 0) pieces.listIn(sealed, offer.ciphertextSha256Hex)?.also { list = it } != null else list?.has(part, sealed) == true
}

/** Whose phone is worth asking. */
internal class DirectTries(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val failedAt = HashMap<String, Long>()
    private val heardAt = HashMap<String, Long>()
    /** When the other phone said no, and to how many bytes. */
    private val refused = HashMap<String, Pair<Long, Int>>()

    /** Something new came from the other phone, so it is there. */
    @Synchronized fun heard(conversationId: String) { heardAt[conversationId] = now() }

    @Synchronized fun failed(conversationId: String) { failedAt[conversationId] = now() }

    @Synchronized fun worked(conversationId: String) { failedAt.remove(conversationId) }

    /** The other phone is there, but on mobile data. */
    @Synchronized fun refused(conversationId: String, bytes: Int) {
        val before = refused[conversationId]?.takeIf { now() - it.first <= PAUSE_MS }
        refused[conversationId] = now() to minOf(bytes, before?.second ?: bytes)
    }

    /** After a failure not again for a while, so that not every file has to wait for a phone that is off or says no. */
    @Synchronized fun worthTrying(conversationId: String, bytes: Int): Boolean {
        refused[conversationId]?.let { (at, size) -> if (bytes >= size && now() - at <= PAUSE_MS) return false }
        val failed = failedAt[conversationId] ?: return true
        if (now() - failed > PAUSE_MS) return true
        return (heardAt[conversationId] ?: return false) > failed && now() - failed > SHORT_PAUSE_MS
    }

    companion object {
        const val PAUSE_MS = 10 * 60_000L
        const val SHORT_PAUSE_MS = 60_000L
    }
}

private fun AndroidHaydnBetaController.maySendDirectly(conversationId: String): Boolean {
    val app = bundle.appState
    val chat = app.conversations.firstOrNull { it.id == conversationId } ?: return false
    val meta = bundle.conversationMeta[conversationId] ?: return false
    return !hidesAddressIn(conversationId) && !chat.isGroup && conversationId !in bundle.smallGroups &&
        meta.enrollmentComplete && !meta.egressFenced && meta.peerAccountIdHex !in bundle.blockedAccounts &&
        // Another device of this account would only find it on the servers.
        app.linkedDevices.none { !it.isCurrentDevice }
}

private suspend fun AndroidHaydnBetaController.sendFileWord(conversationId: String, kind: EventKind) = urgentTx {
    // As for a call: nobody hears this phone's address whose account wasn't checked, or after the switch was turned on.
    val meta = ensureAuthorizedForCall(conversationId)
    check(maySendDirectly(conversationId)) { "not directly" }
    enqueueAndTransmitControlEvent(
        meta,
        HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind),
    )
}

/** Gives the other phone the encrypted file without a server. False if that didn't work: then it has to be uploaded. */
internal suspend fun AndroidHaydnBetaController.sendDirectly(conversationId: String, sealed: SealedFile): Boolean {
    val direct = directFiles
    val turn = stateStore.directFiles.turn
    val file = sealed.file
    if (!maySendDirectly(conversationId) || file.sizeBytes > EventKind.FileOffer.MAX_BYTES) return false
    return direct.sending.withLock {
        // Without servers there is no other way, so it's always worth trying.
        val withoutServers = urgentTx { bundle.conversationMeta[conversationId]?.let { goesOnWithoutServers(it) } == true }
        if (!withoutServers && !direct.tries.worthTrying(conversationId, file.sizeBytes.toInt())) return@withLock false
        var saidNo = false
        val arrived = try {
            val transferId = PlatformCrypto.randomBytes(16).toHexLower()
            val servers = addressServersForFiles(conversationId) ?: return@withLock false
            suspend fun send() = direct.sendPieces(
                conversationId, transferId, sealed.parts.size, servers,
                offer = { sdp -> sendFileWord(conversationId, EventKind.FileOffer(transferId, file.id, file.sizeBytes.toInt(), file.listHash, sdp)) },
                piece = { sealed.parts[it] },
                answerMs = if (withoutServers) DirectFiles.ANSWER_FROM_NODES_MS else DirectFiles.ANSWER_MS,
                refused = { saidNo = true },
            )
            if (withoutServers) whileReadingNodes(conversationId, ::send) else send()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        // This phone's copy is the only other one.
        val kept = arrived && withContext(Dispatchers.IO) { stateStore.directFiles.keep(sealed, turn) }
        when {
            kept -> direct.tries.worked(conversationId)
            saidNo -> direct.tries.refused(conversationId, file.sizeBytes.toInt())
            else -> direct.tries.failed(conversationId)
        }
        if (testBuild) android.util.Log.i("HaydnDirect", if (kept) "sent ${file.sizeBytes} bytes" else "goes over the servers")
        kept
    }
}

/** Looks for the answer of the other phone more often than usual, as during a call. */
private suspend fun AndroidHaydnBetaController.whileReadingNodes(conversationId: String, send: suspend () -> Boolean): Boolean = coroutineScope {
    directFiles.chatOnNodes = conversationId
    val reading = launch {
        while (true) {
            syncNowInternal()
            delay(READ_NODES_EVERY_MS)
        }
    }
    try {
        send()
    } finally {
        directFiles.chatOnNodes = null
        reading.cancel()
    }
}

/** For a file from [conversationId] that nobody opened. */
internal fun AndroidHaydnBetaController.comesUnopened(conversationId: String, sizeBytes: Long) =
    ComesUnopened(conversationId, sizeBytes, { NetworkWatch.isMetered }, PlatformCrypto::nowEpochMillis) { change ->
        urgentTx { change(bundle.cameToday)?.also { commitBundle(bundle.copy(cameToday = it)) } }
    }

/** Another phone offers a file. This one answers by itself, or says that the servers should have it. */
internal fun AndroidHaydnBetaController.onFileOffer(conversationId: String, offer: EventKind.FileOffer, createdAtMs: Long) {
    // One from before this phone was there again.
    if (kotlin.math.abs(PlatformCrypto.nowEpochMillis() - createdAtMs) > OFFER_MS) return
    controllerScope.launch {
        runCatching {
            val direct = directFiles
            val turn = stateStore.directFiles.turn
            suspend fun answer(sdp: String) = sendFileWord(conversationId, EventKind.FileAnswer(offer.transferIdHex, sdp))
            if (!maySendDirectly(conversationId) || !direct.receiving.tryLock()) return@runCatching
            val unopened = comesUnopened(conversationId, offer.sizeBytes.toLong())
            var came = 0L
            try {
                val incoming = IncomingFile(offer) { stateStore.keptPart(offer.objectId, it) }
                if (!unopened.may(PieceParts.bytesFor(incoming.pieces, incoming.had.missing))) {
                    answer("")
                    return@runCatching
                }
                // Connecting begins before the answer is sent, and already shows this phone's address.
                urgentTx { ensureAuthorizedForCall(conversationId) }
                val withoutServers = urgentTx { bundle.conversationMeta[conversationId]?.let { goesOnWithoutServers(it) } == true }
                val servers = addressServersForFiles(conversationId) ?: return@runCatching
                val arrived = direct.receivePieces(
                    conversationId, offer.sdp, incoming.pieces, incoming.had, servers, ::answer,
                    keep = { part, sealed ->
                        val name = partName(offer.objectId, part)
                        incoming.isRight(part, sealed) && stateStore.directFiles.run { put(name, sealed, turn); has(name) }
                    },
                    answerMs = if (withoutServers) ANSWER_TAKEN_FROM_NODES_MS else DirectFiles.ANSWER_MS,
                    goesOn = { missing -> unopened.may(PieceParts.bytesFor(incoming.pieces, missing)) },
                    came = { came = it },
                )
                if (testBuild) android.util.Log.i("HaydnDirect", if (arrived) "received ${offer.sizeBytes} bytes" else "an offered file didn't arrive")
            } finally {
                direct.receiving.unlock()
                withContext(NonCancellable) { unopened.ended(came) }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }
}

private const val OFFER_MS = 60_000L
private const val READ_NODES_EVERY_MS = 1_500L
/** The phone that sent the offer looks for the answer all the time. */
private const val ANSWER_TAKEN_FROM_NODES_MS = 20_000L
