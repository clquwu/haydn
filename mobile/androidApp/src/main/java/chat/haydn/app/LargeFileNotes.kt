package chat.haydn.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import chat.haydn.shared.MAX_FILE_BYTES
import chat.haydn.shared.MAX_NOTE_FILE_BYTES
import chat.haydn.shared.MAX_SPACE_FILE_BYTES
import chat.haydn.shared.VideoRoom
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.LargeFileFormat
import chat.haydn.shared.LargeFileState
import chat.haydn.shared.LargeFileView
import chat.haydn.shared.NOTES_CHAT
import chat.haydn.shared.SpaceChat
import chat.haydn.ui.model.FileNote
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What a chat says below each large file. [percent] while it moves. */
internal fun noteOf(view: LargeFileView?, percent: Int?, isVideo: Boolean = false): FileNote = when {
    view == null || view.state == LargeFileState.GONE -> FileNote("No longer available")
    percent != null -> FileNote(if (view.mine) "Sending" else "Getting it", percent / 100f)
    else -> when (view.state) {
        LargeFileState.OFFERED -> FileNote("Tap to get it", tapLabel = "Get this file")
        // A video has a button to play it.
        LargeFileState.HERE -> if (isVideo) FileNote(null) else FileNote("Tap to save", tapLabel = "Save this file")
        LargeFileState.WAITS -> if (view.mine) FileNote("Sends when you’re both online") else FileNote("Arrives when you’re both online", tapLabel = "Try again now")
        LargeFileState.WAITS_FOR_TOMORROW -> FileNote("Goes on tomorrow")
        LargeFileState.ON_SERVERS, LargeFileState.ARRIVED, LargeFileState.GONE -> FileNote(null)
    }
}

/** The same for a photo, voice note or smaller file that comes later. Null as soon as it is like any other. */
internal fun noteOfLater(view: LargeFileView, percent: Int?, isMetered: Boolean): FileNote? = when {
    percent != null -> noteOf(view, percent)
    // By itself it only comes on Wi-Fi.
    view.state == LargeFileState.OFFERED -> noteOf(if (isMetered) view else view.copy(state = LargeFileState.WAITS), null)
    view.state in setOf(LargeFileState.WAITS, LargeFileState.WAITS_FOR_TOMORROW) -> noteOf(view, null)
    else -> null
}

internal fun BetaConversation?.fileNotes(files: Map<String, LargeFileView>, progress: Map<String, Int>, isMetered: Boolean): Map<String, FileNote> =
    this?.messages.orEmpty().filterNot { it.isDeleted }.mapNotNull { message ->
        val view = files[message.eventIdHex]
        val percent = progress[message.eventIdHex]
        val note = if (message.largeFileIdHex != null) noteOf(view, percent, message.video != null) else view?.let { noteOfLater(it, percent, isMetered) }
        note?.let { message.eventIdHex to it }
    }.toMap()

/** Whether a video can be played now. A large one has to be on this phone first. */
internal fun BetaMessage.canPlayNow(view: LargeFileView?): Boolean =
    if (largeFileIdHex != null) view?.state == LargeFileState.HERE else view == null || view.mine || view.state !in setOf(LargeFileState.OFFERED, LargeFileState.WAITS)

/** A chosen file that is too large to be read at once. */
internal class LargeChoice(val uri: Uri, val sizeBytes: Long)

/** Up to here a file is read and sent as a whole. In a chat, larger ones go in pieces. */
internal fun mostAtOnce(chat: String): Int = when {
    SpaceChat.of(chat) != null -> MAX_SPACE_FILE_BYTES
    chat == NOTES_CHAT -> MAX_NOTE_FILE_BYTES
    else -> MAX_FILE_BYTES
}

/** What [tooLargeFor] allows, in words. */
internal fun HaydnAppState.mostForFilesIn(chat: String): String = when {
    SpaceChat.of(chat) != null || chat == NOTES_CHAT -> "20 MB"
    conversations.any { it.id == chat && it.isGroup } -> "50 MB"
    else -> "2 GB"
}

internal fun HaydnAppState.videoRoomIn(chat: String): VideoRoom = when {
    SpaceChat.of(chat) != null || chat == NOTES_CHAT -> VideoRoom(mostAtOnce(chat).toLong(), mustFit = true)
    else -> VideoRoom(LargeFileFormat.MOST_ON_SERVERS, mustFit = conversations.any { it.id == chat && it.isGroup })
}

/** Why a file of this size can't go into [chat], if it can't. */
internal fun HaydnAppState.tooLargeFor(chat: String, sizeBytes: Long): String? = when {
    SpaceChat.of(chat) != null -> HaydnErrorCopy.LARGE_FILE_IN_SPACE
    chat == NOTES_CHAT -> HaydnErrorCopy.LARGE_FILE_IN_NOTES
    sizeBytes > LargeFileFormat.MOST_BYTES -> HaydnErrorCopy.TOO_LARGE_FILE
    conversations.any { it.id == chat && it.isGroup } && sizeBytes > LargeFileFormat.MOST_ON_SERVERS -> HaydnErrorCopy.LARGE_FILE_IN_GROUP
    else -> null
}

/** Enough to tell what kind of file it is. */
internal fun startOf(resolver: ContentResolver, uri: Uri): ByteArray = (resolver.openInputStream(uri) ?: throw IOException()).use { input ->
    val start = ByteArray(4096)
    var size = 0
    while (size < start.size) size += input.read(start, size, start.size - size).takeIf { it > 0 } ?: break
    start.copyOf(size)
}

/** Not every app says how large its file is, so then it is read once to find out. */
internal suspend fun sizeOf(context: Context, uri: Uri): Long = withContext(Dispatchers.IO) {
    val said = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1
    if (said > 0) return@withContext said
    (context.contentResolver.openInputStream(uri) ?: throw IOException()).use { it.countAtMost(LargeFileFormat.MOST_BYTES) }
}

/** [most] + 1 if there is more. */
internal fun InputStream.countAtMost(most: Long): Long {
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    try {
        while (size <= most) {
            val got = read(buffer)
            if (got < 0) return size
            size += got
        }
        return most + 1
    } finally {
        buffer.fill(0)
    }
}

internal suspend fun HaydnBetaController.sendLarge(context: Context, chat: String, name: String, mime: String, file: LargeChoice, words: String = ""): Result<Unit> =
    withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.openInputStream(file.uri) ?: throw IOException() }.fold({ input ->
            input.use { sendLargeFile(chat, name, mime, file.sizeBytes, words) { part, at, length -> withContext(Dispatchers.IO) { it.read(part, at, length) } } }
        }, { Result.failure(it) })
    }

internal suspend fun HaydnBetaController.saveLarge(message: String, open: () -> OutputStream?, began: () -> Unit): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        (open() ?: throw IOException()).use { out ->
            began()
            readLargeFile(message) { out.write(it) }.getOrThrow()
            out.flush()
        }
    }
}
