package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class FileToSend(val name: String, val mime: String, val bytes: ByteArray) {
    operator fun component1() = name
    operator fun component2() = mime
    operator fun component3() = bytes
}

/** Without what a photo says about its place and camera, and in a format that every phone can show. */
internal fun fileToSend(displayName: String, mimeType: String, rawBytes: ByteArray, most: Int = MAX_FILE_BYTES): FileToSend {
    val givenMime = mimeType.trim().filter { it.code in 0x20..0x7E }.take(128).ifEmpty { "application/octet-stream" }
    val heif = isHeif(rawBytes, givenMime)
    val mime = if (heif) "image/jpeg" else givenMime
    val name = safeAttachmentName(displayName).let { if (heif) safeAttachmentName(it.substringBeforeLast('.').take(60) + ".jpg") else it }
    return FileToSend(name, mime, ExifStripper.stripImageMetadata(
        bytes = if (heif) heifToJpeg(rawBytes, most) else rawBytes,
        declaredMimeType = mime,
        declaredFileName = name,
    ))
}

/** From here on it is a post that waits, like one with text. */
private suspend fun AndroidHaydnBetaController.postSpaceFile(chat: SpaceChat, sealed: SealedFile, info: SpaceFileInfo, turn: Int) {
    check(withContext(Dispatchers.IO) { stateStore.postFiles.keep(sealed, turn) }) { "No room on this phone" }
    val file = SpacePostFile(sealed.file.id, sealed.parts.sumOf { it.size.toLong() }, info.encode())
    serializedTx { addPostLocked(chat.spaceId, chat.channelId, "", null, files = listOf(file)) }
    sendWaitingPosts(chat.spaceId)
}

private suspend fun sending(bytes: ByteArray, work: suspend () -> Unit): Result<Unit> = try {
    runCatching { work() }.onFailure { if (it is CancellationException) throw it }
} finally {
    bytes.fill(0)
}

internal suspend fun AndroidHaydnBetaController.sendSpaceFile(chat: SpaceChat, displayName: String, mimeType: String, rawBytes: ByteArray): Result<Unit> = sending(rawBytes) {
    val turn = stateStore.postFiles.turn
    require(rawBytes.isNotEmpty()) { HaydnErrorCopy.EMPTY_FILE }
    require(rawBytes.size <= MAX_SPACE_FILE_BYTES) { HaydnErrorCopy.LARGE_FILE_IN_SPACE }
    val (name, mime, bytes) = fileToSend(displayName, mimeType, rawBytes, MAX_SPACE_FILE_BYTES)
    require(bytes.isNotEmpty()) { HaydnErrorCopy.EMPTY_FILE }
    val sealed = sealFile(chat.id, bytes, isPhoto = mime.startsWith("image/"))
    postSpaceFile(chat, sealed, sealed.file.run { SpaceFileInfo(keyHex, name, mime, sizeBytes, width = width, height = height) }, turn)
}

internal suspend fun AndroidHaydnBetaController.sendSpaceVoiceNote(chat: SpaceChat, audio: ByteArray, durationMs: Int): Result<Unit> = sending(audio) {
    val turn = stateStore.postFiles.turn
    require(audio.isNotEmpty()) { HaydnErrorCopy.EMPTY_RECORDING }
    require(audio.size <= MAX_FILE_BYTES) { HaydnErrorCopy.LONG_RECORDING }
    val sealed = sealFile(chat.id, audio)
    postSpaceFile(chat, sealed, sealed.file.run { SpaceFileInfo(keyHex, bytes = sizeBytes, voiceMs = durationMs.coerceAtLeast(500)) }, turn)
}

internal suspend fun AndroidHaydnBetaController.fetchFromSpace(chat: SpaceChat, id: String, part: Int, isRight: (ByteArray) -> Boolean): ByteArray = try {
    spaceClient(chat.spaceId).filePart(spaceHubsFor(chat.spaceId), chat.spaceId, chat.channelId, id, part, isRight)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    val http = e as? SpaceHttpStatusException
    if (http?.statusCode == 410) error(HaydnErrorCopy.SPACE_FILE_GONE)
    if (http?.statusCode == 429) HaydnErrorCopy.spaceRateLimitMessage(http.why)?.let { throw java.io.IOException(it) }
    throw java.io.IOException(HaydnErrorCopy.FILE_UNAVAILABLE)
} ?: throw java.io.IOException(HaydnErrorCopy.SPACE_FILE_NOT_THERE)
