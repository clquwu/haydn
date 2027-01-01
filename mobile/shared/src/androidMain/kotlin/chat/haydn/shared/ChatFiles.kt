package chat.haydn.shared

import android.graphics.BitmapFactory
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Photos, files and voice notes that a phone has in memory as a whole: up to 7 MB in a chat and 20 MB in a Space. They are
 * cut into parts (`FilePieces.kt`). A part that arrived stays on the phone, so a transfer goes on after a break.
 */

/** What this phone calls a part. */
internal fun partName(fileId: String, part: Int) = "file:$fileId:$part"

internal fun ChatFile.pieces(chat: String): FilePieces = requireNotNull(FilePieces.of(sizeBytes, inSpace = SpaceChat.of(chat) != null)) { "Not the size of a file" }

internal fun ChatFile.partNames(chat: String): List<String> = runCatching { (0 until pieces(chat).count).map { partName(id, it) } }.getOrDefault(emptyList())

/** In a Space the ID is the hash of what comes out, so it can't be bound in. Nothing depends on that: the key is only for this file. */
private fun idInPieces(chat: String, id: String) = if (SpaceChat.of(chat) != null) "" else id

/** [content]: what this phone recognizes it by if somebody sends the same again. */
internal class SealedFile(val file: ChatFile, val parts: List<ByteArray>, val content: String)

/** Encrypts [bytes] for this [chat], see [nameOf], and clears them. */
internal suspend fun sealFile(chat: String, bytes: ByteArray, isPhoto: Boolean = false): SealedFile {
    val key = PlatformCrypto.randomBytes(32)
    val id = PlatformCrypto.randomBytes(32).toHexLower()
    val content = PlatformCrypto.sha256(bytes).toHexLower()
    try {
        val (width, height) = if (isPhoto) shapeOf(bytes) else 0 to 0
        val file = ChatFile(id, key.toHexLower(), listHash = "", sizeBytes = bytes.size.toLong(), width = width, height = height)
        val pieces = file.pieces(chat)
        val parts = arrayOfNulls<ByteArray>(pieces.count)
        var at = 0
        val hash = pieces.seal(key, chat, idInPieces(chat, id), read = { into -> bytes.copyInto(into, 0, at, at + into.size); at += into.size }) { part, sealed -> parts[part] = sealed }
        return SealedFile(file.copy(id = if (SpaceChat.of(chat) != null) hash else id, listHash = hash), parts.map(::checkNotNull), content)
    } finally {
        key.fill(0)
        bytes.fill(0)
    }
}

/** The way a photo is shown: many phones save it sideways. */
private fun shapeOf(photo: ByteArray): Pair<Int, Int> {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(photo, 0, photo.size, bounds)
    val (width, height) = maxOf(bounds.outWidth, 0) to maxOf(bounds.outHeight, 0)
    return if (ExifStripper.jpegRotation(photo) in 5..8) height to width else width to height
}

/** False if this phone has no room for it. */
internal fun MediaCache.keep(sealed: SealedFile, since: Int): Boolean {
    sealed.parts.forEachIndexed { part, content -> put(partName(sealed.file.id, part), content, since) }
    return sealed.parts.indices.all { has(partName(sealed.file.id, it)) }
}

internal fun AndroidEncryptedStateStore.forgetFile(chat: String, file: ChatFile) {
    file.partNames(chat).forEachIndexed { part, name ->
        for (store in listOf(mediaCache, postFiles, directFiles, noteFiles)) store.forget(name)
        largeFiles.forget(pieceName(file.id, part))
    }
}

// --- Sending ---

/** Files whose upload broke off, by chat and content. Whoever sends one again goes on with it. */
internal class BrokenUploads(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private class Broken(val file: ChatFile, val atMs: Long)
    private val files = LinkedHashMap<String, Broken>()

    @Synchronized fun note(chat: String, sealed: SealedFile) {
        files["$chat|${sealed.content}"] = Broken(sealed.file, now())
        while (files.size > MOST) files.remove(files.keys.first())
    }

    @Synchronized fun take(chat: String, content: String): ChatFile? = files.remove("$chat|$content")?.takeIf { now() - it.atMs < GOES_ON_MS }?.file

    private companion object {
        const val MOST = 20
        /** So long this phone knows which parts are on a server, see [UploadChoice.isThere]. */
        const val GOES_ON_MS = 3_600_000L
    }
}

/** Like [sealFile], or the same as last time if that upload broke off: then its first parts are on a server already. */
internal suspend fun AndroidHaydnBetaController.sealForSending(chat: String, bytes: ByteArray, isPhoto: Boolean = false): SealedFile {
    val content = PlatformCrypto.sha256(bytes).toHexLower()
    val file = brokenUploads.take(chat, content)
    val parts = file?.partNames(chat)?.map { name -> withContext(Dispatchers.IO) { stateStore.mediaCache.get(name) } }.orEmpty()
    if (file == null || parts.isEmpty() || null in parts) return sealFile(bundle.nameOf(chat), bytes, isPhoto)
    bytes.fill(0)
    return SealedFile(file, parts.map(::checkNotNull), content)
}

/** A file that the others can get now. */
internal class BroughtFile(
    val file: ChatFile, private val forOthers: List<String>,
    /** Nobody took it, so it has to wait here, see [putAside]. */
    val waiting: SealedFile? = null,
) {
    fun ref() = EncryptedMediaRef(objectId = file.id, keyHex = file.keyHex, ciphertextSha256Hex = file.listHash, mirrors = forOthers)
}

/**
 * Straight to the other phone, or to the servers. This phone keeps it, unless it can only be viewed once. In a chat that goes
 * on without servers, a file that nobody took waits.
 */
internal suspend fun AndroidHaydnBetaController.bringFile(chat: String, sealed: SealedFile, since: Int, isKept: Boolean = true): BroughtFile {
    if (sendDirectly(chat, sealed)) {
        if (!isKept) stateStore.forgetFile(chat, sealed.file)
        return BroughtFile(sealed.file, emptyList())
    }
    // Before the upload, so that sending it again goes on with the same file.
    if (isKept) withContext(Dispatchers.IO) { stateStore.mediaCache.keep(sealed, since) }
    val key = sealed.file.keyHex.hexToBytes()
    val stored = try {
        uploadParts(chat, key, sealed.file.pieces(chat), { sealed.parts[it] })
    } catch (e: Throwable) {
        // The other phone may not take it now, for example on mobile data.
        if (e is IOException && e !is NotTakenException && urgentTx { bundle.conversationMeta[chat]?.let { goesOnWithoutServers(it) } == true }) {
            return BroughtFile(sealed.file, emptyList(), waiting = sealed)
        }
        if (isKept) brokenUploads.note(chat, sealed)
        throw e
    } finally {
        key.fill(0)
    }
    return BroughtFile(sealed.file.copy(servers = stored.servers), serversToName(stored.servers))
}

/** Those that may be named to others. */
internal fun AndroidHaydnBetaController.serversToName(servers: List<String>): List<String> =
    servers.filter { isShareableMediaMirrorUrl(it, allowDebugLoopback = testBuild) }.take(HaydnConstants.MAX_MEDIA_COPIES)

/** The servers said no, so trying again soon changes nothing. */
internal class NotTakenException(val code: Int) : IOException("Blob PUT failed (HTTP $code)")

/**
 * Sends the parts of one file to the servers of [chat], all to the same ones if they stay reachable. While the connection is
 * gone it waits, and goes on with the part that is missing.
 */
internal suspend fun AndroidHaydnBetaController.uploadParts(
    chat: String, key: ByteArray, pieces: FilePieces, part: suspend (Int) -> ByteArray, moved: (Int) -> Unit = {},
    /** For a file that is sent again. */
    lostBy: List<String> = emptyList(),
): StoredFile = needingAccounts {
    val recipients = bundle.mediaRecipients(chat)
    val sender = urgentTx { accountFor(AccountUse.FILES, chat) }
    val servers = LinkedHashSet<String>()
    for (index in 0 until pieces.count) {
        moved(index)
        val sealed = part(index)
        val name = FilePieces.nameOf(key, index)
        val stored = goingOn(hasBegun = index > 0) {
            relayClient().putEncryptedBlob(
                objectIdHex = name, ciphertext = sealed, proofForOp = proofSigner("PUT", "/v1/blobs/$name", sealed, sender),
                payments = voucherPayments(chat), mirrorAllHealthy = pieces.total < UploadChoice.LEAST_BYTES, recipients = recipients,
                partOf = WholeFile(pieces.total, servers.toList(), lostBy),
            )
        }
        servers += stored.servers
        tell("sent part ${index + 1} of ${pieces.count}")
    }
    StoredFile(servers.toList())
}

private const val TRIES_FOR_MS = 5 * 60_000L
/** Somebody may be looking at it. */
private const val LOADS_FOR_MS = 2 * 60_000L

/** Tries again when the connection broke. If nothing got through yet and there is no connection at all, the user hears of it at once. */
internal suspend fun <T> goingOn(
    hasBegun: Boolean, forMs: Long = TRIES_FOR_MS, now: () -> Long = { android.os.SystemClock.elapsedRealtime() }, work: suspend () -> T,
): T {
    val until = now() + forMs
    var pause = 1_000L
    while (true) {
        try {
            return work()
        } catch (e: IOException) {
            val isOffline = !NetworkWatch.online.value
            if (e is NotTakenException || now() > until || isOffline && !hasBegun) throw e
            if (!hasBegun && pause > 2_000) throw e
            // Back online it goes on at once.
            if (isOffline) withTimeoutOrNull(until - now()) { NetworkWatch.online.first { it } } else delay(pause)
            pause = minOf(pause * 2, 15_000)
        }
    }
}

// --- Loading ---

/** A hub only gives an account a few at once, and so does this phone. */
private val loading = Semaphore(4)
private val partsComing = Turns()

/** How many parts of one file come at the same time. */
private const val TOGETHER = 3

/** One file that this phone gets, or has already. */
internal class FileLoad(
    private val controller: AndroidHaydnBetaController, private val chat: String, val file: ChatFile, private val isOpened: Boolean,
    /** Whether the sender is asked for it if the servers lost it. */
    private val asks: Boolean = true,
) {
    val pieces = file.pieces(chat)
    @Volatile private var list: FilePieces.PieceList? = null
    @Volatile private var fromServers = false

    private fun isRight(part: Int, sealed: ByteArray): Boolean =
        if (part == 0) pieces.listIn(sealed, file.listHash)?.also { list = it } != null else checkNotNull(list) { "The list comes first" }.has(part, sealed)

    fun isHere(): Boolean = (0 until pieces.count).all { controller.stateStore.hasPart(file.id, it) }

    /** Part of the content. The first one has to come before the others, because it says what they have to be. */
    suspend fun open(part: Int): ByteArray {
        val sealed = sealed(part)
        val key = file.keyHex.hexToBytes()
        try {
            return requireNotNull(checkNotNull(list).open(key, controller.bundle.nameOf(chat), idInPieces(chat, file.id), part, sealed)) { "This isn't the file that was sent" }
        } finally {
            key.fill(0)
        }
    }

    // Whoever asks for the same part meanwhile finds it on this phone afterwards, instead of loading it twice.
    private suspend fun sealed(part: Int): ByteArray = partsComing.oneAtATime(partName(file.id, part)) {
        val cache = controller.stateStore.mediaCache
        val turn = cache.turn
        val name = partName(file.id, part)
        withContext(Dispatchers.IO) { controller.stateStore.keptPart(file.id, part) }?.takeIf { isRight(part, it) } ?: goingOn(hasBegun = part > 0, LOADS_FOR_MS) { loading.withPermit { controller.needingAccounts { fetch(part) } } }.also {
            fromServers = true
            controller.tell("got part ${part + 1} of ${pieces.count}")
            withContext(Dispatchers.IO) { cache.put(name, it, turn) }
        }
    }

    private suspend fun fetch(part: Int): ByteArray {
        SpaceChat.of(chat)?.let { return controller.fetchFromSpace(it, file.id, part) { sealed -> isRight(part, sealed) } }
        val key = file.keyHex.hexToBytes()
        val name = FilePieces.nameOf(key, part).also { key.fill(0) }
        val servers = controller.serversOf(file)
        if (servers.isEmpty()) controller.bundle.largeFiles[file.id]?.takeIf { it.isStillComing }?.let {
            if (isOpened) controller.wantLargeFile(it.message)
            throw FileWaitsException()
        }
        return when (val got = controller.relayClient().getEncryptedBlobChecked(name, servers) { isRight(part, it) }) {
            is MediaDownloadResult.Ok -> got.bytes
            MediaDownloadResult.NotFoundOrExpired -> throw if (asks && controller.isComingAgain(chat, file, isOpened, isSilent = false)) FileComesAgainException() else FileGoneException()
            is MediaDownloadResult.Corrupted -> error(got.reason)
            is MediaDownloadResult.Unavailable -> {
                val isSilent = asks && servers.isNotEmpty() && servers.all { controller.relayClient().isOut(it) }
                throw if (isSilent && controller.isComingAgain(chat, file, isOpened, isSilent = true)) FileComesAgainException() else IOException(HaydnErrorCopy.FILE_UNAVAILABLE)
            }
        }
    }

    /**
     * The whole content. [soFar] gets how many bytes at its beginning are there, each time that there are more. Null if
     * [goesOn] said no after one of the parts. Those that came stay on this phone.
     */
    suspend fun whole(goesOn: () -> Boolean = { true }, soFar: suspend (ByteArray, Int) -> Unit = { _, _ -> }): ByteArray? {
        val content = ByteArray(file.sizeBytes.toInt())
        var isDone = false
        fun add(part: Int, some: ByteArray) {
            some.copyInto(content, pieces.startOf(part).toInt())
            some.fill(0)
        }
        try {
            add(0, open(0))
            if (pieces.count > 1) soFar(content, pieces.lengthOf(0))
            isDone = coroutineScope {
                val coming = ArrayDeque((1 until minOf(pieces.count, 1 + TOGETHER)).map { async { open(it) } })
                for (part in 1 until pieces.count) {
                    if (!goesOn()) {
                        coming.forEach { it.cancel() }
                        return@coroutineScope false
                    }
                    add(part, coming.removeFirst().await())
                    (part + TOGETHER).takeIf { it < pieces.count }?.let { next -> coming += async { open(next) } }
                    if (part + 1 < pieces.count) soFar(content, (pieces.startOf(part) + pieces.lengthOf(part)).toInt())
                }
                true
            }
        } finally {
            if (!isDone) content.fill(0)
        }
        if (!isDone) return null
        if (fromServers && SpaceChat.of(chat) == null) controller.noteReceived(chat, file)
        return content
    }
}

/** It is still on the other phone. */
internal class FileWaitsException : NotDoneException(HaydnErrorCopy.FILE_WAITS)

/** No server has it any more. */
internal class FileGoneException : NotDoneException(HaydnErrorCopy.FILE_EXPIRED)

private fun AndroidHaydnBetaController.noteReceived(chat: String, file: ChatFile) {
    val servers = serversOf(file)
    if (chat in bundle.smallGroups || servers.isEmpty()) return
    val key = file.keyHex.hexToBytes()
    val names = (0 until file.pieces(chat).count).map { FilePieces.nameOf(key, it) }.also { key.fill(0) }
    inBackground { relayClient().noteReceived(names, servers) }
}

internal suspend fun AndroidHaydnBetaController.loadFileNow(chat: String, file: ChatFile): Result<ByteArray> = withContext(Dispatchers.Default) {
    // Reads no chat state, so it must not hold the transaction lock: photos load on their own.
    runCatching { FileLoad(this@loadFileNow, chat, file, isOpened = true).whole()!! }.onFailure { if (it is CancellationException) throw it }
}

/** Photos that can't be shown in part, such as screenshots, only load by themselves on mobile data up to this size. */
private const val SMALL_ENOUGH = FilePieces.PART

/** How often half a photo is decoded, at most. */
private const val MOST_TIMES = 3

/**
 * A photo, at first blurry. On mobile data only its first part comes by itself, unless somebody opened it. Then the last
 * thing that comes isn't whole.
 */
internal fun AndroidHaydnBetaController.photoNow(chat: String, file: ChatFile, isOpened: Boolean): Flow<PhotoNow> = flow {
    val load = FileLoad(this@photoNow, chat, file, isOpened)
    if (!isOpened && NetworkWatch.isMetered && load.pieces.count > 1 && !load.isHere()) {
        val first = load.open(0)
        val blurry = PhotoSoFar.showable(first)
        first.fill(0)
        if (blurry != null || load.pieces.total > SMALL_ENOUGH) {
            emit(PhotoNow(blurry, isWhole = false))
            return@flow
        }
    }
    val isQuick = load.isHere()
    val beganOnWifi = !NetworkWatch.isMetered
    var shown = 0
    val whole = load.whole(goesOn = { isOpened || isQuick || !beganOnWifi || !NetworkWatch.isMetered }) { content, length ->
        // After the first part, after about 1 MB and after 3 MB.
        if (isQuick || shown == MOST_TIMES || length < (FilePieces.PART * ((1 shl shown) - 1))) return@whole
        shown++
        val some = content.copyOf(length)
        PhotoSoFar.showable(some)?.let { emit(PhotoNow(it, isWhole = false)) }
        some.fill(0)
    } ?: return@flow
    emit(PhotoNow(whole, isWhole = true))
}.flowOn(Dispatchers.Default)
