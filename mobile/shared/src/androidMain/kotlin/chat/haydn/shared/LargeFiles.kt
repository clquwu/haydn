package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/*
 * Files over 7 MB. The message with the key comes first, and the file follows in encrypted pieces: up to 50 MB as every other
 * file (`FilePieces.kt`), and larger ones as in `LargeFileFormat.kt`.
 *
 * - Up to [LargeFileFormat.MOST_ON_SERVERS], straight from phone to phone if both are there, and otherwise over the servers.
 * - Anything larger, or when the servers have no room, only from phone to phone. It waits on the sender's phone until both
 *   are online. The other person decides whether they want it.
 * - What broke off goes on with the pieces that are still missing.
 * - If one of the two hides their IP address, a server passes the pieces on, see `PassedOn.kt`.
 *
 * Smaller files, photos and voice notes that neither the other phone nor a server took come in the same way. Their messages
 * look as always, see [putAside].
 */

/** What this phone knows of a large file. The pieces are in [AndroidEncryptedStateStore.largeFiles]. */
@Serializable
data class LargeFile(
    val id: String,
    val chat: String,
    val message: String,
    val mine: Boolean,
    val sizeBytes: Long,
    val keyHex: String,
    /** The SHA-256 of the list in its first piece. Null for one that is too large for servers. */
    val listHash: String? = null,
    /** The user asked for it. */
    val wanted: Boolean = false,
    /** Nobody asked for it, but it began to come and then stopped. On Wi-Fi it goes on by itself. */
    val begun: Boolean = false,
    /** Everything is here, or on the other phone if it is [mine]. */
    val done: Boolean = false,
    /** Which servers have it. Empty for one that only goes from phone to phone. */
    val servers: List<String> = emptyList(),
    /** Nobody has it any more. */
    val gone: Boolean = false,
    val expiresAtMs: Long? = null,
    val createdAtMs: Long = 0,
    /** When the other phone was last asked for it. The question waits there, so that isn't needed often. */
    val askedAtMs: Long = 0,
    /** How many pieces were here then, and how often it was asked since the last new one. See [AskAgain]. */
    val askedWith: Int = 0,
    val quietAsks: Int = 0,
    /** The servers pass on no more of it before. */
    val laterAtMs: Long = 0,
    /** The message shows it like any other photo, file or voice note. */
    val comesLater: Boolean = false,
    /** If it didn't arrive until then, nobody waits for it any more. */
    val waitsUntilMs: Long? = null,
) {
    internal val isStillComing: Boolean get() = comesLater && !mine && !done && !gone

    internal fun isOver(nowMs: Long): Boolean = expiresAtMs != null && expiresAtMs <= nowMs || !done && waitsUntilMs != null && waitsUntilMs <= nowMs

    internal val shape: FileParts get() = if (sizeBytes <= LargeFileFormat.MOST_ON_SERVERS) checkNotNull(FilePieces.of(sizeBytes)) else LargeFileFormat.partsOf(sizeBytes)
    val pieces: Int get() = shape.count

    /** Whether this phone should get the rest of it now. */
    internal fun isAwaited(isMetered: Boolean = NetworkWatch.isMetered): Boolean = !mine && !done && (wanted || begun && !isMetered)
}

/** Opens the pieces of one large file, and says whether one is right before this phone keeps it. [kept] are those that it has. */
internal class LargeFilePieces(private val file: LargeFile, private val kept: (Int) -> ByteArray?, private val chatName: String = file.chat) {
    private val withList = file.listHash?.let { FilePieces.of(file.sizeBytes) }
    @Volatile private var list: FilePieces.PieceList? = null

    private fun list(): FilePieces.PieceList? = list ?: kept(0)?.let(::listIn)
    private fun listIn(first: ByteArray) = withList?.listIn(first, checkNotNull(file.listHash))?.also { list = it }

    fun isRight(index: Int, sealed: ByteArray): Boolean = when {
        // In a chat between two people nobody else has the key, so there it is enough that it opens.
        withList == null -> open(index, sealed)?.fill(0) != null
        index == 0 -> listIn(sealed) != null
        else -> list()?.has(index, sealed) == true
    }

    fun open(index: Int, sealed: ByteArray): ByteArray? {
        val key = file.keyHex.hexToBytes()
        try {
            return if (withList == null) LargeFileFormat.open(key, chatName, file.id, index, file.sizeBytes, sealed)
            else list()?.open(key, chatName, file.id, index, sealed)
        } finally {
            key.fill(0)
        }
    }
}

private fun AndroidHaydnBetaController.piecesOf(file: LargeFile) = LargeFilePieces(file, { stateStore.largeFiles.get(pieceName(file.id, it)) }, bundle.nameOf(file.chat))

/** Large files that are sent or fetched right now. */
internal class LargeFileWork {
    /** How many percent are through, by message. */
    val moving = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val places = Semaphore(MOST_AT_ONCE)
    private val busy = ConcurrentHashMap.newKeySet<String>()
    val triedAtMs = ConcurrentHashMap<String, Long>()
    private val failures = ConcurrentHashMap<String, Int>()
    /** When this phone asked for a file, since the app started. */
    private val askedAtMs = ConcurrentHashMap<String, Long>()
    private val saidReady = ConcurrentHashMap.newKeySet<String>()
    /** Files that this phone sends through a server right now. */
    val passing = ConcurrentHashMap<String, Passing>()

    /** One transfer for each file at a time. Null if there is one. */
    suspend fun <T> alone(id: String, message: String, work: suspend () -> T): T? {
        if (!synchronized(this) { busy.add(id) }) return null
        try {
            return work()
        } finally {
            busy.remove(id)
            moving.update { it - message }
        }
    }

    /** For everything but the first copy. [work] doesn't start if [MOST_AT_ONCE] others run. */
    suspend fun <T> among(work: suspend () -> T): T? {
        if (!places.tryAcquire()) return null
        try {
            return work()
        } finally {
            places.release()
        }
    }

    fun isBusy(id: String) = id in busy
    fun isMoving() = busy.isNotEmpty()

    /** How long to wait before asking again right away, null if that was often enough. Then this phone takes no more offers for a while. */
    fun brokeOff(id: String): Long? = (failures.merge(id, 1, Int::plus) ?: 1).takeIf { it <= MOST_FAILURES }?.let { 2_000L * it }
    fun hasGivenUp(id: String) = (failures[id] ?: 0) > MOST_FAILURES
    fun isBetter(id: String) { failures.remove(id) }

    fun asks(id: String, nowMs: Long, isRound: Boolean) {
        askedAtMs[id] = nowMs
        if (isRound) saidReady -= id
    }
    fun wasAsked(id: String) = askedAtMs.containsKey(id)
    /** Transfers, and questions that may still be answered. */
    fun underWay(nowMs: Long): Set<String> = busy + askedAtMs.filterValues { nowMs - it in 0 until FRESH_MS }.keys
    fun isOver(id: String) { askedAtMs.computeIfPresent(id) { _, at -> at - FRESH_MS } }
    /** The other phone says that it's there now. That counts once for each question, or two phones could go on like this forever. */
    fun mayBeReady(id: String): Boolean = !isBusy(id) && !hasGivenUp(id) && saidReady.add(id)

    private var kept: Set<String>? = null

    /** Calls [prune] if the files that have to stay are others than last time, and never while a new one is written. */
    @Synchronized fun keepOnly(ids: Set<String>, prune: () -> Unit) {
        if (ids == kept || busy.isNotEmpty()) return
        prune()
        kept = ids
    }
    fun moved(file: LargeFile, pieces: Int) = moving.update { it + (file.message to (pieces * 100L / file.pieces).toInt().coerceIn(0, 99)) }

    private companion object {
        const val MOST_AT_ONCE = AskAgain.MOST_AT_ONCE
        const val MOST_FAILURES = 5
    }
}

private const val KEEP_FREE_BYTES = 200L * 1024 * 1024
internal const val FRESH_MS = 60_000L
private const val TRY_AGAIN_MS = 15 * 60_000L
private const val MESSAGE_FIRST_MS = 30_000L

internal fun AndroidHaydnBetaController.tell(what: String) {
    if (testBuild) android.util.Log.i("HaydnLarge", what)
}

internal fun pieceName(id: String, index: Int) = "large:$id:$index"

internal fun PersistedBetaBundle.withLargeFile(id: String, change: (LargeFile) -> LargeFile): PersistedBetaBundle {
    val file = largeFiles[id] ?: return this
    val next = change(file)
    return if (next == file) this else copy(largeFiles = largeFiles + (id to next))
}

/** Without those whose message is gone. Their pieces go with [AndroidHaydnBetaController.tendLargeFiles]. */
internal fun PersistedBetaBundle.withoutLargeFiles(gone: (LargeFile) -> Boolean): PersistedBetaBundle {
    val left = largeFiles.filterValues { !gone(it) }
    return if (left.size == largeFiles.size) this else copy(largeFiles = left)
}

/** What the screen says about each large file, by message. */
internal fun PersistedBetaBundle.largeFileViews(nowMs: Long): Map<String, LargeFileView> = largeFiles.values.associate { file ->
    val state = when {
        file.done -> if (file.mine) LargeFileState.ARRIVED else LargeFileState.HERE
        file.gone -> LargeFileState.GONE
        file.mine && file.servers.isNotEmpty() -> LargeFileState.ON_SERVERS
        // From there it loads like any other.
        file.comesLater && file.servers.isNotEmpty() -> LargeFileState.ON_SERVERS
        !file.mine && !file.wanted -> LargeFileState.OFFERED
        // Less than that is only a server that didn't take it.
        file.laterAtMs - nowMs > TRY_AGAIN_MS -> LargeFileState.WAITS_FOR_TOMORROW
        else -> LargeFileState.WAITS
    }
    file.message to LargeFileView(state, file.mine)
}

// --- Sending ---

/** A photo to view once doesn't wait longer than a server would keep it. */
private const val ONCE_WAITS_FOR_MS = 7L * 24 * 3_600_000

/** What both phones note of a file that comes later. */
internal fun ChatFile.asLater(chat: String, message: String, mine: Boolean, expiresAtMs: Long?, atMs: Long, isOnce: Boolean) = LargeFile(
    id, chat, message, mine, sizeBytes, keyHex, listHash, begun = !mine, expiresAtMs = expiresAtMs, createdAtMs = atMs,
    comesLater = true, waitsUntilMs = if (isOnce) atMs + ONCE_WAITS_FOR_MS else null,
)

/**
 * Sends the message of a file with [send], which saves the change that it gets in the same step. If nobody took the file yet,
 * it waits encrypted on this phone until the other one or a server does. Call it in a turn, so that nothing cleans up in between.
 */
internal suspend fun AndroidHaydnBetaController.putAside(
    chat: String, message: String, brought: BroughtFile, expiresAtMs: Long?, atMs: Long, isOnce: Boolean = false,
    send: suspend ((PersistedBetaBundle) -> PersistedBetaBundle) -> Result<Unit>,
) {
    val sealed = brought.waiting ?: return send { it }.getOrThrow()
    val store = stateStore.largeFiles
    val turn = store.turn
    val entry = sealed.file.asLater(chat, message, mine = true, expiresAtMs, atMs, isOnce)
    try {
        require(stateStore.freeBytes() > entry.sizeBytes + KEEP_FREE_BYTES) { HaydnErrorCopy.PHONE_FULL }
        sealed.parts.forEachIndexed { index, part ->
            store.put(pieceName(entry.id, index), part, turn)
            if (!store.has(pieceName(entry.id, index))) error(HaydnErrorCopy.PHONE_FULL)
        }
        send { it.copy(largeFiles = it.largeFiles + (entry.id to entry)) }.getOrThrow()
    } catch (e: Throwable) {
        // Nobody knows whether its message was saved, and then it still needs them.
        if (entry.id !in bundle.largeFiles && e.message != HaydnErrorCopy.SAVE_UNKNOWN) forgetPieces(entryOf = entry)
        throw e
    }
    tell("a file waits")
    inBackground { bringToOthers(entry.id) }
}

private const val START_BYTES = 4096

private suspend fun fillFrom(read: suspend (ByteArray, Int, Int) -> Int, piece: ByteArray) {
    var at = 0
    while (at < piece.size) {
        currentCoroutineContext().ensureActive()
        val got = read(piece, at, piece.size - at)
        if (got <= 0) throw IOException("The file ended too early")
        at += got
    }
}

/** Gives out [start] first, because it was read already. */
internal fun startingWith(start: ByteArray, read: suspend (ByteArray, Int, Int) -> Int): suspend (ByteArray, Int, Int) -> Int {
    var used = 0
    return { to, at, length ->
        if (used == start.size) read(to, at, length)
        else minOf(length, start.size - used).also { start.copyInto(to, at, used, used + it); used += it }
    }
}

/**
 * [read] gives the next part of the file, and -1 at its end. The file is encrypted into this app's storage first, because
 * the original can change or go while it waits.
 */
internal suspend fun AndroidHaydnBetaController.sendLargeFileNow(
    conversationId: String, displayName: String, mimeType: String, sizeBytes: Long, caption: String, video: VideoLook?,
    read: suspend (ByteArray, Int, Int) -> Int,
): Result<Unit> = withContext(Dispatchers.Default) {
    val store = stateStore.largeFiles
    val turn = store.turn
    val id = PlatformCrypto.randomBytes(32).toHexLower()
    val key = PlatformCrypto.randomBytes(32)
    var count = 0
    try {
        runCatching {
            require(sizeBytes in 1..LargeFileFormat.MOST_BYTES) { HaydnErrorCopy.TOO_LARGE_FILE }
            val account = bundle.appState.meAccountIdHex
            val isGroup = conversationId in bundle.smallGroups
            requireOpenGroup(conversationId)
            require(!isGroup || sizeBytes <= LargeFileFormat.MOST_ON_SERVERS) { HaydnErrorCopy.LARGE_FILE_IN_GROUP }
            require(stateStore.freeBytes() > sizeBytes + KEEP_FREE_BYTES) { HaydnErrorCopy.PHONE_FULL }
            if (!isGroup) urgentTx { ensureAuthorizedForCall(conversationId) }
            // Whatever screen it comes from: large files aren't cleaned, so no picture may go this way.
            val start = ByteArray(minOf(START_BYTES.toLong(), sizeBytes).toInt()).also { fillFrom(read, it) }
            require(!ExifStripper.isImage(start, mimeType, displayName)) { HaydnErrorCopy.UNREADABLE_PHOTO }
            val whole = startingWith(start, read)
            val eventId = PlatformCrypto.randomBytes(16).toHexLower()
            val begun = LargeFile(id, conversationId, eventId, mine = true, sizeBytes, key.toHexLower())
            count = begun.pieces
            val chatName = bundle.nameOf(conversationId)
            largeFileWork.alone(id, eventId) {
                suspend fun fill(piece: ByteArray) = fillFrom(whole, piece)
                fun keep(index: Int, sealed: ByteArray) {
                    store.put(pieceName(id, index), sealed, turn)
                    if (!store.has(pieceName(id, index))) error(HaydnErrorCopy.PHONE_FULL)
                }
                val listHash = (begun.shape as? FilePieces)?.seal(key, chatName, id, ::fill, ::keep)
                if (listHash == null) for (index in 0 until count) {
                    val piece = ByteArray(LargeFileFormat.lengthOf(index, sizeBytes)).also { fill(it) }
                    keep(index, LargeFileFormat.seal(key, chatName, id, index, sizeBytes, piece))
                    piece.fill(0)
                }
                val file = begun.copy(listHash = listHash)
                // In a group nobody else could give it to them, so it has to be on the servers first.
                val servers = if (isGroup) uploadPieces(file) else emptyList()
                val words = caption.trim().ifEmpty { null }
                val kind = EventKind.LargeFile(
                    id, safeAttachmentName(displayName), mimeType.trim().filter { it.code in 0x20..0x7E }.take(128).ifEmpty { "application/octet-stream" },
                    sizeBytes, file.keyHex, listHash, servers, words, video,
                )
                urgentTx {
                    check(bundle.appState.meAccountIdHex == account) { "The account changed." }
                    val now = PlatformCrypto.nowEpochMillis()
                    val expiresAt = disappearingDeadline(conversationId, now)
                    val event = HaydnEvent(eventIdHex = eventId, createdAtMs = now, expiresAtMs = expiresAt, kind = kind, important = true)
                    val message = kind.asMessage(eventId, null, now, formatTime(now), expiresAt).copy(fromMe = true)
                    val entry = file.copy(servers = servers, done = isGroup, expiresAtMs = expiresAt, createdAtMs = now)
                    val alongside = { b: PersistedBetaBundle -> b.copy(largeFiles = b.largeFiles + (id to entry)) }
                    if (isGroup) sendGroupInnerEvent(conversationId, event, alongside = alongside, localPreviewMessage = { message.copy(delivery = it) }).getOrThrow()
                    else sendEventInternal(conversationId, event, asyncTransmit = true, alongside = alongside) { sequence, delivery, _ ->
                        message.copy(outboxSequence = sequence, delivery = delivery)
                    }.getOrThrow()
                }
                if (isGroup) forgetPieces(entryOf = file)
            }
            Unit
        }.orSaved { reconcileUncertainSendEvent(conversationId, it) }.onSuccess {
            if (conversationId !in bundle.smallGroups) inBackground { bringToOthers(id) }
        }.onFailure { e ->
            // Nobody knows whether its message was saved, and then it still needs them.
            if (id !in bundle.largeFiles && e.message != HaydnErrorCopy.SAVE_UNKNOWN) for (index in 0 until count) store.forget(pieceName(id, index))
            if (e is CancellationException) throw e
        }
    } finally {
        key.fill(0)
    }
}

/** Straight away if the other phone is there, or else to the servers if they take it. */
private suspend fun AndroidHaydnBetaController.bringToOthers(id: String) {
    val file = bundle.largeFiles[id] ?: return
    if (file.done || file.servers.isNotEmpty() || file.sizeBytes > LargeFileFormat.MOST_ON_SERVERS) return
    largeFileWork.triedAtMs[id] = PlatformCrypto.nowEpochMillis()
    // An offer overtakes messages, and the other phone only takes what it knows of.
    withTimeoutOrNull(MESSAGE_FIRST_MS) { state.first { it.hasSent(file) } } ?: return
    if (!hidesAddressIn(file.chat) && offerPieces(id)) return
    val servers = try {
        largeFileWork.alone(id, file.message) { uploadPieces(file) } ?: return
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // No room there, or no connection. It waits for the other phone.
        return
    }
    tell("on ${servers.size} servers")
    serializedTx {
        commitBundle(bundle.withLargeFile(id) { it.copy(servers = servers) })
        if (bundle.largeFiles[id] != null) sendLargeFileWord(file.chat, EventKind.LargeFileStored(id, servers))
    }
}

private fun HaydnAppState.hasSent(file: LargeFile): Boolean =
    conversations.firstOrNull { it.id == file.chat }?.messages?.firstOrNull { it.eventIdHex == file.message }?.delivery in
        setOf(BetaDeliveryStatus.SENT_TO_RELAY, BetaDeliveryStatus.DELIVERED_TO_DEVICE)

private fun AndroidHaydnBetaController.forgetPieces(entryOf: LargeFile) {
    for (index in 0 until entryOf.pieces) stateStore.largeFiles.forget(pieceName(entryOf.id, index))
}

private suspend fun AndroidHaydnBetaController.uploadPieces(file: LargeFile): List<String> {
    val key = file.keyHex.hexToBytes()
    try {
        val stored = uploadParts(
            file.chat, key, file.shape as FilePieces,
            part = { index -> stateStore.largeFiles.get(pieceName(file.id, index)) ?: error("A piece of the file is gone") },
            moved = { largeFileWork.moved(file, it) },
        )
        return serversToName(stored.servers)
    } finally {
        key.fill(0)
    }
}

/** Something small between the two phones. Waits like a message if the other one isn't there. */
internal suspend fun AndroidHaydnBetaController.sendLargeFileWord(chat: String, kind: EventKind) {
    val event = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind)
    runCatching { sendQuietly(chat, event) { it } }.onFailure { if (it is CancellationException) throw it }
}

/** The connection details for a transfer. Unlike the words above, they are worth nothing later. */
internal suspend fun AndroidHaydnBetaController.sendLargeOffer(chat: String, kind: EventKind) = urgentTx {
    val meta = ensureAuthorizedForCall(chat)
    enqueueAndTransmitControlEvent(meta, HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind))
}

/** False if the other phone didn't take it, or not all of it. */
private suspend fun AndroidHaydnBetaController.offerPieces(id: String): Boolean {
    val file = bundle.largeFiles[id]?.takeIf { it.mine && !it.done } ?: return false
    return largeFileWork.alone(id, file.message) { largeFileWork.among { offerPieces(file) } } ?: false
}

private suspend fun AndroidHaydnBetaController.offerPieces(file: LargeFile): Boolean {
    try {
        val servers = addressServersForFiles(file.chat) ?: return false
        val transferId = PlatformCrypto.randomBytes(16).toHexLower()
        val arrived = directFiles.sendPieces(
            file.chat, transferId, file.pieces, servers,
            offer = { sdp -> sendLargeOffer(file.chat, EventKind.LargeFileOffer(transferId, file.id, sdp)) },
            piece = { index -> stateStore.largeFiles.get(pieceName(file.id, index)) },
            moved = { through -> largeFileWork.moved(file, through) },
        )
        if (arrived) theyHaveIt(file)
        tell("${if (arrived) "sent" else "didn't send"} ${file.pieces} pieces directly")
        return arrived
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return false
    }
}

/** The original is still where the user chose it, so this phone doesn't need another copy. */
private suspend fun AndroidHaydnBetaController.theyHaveIt(file: LargeFile) {
    serializedTx { commitBundle(bundle.withLargeFile(file.id) { it.copy(done = true) }) }
    forgetPieces(entryOf = file)
}

// --- Getting one ---

internal suspend fun AndroidHaydnBetaController.wantLargeFile(messageId: String): Result<Unit> = runCatching {
    val id = serializedTx {
        val file = requireNotNull(bundle.largeFiles.values.firstOrNull { it.message == messageId && !it.mine }) { HaydnErrorCopy.FILE_GONE }
        require(file.done || stateStore.freeBytes() > file.sizeBytes + KEEP_FREE_BYTES) { HaydnErrorCopy.PHONE_FULL }
        commitBundle(bundle.withLargeFile(file.id) { it.copy(wanted = true, quietAsks = 0) })
        file.id
    }
    largeFileWork.isBetter(id)
    largeFileWork.asks(id, PlatformCrypto.nowEpochMillis(), isRound = true)
    controllerScope.launch(Dispatchers.Default) { runCatching { fetchLargeFile(id) }.onFailure { if (it is CancellationException) throw it } }
}

/** From the servers if they have it, and otherwise it asks the other phone. Unless [now], only if that is due. */
private suspend fun AndroidHaydnBetaController.fetchLargeFile(id: String, now: Boolean = true) {
    val file = bundle.largeFiles[id]?.takeIf { it.isAwaited() } ?: return
    if (file.servers.isNotEmpty() && largeFileWork.alone(id, file.message) { downloadPieces(file) } != false) return
    val nowMs = PlatformCrypto.nowEpochMillis()
    if (file.chat in bundle.smallGroups || file.laterAtMs > nowMs) return
    // Through a server, large files only come when somebody asked for them.
    if (!file.wanted && hidesAddressIn(file.chat)) return
    val here = piecesHere(file)
    val have = file.pieces - here.missing.size
    if (!now) {
        if (!AskAgain.isDue(file, have, nowMs, isFirst = !largeFileWork.wasAsked(id))) return
        largeFileWork.isBetter(id)
    }
    largeFileWork.asks(id, nowMs, isRound = !now)
    tell("asks the other phone with $have of ${file.pieces}")
    serializedTx {
        commitBundle(bundle.withLargeFile(id) { AskAgain.asked(it, have, nowMs, isRound = !now) })
        sendLargeFileWord(file.chat, EventKind.LargeFileWant(id, relay = hidesAddressIn(file.chat), have = here.toBytes().toHexLower()))
    }
}

/** Goes on with what broke off, from [chat] or from everybody. */
internal fun AndroidHaydnBetaController.askAgain(chat: String? = null) {
    val now = PlatformCrypto.nowEpochMillis()
    val underWay = largeFileWork.underWay(now)
    val files = bundle.largeFiles.values.filter {
        (chat == null || it.chat == chat) && it.isAwaited() && !it.gone && it.servers.isEmpty() && it.id !in underWay && mayUseLargeFiles(it.chat) &&
            (it.wanted || !hidesAddressIn(it.chat))
    }
    if (files.isEmpty()) return
    val next = AskAgain.next(files, underWay.size, now, isFirst = { !largeFileWork.wasAsked(it.id) }) { it.pieces - piecesHere(it).missing.size }
    for (file in next) inBackground { fetchLargeFile(file.id, now = false) }
}

internal fun AndroidHaydnBetaController.piecesHere(file: LargeFile) = PieceMap(file.pieces).also { map ->
    for (index in 0 until file.pieces) if (stateStore.largeFiles.has(pieceName(file.id, index))) map.add(index)
}

/** False if some of it isn't there. True also when it stops, because this phone uses mobile data now. */
private suspend fun AndroidHaydnBetaController.downloadPieces(file: LargeFile): Boolean {
    val key = file.keyHex.hexToBytes()
    val pieces = piecesOf(file)
    try {
        for (index in 0 until file.pieces) {
            currentCoroutineContext().ensureActive()
            largeFileWork.moved(file, index)
            if (stateStore.largeFiles.has(pieceName(file.id, index))) continue
            if (bundle.largeFiles[file.id]?.isAwaited() != true) return true
            // A photo may have come in part when somebody looked at it.
            stateStore.keptPart(file.id, index)?.takeIf { pieces.isRight(index, it) }?.let { here ->
                if (keepPiece(file, index, here)) continue else return false
            }
            val answer = goingOn(hasBegun = index > 0) {
                relayClient().getEncryptedBlobChecked(FilePieces.nameOf(key, index), file.servers) { pieces.isRight(index, it) }
                    .also { if (it is MediaDownloadResult.Unavailable) throw IOException(HaydnErrorCopy.FILE_UNAVAILABLE) }
            }
            val sealed = when (val got = answer) {
                is MediaDownloadResult.Ok -> got.bytes
                is MediaDownloadResult.NotFoundOrExpired -> {
                    // In a chat between two people, the sender still has it.
                    if (file.chat in bundle.smallGroups) serializedTx { commitBundle(bundle.withLargeFile(file.id) { it.copy(gone = true) }) }
                    return false
                }
                else -> return false
            }
            if (!keepPiece(file, index, sealed)) return false
            tell("got part ${index + 1} of ${file.pieces}")
        }
        finished(file)
        // Its sender still has a copy for this phone.
        if (file.chat !in bundle.smallGroups) serializedTx { sendLargeFileWord(file.chat, EventKind.LargeFileGot(file.id)) }
        return true
    } catch (_: IOException) {
        return false
    } finally {
        key.fill(0)
    }
}

/** Whoever calls this has checked the piece. */
private fun AndroidHaydnBetaController.keepPiece(file: LargeFile, index: Int, sealed: ByteArray): Boolean {
    if (stateStore.freeBytes() < KEEP_FREE_BYTES / 2) return false
    stateStore.largeFiles.put(pieceName(file.id, index), sealed)
    return stateStore.largeFiles.has(pieceName(file.id, index))
}

internal suspend fun AndroidHaydnBetaController.finished(file: LargeFile) {
    largeFileWork.isBetter(file.id)
    serializedTx { commitBundle(bundle.withLargeFile(file.id) { it.copy(done = true) }) }
    val servers = bundle.largeFiles[file.id]?.servers.orEmpty()
    if (servers.isEmpty() || file.chat in bundle.smallGroups) return
    val key = file.keyHex.hexToBytes()
    val names = (0 until file.pieces).map { FilePieces.nameOf(key, it) }.also { key.fill(0) }
    inBackground { relayClient().noteReceived(names, servers) }
}

/** Gives the whole file to [write], piece by piece. */
internal suspend fun AndroidHaydnBetaController.readLargeFileNow(messageId: String, write: (ByteArray) -> Unit): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        val file = arrivedFile(messageId)
        val pieces = piecesOf(file)
        for (index in 0 until file.pieces) {
            currentCoroutineContext().ensureActive()
            val piece = requireNotNull(openPiece(file, pieces, index)) { HaydnErrorCopy.FILE_GONE }
            try {
                write(piece)
            } finally {
                piece.fill(0)
            }
        }
    }
}

/** For a player. It only ever has what it needs right now in memory. */
internal suspend fun AndroidHaydnBetaController.openLargeFileNow(messageId: String): Result<PieceReader> = withContext(Dispatchers.IO) {
    runCatching {
        val file = arrivedFile(messageId)
        val pieces = piecesOf(file)
        PieceReader(file.sizeBytes, file.shape) { openPiece(file, pieces, it) }
    }
}

private fun AndroidHaydnBetaController.arrivedFile(messageId: String): LargeFile =
    requireNotNull(bundle.largeFiles.values.firstOrNull { it.message == messageId && it.done && !it.mine }) { HaydnErrorCopy.FILE_GONE }

private fun AndroidHaydnBetaController.openPiece(file: LargeFile, pieces: LargeFilePieces, index: Int): ByteArray? =
    stateStore.largeFiles.get(pieceName(file.id, index))?.let { pieces.open(index, it) }

// --- What the other phone says ---

/** A message with a large file arrived. */
internal fun EventKind.LargeFile.asEntry(chat: String, message: String, expiresAtMs: Long?, atMs: Long) =
    LargeFile(fileId, chat, message, mine = false, sizeBytes, keyHex, listHash, servers = servers, expiresAtMs = expiresAtMs, createdAtMs = atMs)

internal fun EventKind.LargeFile.asMessage(id: String, sender: String?, atMs: Long, time: String, expiresAtMs: Long?) = BetaMessage(
    eventIdHex = id, fromMe = false, senderName = sender, text = caption, fileName = safeAttachmentName(displayName), fileMimeType = mimeType,
    fileSizeLabel = sizeLabel(sizeBytes), largeFileIdHex = fileId, video = video, createdAtMs = atMs, timeLabel = time, expiresAtMs = expiresAtMs,
)

/** Someone can't put another file in the place of one that is known. */
internal fun PersistedBetaBundle.withNewLargeFile(file: LargeFile): PersistedBetaBundle =
    if (file.id in largeFiles) this else copy(largeFiles = largeFiles + (file.id to file))

internal fun AndroidHaydnBetaController.onLargeFileStored(chat: String, stored: EventKind.LargeFileStored) {
    val file = bundle.largeFiles[stored.fileId]?.takeIf { it.chat == chat && !it.mine && !it.done } ?: return
    keepOutcome(bundle.withLargeFile(file.id) { it.copy(servers = stored.servers) }, savedLater = true)
    if (file.isAwaited()) inBackground { fetchLargeFile(file.id) }
}

/** The other phone wants the file now, or wanted it before this one was there. Then it learns that this one is there. */
internal fun AndroidHaydnBetaController.onLargeFileWant(chat: String, want: EventKind.LargeFileWant, createdAtMs: Long) {
    val file = bundle.largeFiles[want.fileId]?.takeIf { it.chat == chat && it.mine && !it.done } ?: return
    if (!mayUseLargeFiles(chat)) return
    val isFresh = kotlin.math.abs(PlatformCrypto.nowEpochMillis() - createdAtMs) < FRESH_MS
    inBackground {
        when {
            !isFresh -> serializedTx { sendLargeFileWord(chat, EventKind.LargeFileReady(file.id)) }
            want.relay || hidesAddressIn(chat) -> passPieces(file.id, want.have)
            else -> offerPieces(file.id)
        }
    }
}

internal fun AndroidHaydnBetaController.onLargeFileGot(chat: String, got: EventKind.LargeFileGot) {
    val file = bundle.largeFiles[got.fileId]?.takeIf { it.chat == chat && it.mine && !it.done } ?: return
    inBackground { theyHaveIt(file) }
}

internal fun AndroidHaydnBetaController.onLargeFileReady(chat: String, ready: EventKind.LargeFileReady) {
    val file = bundle.largeFiles[ready.fileId]?.takeIf { it.chat == chat && it.isAwaited() } ?: return
    if (largeFileWork.mayBeReady(file.id)) inBackground { fetchLargeFile(file.id) }
}

internal fun AndroidHaydnBetaController.onLargeFileOffer(chat: String, offer: EventKind.LargeFileOffer, createdAtMs: Long) {
    if (kotlin.math.abs(PlatformCrypto.nowEpochMillis() - createdAtMs) > FRESH_MS || !mayUseLargeFiles(chat)) return
    val file = bundle.largeFiles[offer.fileId]?.takeIf { it.chat == chat && !it.mine && !it.done } ?: return
    // What nobody asked for only comes by itself if it isn't too large for servers.
    if (!file.wanted && file.sizeBytes > LargeFileFormat.MOST_ON_SERVERS || largeFileWork.hasGivenUp(file.id)) return
    inBackground {
        // It would show this phone's address. The other phone sends it in the other way when it is asked.
        if (!hidesAddressIn(chat)) tryToGet(file) { takePieces(file, offer) }
        else if (file.wanted) fetchLargeFile(file.id)
    }
}

/** Gets the pieces with [take]. If that breaks off, it asks for the others again. */
internal suspend fun AndroidHaydnBetaController.tryToGet(file: LargeFile, take: suspend () -> Boolean) {
    largeFileWork.alone(file.id, file.message) { largeFileWork.among { try { take() } catch (_: HidesAddressException) { false } } }
    // Broken off. Both phones were there a moment ago.
    val soon = if (bundle.largeFiles[file.id]?.isAwaited() == true) largeFileWork.brokeOff(file.id) else null
    if (soon == null) {
        largeFileWork.isOver(file.id)
        return askAgain()
    }
    delay(soon)
    fetchLargeFile(file.id)
}

/** Only a piece that is right counts, whoever it came from. */
internal fun AndroidHaydnBetaController.checksAndKeeps(file: LargeFile): (Int, ByteArray) -> Boolean {
    val pieces = piecesOf(file)
    return { index, sealed -> pieces.isRight(index, sealed) && keepPiece(file, index, sealed) }
}

private suspend fun AndroidHaydnBetaController.takePieces(file: LargeFile, offer: EventKind.LargeFileOffer): Boolean {
    suspend fun answer(sdp: String) = sendLargeOffer(file.chat, EventKind.FileAnswer(offer.transferIdHex, sdp))
    val had = piecesHere(file)
    val unopened = comesUnopened(file.chat, file.sizeBytes)
    suspend fun goesOn(missing: List<Int>) = bundle.largeFiles[file.id]?.wanted == true || unopened.may(PieceParts.bytesFor(file.shape, missing))
    if (!goesOn(had.missing)) {
        answer("")
        return false
    }
    var came = 0L
    val whole = try {
        urgentTx { ensureAuthorizedForCall(file.chat) }
        val servers = addressServersForFiles(file.chat) ?: return false
        tell("asks for pieces directly")
        val before = file.pieces - had.missing.size
        tell("begins with $before of ${file.pieces}")
        directFiles.receivePieces(
            file.chat, offer.sdp, file.shape, had, servers,
            answer = { sdp -> answer(sdp) },
            keep = checksAndKeeps(file),
            moved = { through -> gotPieces(file, before + through) },
            goesOn = ::goesOn,
            came = { came = it },
        )
    } finally {
        withContext(NonCancellable) { unopened.ended(came) }
    }
    if (whole) finished(file)
    else if (piecesHere(file).missing.size < file.pieces) serializedTx { commitBundle(bundle.withLargeFile(file.id) { it.copy(begun = true) }) }
    return whole
}

internal fun AndroidHaydnBetaController.gotPieces(file: LargeFile, count: Int) {
    largeFileWork.moved(file, count)
    largeFileWork.isBetter(file.id)
    tell("kept $count of ${file.pieces}")
}

internal fun AndroidHaydnBetaController.mayUseLargeFiles(chat: String): Boolean {
    val meta = bundle.conversationMeta[chat] ?: return false
    val shown = bundle.appState.conversations.firstOrNull { it.id == chat } ?: return false
    return !shown.isGroup && meta.enrollmentComplete && !meta.egressFenced && meta.peerAccountIdHex !in bundle.blockedAccounts
}

internal fun AndroidHaydnBetaController.inBackground(work: suspend () -> Unit) {
    controllerScope.launch(Dispatchers.Default) { runCatching { work() }.onFailure { if (it is CancellationException) throw it } }
}

/** With every full sync: deletes what no message needs any more, and asks again for what is still missing. */
internal suspend fun AndroidHaydnBetaController.tendLargeFiles() {
    val now = PlatformCrypto.nowEpochMillis()
    // The finishing steps of a sync already have the turn.
    val files = run {
        val left = bundle.withoutLargeFiles { file ->
            file.isOver(now) || bundle.appState.conversations.none { it.id == file.chat } || file.message in bundle.hiddenMessageIds(file.chat)
        }
        if (left !== bundle) commitBundle(left)
        bundle.largeFiles.values.toList()
    }
    // While one is being prepared, its message isn't there yet.
    largeFileWork.keepOnly(files.mapTo(HashSet()) { it.id }) {
        stateStore.largeFiles.keepOnly(files.flatMap { file -> (0 until file.pieces).map { pieceName(file.id, it) } })
    }
    for (file in files) {
        if (file.done || file.gone || largeFileWork.isBusy(file.id)) continue
        if (now - (largeFileWork.triedAtMs[file.id] ?: 0) in 0 until TRY_AGAIN_MS) continue
        if (file.mine) {
            // The app was closed, there was no connection, or the servers had no room.
            if (file.servers.isEmpty() && file.sizeBytes <= LargeFileFormat.MOST_ON_SERVERS) inBackground { bringToOthers(file.id) }
        } else if (file.isAwaited() && file.servers.isNotEmpty()) {
            largeFileWork.triedAtMs[file.id] = now
            inBackground { fetchLargeFile(file.id, now = false) }
        }
    }
    askAgain()
}
