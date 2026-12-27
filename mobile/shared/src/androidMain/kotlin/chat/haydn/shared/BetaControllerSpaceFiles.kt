package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class FileToSend(val name: String, val mime: String, val bytes: ByteArray) {
    operator fun component1() = name
    operator fun component2() = mime
    operator fun component3() = bytes
}

/** Without what a photo says about its place and camera, and in a format that every phone can show. */
internal fun fileToSend(displayName: String, mimeType: String, rawBytes: ByteArray): FileToSend {
    val givenMime = mimeType.trim().filter { it.code in 0x20..0x7E }.take(128).ifEmpty { "application/octet-stream" }
    val heif = isHeif(rawBytes, givenMime)
    val mime = if (heif) "image/jpeg" else givenMime
    val name = safeAttachmentName(displayName).let { if (heif) safeAttachmentName(it.substringBeforeLast('.').take(60) + ".jpg") else it }
    return FileToSend(name, mime, ExifStripper.stripImageMetadata(
        bytes = if (heif) heifToJpeg(rawBytes, MAX_FILE_BYTES) else rawBytes,
        declaredMimeType = mime,
        declaredFileName = name,
    ))
}

internal fun spaceFileName(id: String) = "space-file:$id"

/** The file's own ID can't be in here: it is the hash of what comes out. */
private fun SpaceChat.sealedWith() = "haydn.space-file.v1|$spaceId|$channelId".encodeToByteArray()

private class SealedFile(val id: String, val keyHex: String, val content: ByteArray)

/** Uses up [bytes]. */
private fun SpaceChat.seal(bytes: ByteArray): SealedFile {
    val key = PlatformCrypto.randomBytes(32)
    val padded = MediaBlobPadding.pad(bytes)
    try {
        val content = PlatformCrypto.aes256GcmEncrypt(key, padded, sealedWith())
        return SealedFile(PlatformCrypto.sha256(content).toHexLower(), key.toHexLower(), content)
    } finally {
        key.fill(0)
        padded.fill(0)
        bytes.fill(0)
    }
}

/** From here on it is a post that waits, like one with text. */
private suspend fun AndroidHaydnBetaController.postSpaceFile(chat: SpaceChat, preview: SealedFile?, file: SealedFile, info: SpaceFileInfo, turn: Int) {
    val sealed = listOfNotNull(file, preview)
    withContext(Dispatchers.IO) {
        for (each in sealed) {
            stateStore.mediaCache.put(spaceFileName(each.id), each.content, turn)
            check(stateStore.mediaCache.has(spaceFileName(each.id))) { "No room on this phone" }
        }
    }
    val files = sealed.map { SpacePostFile(it.id, it.content.size.toLong(), if (it === file) info.encode() else "") }
    serializedTx { addPostLocked(chat.spaceId, chat.channelId, "", null, files = files) }
    sendWaitingPosts(chat.spaceId)
}

private suspend fun sending(bytes: ByteArray, work: suspend () -> Unit): Result<Unit> = try {
    runCatching { work() }.onFailure { if (it is CancellationException) throw it }
} finally {
    bytes.fill(0)
}

internal suspend fun AndroidHaydnBetaController.sendSpaceFile(chat: SpaceChat, displayName: String, mimeType: String, rawBytes: ByteArray): Result<Unit> = sending(rawBytes) {
    val turn = stateStore.mediaCache.turn
    require(rawBytes.isNotEmpty()) { HaydnErrorCopy.EMPTY_FILE }
    require(rawBytes.size <= MAX_FILE_BYTES) { HaydnErrorCopy.LARGE_FILE }
    val (name, mime, bytes) = fileToSend(displayName, mimeType, rawBytes)
    val size = bytes.size.toLong()
    require(size > 0) { HaydnErrorCopy.EMPTY_FILE }
    // Without one the others just load the whole photo.
    val preview = if (mime.startsWith("image/") && !isGifFile(name, mime)) runCatching { photoPreview(bytes) }.getOrNull()?.let { chat.seal(it) } else null
    val file = chat.seal(bytes)
    val info = SpaceFileInfo(file.keyHex, name, mime, size, preview = preview?.let { SpaceFileInfo.Preview(it.id, it.keyHex) })
    postSpaceFile(chat, preview, file, info, turn)
}

internal suspend fun AndroidHaydnBetaController.sendSpaceVoiceNote(chat: SpaceChat, audio: ByteArray, durationMs: Int): Result<Unit> = sending(audio) {
    val turn = stateStore.mediaCache.turn
    require(audio.isNotEmpty()) { HaydnErrorCopy.EMPTY_RECORDING }
    require(audio.size <= MAX_FILE_BYTES) { HaydnErrorCopy.LONG_RECORDING }
    val size = audio.size.toLong()
    val file = chat.seal(audio)
    postSpaceFile(chat, null, file, SpaceFileInfo(file.keyHex, bytes = size, voiceMs = durationMs.coerceAtLeast(500)), turn)
}

/** A hub only gives an account a few at once. */
private val loading = Semaphore(4)

internal suspend fun AndroidHaydnBetaController.loadSpaceFile(chat: SpaceChat, id: String, keyHex: String): ByteArray {
    val cache = stateStore.mediaCache
    val turn = cache.turn
    val name = spaceFileName(id)
    fun kept() = cache.get(name)?.takeIf { PlatformCrypto.sha256(it).toHexLower() == id }
    val here = withContext(Dispatchers.IO) { kept() }
    val content = here ?: loading.withPermit {
        // Of two that ask for the same one, the second finds it here.
        withContext(Dispatchers.IO) { kept() } ?: try {
            spaceClient().file(spaceHubsFor(chat.spaceId), state.value.meAccountIdHex, chat.spaceId, chat.channelId, id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error(HaydnErrorCopy.FILE_UNAVAILABLE)
        } ?: error(HaydnErrorCopy.SPACE_FILE_GONE)
    }
    val key = keyHex.hexToBytes()
    val padded = try {
        PlatformCrypto.aes256GcmDecrypt(key, content, chat.sealedWith())
    } finally {
        key.fill(0)
    }
    if (here == null) withContext(Dispatchers.IO) { cache.put(name, content, turn) }
    return MediaBlobPadding.unpad(padded)
}
