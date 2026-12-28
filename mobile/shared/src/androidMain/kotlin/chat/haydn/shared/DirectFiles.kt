package chat.haydn.shared

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Files in a chat between two people go straight from phone to phone when both are there. The first phone offers the
 * file in the chat, the other answers by itself, and the encrypted file goes over a WebRTC connection between them. Only
 * when the other phone says that it has the whole file, the message with its key follows. In every other case the file
 * goes over the servers, as always. Like in a call, both phones see each other's IP address, so this is off while somebody
 * hides theirs. It never goes through a call server.
 */
internal class DirectFiles(private val appContext: Context) {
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

    /** True once the other phone has the whole [file]. [offer] sends the connection details to it. */
    suspend fun send(conversationId: String, transferIdHex: String, file: ByteArray, addressServers: List<String>, answerMs: Long, offer: suspend (String) -> Unit): Boolean {
        val key = "$conversationId|$transferIdHex"
        val answer = CompletableDeferred<String>().also { answers[key] = it }
        val link = Link(addressServers)
        try {
            offer(link.describe(null) ?: return false)
            val sdp = withTimeoutOrNull(answerMs) { answer.await() }
            if (sdp.isNullOrEmpty() || !link.accept(sdp)) return false
            if (withTimeoutOrNull(CONNECT_MS) { link.open.await() } != true) return false
            return link.send(file)
        } finally {
            answers.remove(key)
            link.close()
        }
    }

    /** The file that was offered, if it arrives whole. [answer] sends the connection details back. */
    suspend fun receive(offer: EventKind.FileOffer, addressServers: List<String>, answerMs: Long, answer: suspend (String) -> Unit, keep: (ByteArray) -> Boolean): Boolean {
        val link = Link(addressServers)
        try {
            answer(link.describe(offer.sdp) ?: return false)
            if (withTimeoutOrNull(answerMs + CONNECT_MS) { link.open.await() } != true) return false
            val incoming = IncomingFile(offer.sizeBytes, offer.ciphertextSha256Hex)
            while (!incoming.isFull) {
                val part = withTimeoutOrNull(STALL_MS) { link.parts.receiveCatching().getOrNull() } ?: return false
                if (!incoming.add(part)) return false
            }
            val kept = incoming.checked()?.let(keep) == true
            link.say(kept)
            // The word is still on its way when the connection closes too early. The other phone closes it.
            withTimeoutOrNull(GOODBYE_MS) { link.closed.await() }
            return kept
        } finally {
            link.close()
        }
    }

    private inner class Link(addressServers: List<String>) {
        val open = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Unit>()
        val parts = Channel<ByteArray>(Channel.UNLIMITED)
        private val foundOutside = CompletableDeferred<Unit>()
        private val knowsServer = addressServers.isNotEmpty()
        private val connection: PeerConnection
        private val channel: DataChannel

        init {
            val servers = addressServers.map { PeerConnection.IceServer.builder("stun:$it").createIceServer() }
            val config = PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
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
                    parts.trySend(ByteArray(buffer.data.remaining()).also(buffer.data::get))
                }
            })
        }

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
            withTimeoutOrNull(if (knowsServer) ADDRESS_MS else OWN_ADDRESS_MS) { foundOutside.await() }
            return withContext(Dispatchers.IO) { connection.localDescription?.description }
        }

        suspend fun accept(sdp: String, type: SessionDescription.Type = SessionDescription.Type.ANSWER): Boolean =
            set { connection.setRemoteDescription(it, SessionDescription(type, sdp)) }

        suspend fun send(file: ByteArray): Boolean = withContext(Dispatchers.IO) {
            var at = 0
            var moved = System.nanoTime()
            var waiting = 0L
            while (at < file.size || channel.bufferedAmount() > 0) {
                if (closed.isCompleted) return@withContext false
                val buffered = channel.bufferedAmount()
                if (buffered < waiting) moved = System.nanoTime()
                waiting = buffered
                if (at < file.size && buffered < BUFFERED_BYTES) {
                    val length = minOf(PART_BYTES, file.size - at)
                    if (!channel.send(DataChannel.Buffer(ByteBuffer.wrap(file, at, length).slice(), true))) return@withContext false
                    at += length
                    waiting = channel.bufferedAmount()
                } else {
                    if (System.nanoTime() - moved > STALL_MS * 1_000_000) return@withContext false
                    delay(5)
                }
            }
            withTimeoutOrNull(STALL_MS) { parts.receiveCatching().getOrNull() }?.contentEquals(byteArrayOf(1)) == true
        }

        suspend fun say(kept: Boolean) = withContext(Dispatchers.IO) {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(if (kept) 1 else 0)), true))
        }

        /** Not on WebRTC's own thread, which it waits for. */
        fun close() {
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
        const val PART_BYTES = 16 * 1024
        const val BUFFERED_BYTES = 1024 * 1024L
    }
}

/** Collects one offered file. It takes no more than was offered, and only a file with the right hash counts. */
internal class IncomingFile(private val sizeBytes: Int, private val sha256Hex: String) {
    private val content = ByteArrayOutputStream()
    val isFull: Boolean get() = content.size() == sizeBytes

    fun add(part: ByteArray): Boolean {
        if (part.isEmpty() || content.size() + part.size > sizeBytes) return false
        content.write(part)
        return true
    }

    fun checked(): ByteArray? = content.toByteArray().takeIf { isFull && PlatformCrypto.sha256(it).toHexLower() == sha256Hex }
}

/** Whose phone is worth asking, and how much each contact may put on this one. */
internal class DirectTries(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val failedAt = HashMap<String, Long>()
    private val heardAt = HashMap<String, Long>()
    private val taken = HashMap<String, Pair<Long, Long>>()

    /** Something new came from the other phone, so it is there. */
    @Synchronized fun heard(conversationId: String) { heardAt[conversationId] = now() }

    @Synchronized fun failed(conversationId: String) { failedAt[conversationId] = now() }

    @Synchronized fun worked(conversationId: String) { failedAt.remove(conversationId) }

    /** After a failure not again for a while, so that not every file has to wait for a phone that is off. */
    @Synchronized fun worthTrying(conversationId: String): Boolean {
        val failed = failedAt[conversationId] ?: return true
        if (now() - failed > PAUSE_MS) return true
        return (heardAt[conversationId] ?: return false) > failed && now() - failed > SHORT_PAUSE_MS
    }

    /** Without a limit, one contact could push out the files of all others. */
    @Synchronized fun mayTake(conversationId: String, bytes: Int): Boolean {
        val (since, before) = taken[conversationId]?.takeIf { now() - it.first < DAY_MS } ?: (now() to 0L)
        if (before + bytes > BYTES_PER_DAY) return false
        taken[conversationId] = since to before + bytes
        return true
    }

    companion object {
        const val PAUSE_MS = 10 * 60_000L
        const val SHORT_PAUSE_MS = 60_000L
        const val DAY_MS = 24 * 60 * 60_000L
        const val BYTES_PER_DAY = 100L * 1024 * 1024
    }
}

private fun AndroidHaydnBetaController.maySendDirectly(conversationId: String): Boolean {
    val app = bundle.appState
    val chat = app.conversations.firstOrNull { it.id == conversationId } ?: return false
    val meta = bundle.conversationMeta[conversationId] ?: return false
    return !app.callsHideIp && !chat.isGroup && !chat.groupOnly && conversationId !in bundle.smallGroups &&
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

/** Gives the other phone the encrypted [file] without a server. False if that didn't work: then it has to be uploaded. */
internal suspend fun AndroidHaydnBetaController.sendDirectly(conversationId: String, objectIdHex: String, file: ByteArray, sha256Hex: String): Boolean {
    val direct = directFiles
    val turn = stateStore.directFiles.turn
    if (!maySendDirectly(conversationId) || file.size > HttpRelayClient.MAX_BLOB_BYTES) return false
    return direct.sending.withLock {
        // Without servers there is no other way, so it's always worth trying.
        val withoutServers = urgentTx { bundle.conversationMeta[conversationId]?.let { goesOnWithoutServers(it) } == true }
        if (!withoutServers && !direct.tries.worthTrying(conversationId)) return@withLock false
        val arrived = try {
            val transferId = PlatformCrypto.randomBytes(16).toHexLower()
            val servers = addressServersForFiles(withoutServers) ?: return@withLock false
            suspend fun send() = direct.send(conversationId, transferId, file, servers, if (withoutServers) DirectFiles.ANSWER_FROM_NODES_MS else DirectFiles.ANSWER_MS) { sdp ->
                sendFileWord(conversationId, EventKind.FileOffer(transferId, objectIdHex, file.size, sha256Hex, sdp))
            }
            if (withoutServers) whileReadingNodes(conversationId, ::send) else send()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        // This phone's copy is the only other one.
        val kept = arrived && withContext(Dispatchers.IO) { stateStore.directFiles.run { put("file:$objectIdHex", file, turn); has("file:$objectIdHex") } }
        if (kept) direct.tries.worked(conversationId) else direct.tries.failed(conversationId)
        if (testBuild) android.util.Log.i("HaydnDirect", if (kept) "sent ${file.size} bytes" else "goes over the servers")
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
            try {
                if (!direct.tries.mayTake(conversationId, offer.sizeBytes)) return@runCatching
                // Connecting begins before the answer is sent, and already shows this phone's address.
                urgentTx { ensureAuthorizedForCall(conversationId) }
                val withoutServers = urgentTx { bundle.conversationMeta[conversationId]?.let { goesOnWithoutServers(it) } == true }
                val servers = addressServersForFiles(withoutServers) ?: return@runCatching
                val arrived = direct.receive(offer, servers, if (withoutServers) ANSWER_TAKEN_FROM_NODES_MS else DirectFiles.ANSWER_MS, ::answer) { file ->
                    val name = "file:${offer.objectId}"
                    stateStore.directFiles.put(name, file, turn)
                    stateStore.directFiles.has(name)
                }
                if (testBuild) android.util.Log.i("HaydnDirect", if (arrived) "received ${offer.sizeBytes} bytes" else "an offered file didn't arrive")
            } finally {
                direct.receiving.unlock()
            }
        }.onFailure { if (it is CancellationException) throw it }
    }
}

private const val OFFER_MS = 60_000L
private const val READ_NODES_EVERY_MS = 1_500L
/** The phone that sent the offer looks for the answer all the time. */
private const val ANSWER_TAKEN_FROM_NODES_MS = 20_000L
