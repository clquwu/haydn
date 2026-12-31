package chat.haydn.app

import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.UncertainAdmissionException
import chat.haydn.shared.isGifFile
import chat.haydn.shared.orSaved
import kotlinx.coroutines.CancellationException

/*
 * Everything that is sent goes through here. If it isn't clear whether something was saved, this looks, so that nobody sends
 * it twice. Each returns what to tell the user, or null if it is on its way.
 */

/** An in-flight send can fail after a device change, before the screen sees the new trust state. */
internal fun sendError(error: Throwable, fallback: String): String {
    val message = HaydnErrorCopy.send(error, fallback)
    return if (message.startsWith("Sending is paused.")) "Sending is paused. Start a new chat to keep messaging."
    else message
}

private suspend fun HaydnBetaController.problemWith(sent: Result<Unit>, chat: String, fallback: String): String? =
    when (val error = sent.orSaved { reconcileUncertainSendEvent(chat, it) }.exceptionOrNull()) {
        null -> null
        is CancellationException -> throw error
        is UncertainAdmissionException -> "This wasn’t saved. You can send it again."
        else -> sendError(error, fallback)
    }

internal suspend fun HaydnBetaController.sendTextAndCheck(chat: String, text: String, reply: String? = null): String? =
    problemWith(sendText(chat, text, reply), chat, "Couldn’t send your message. Check the chat before trying again.")

internal suspend fun HaydnBetaController.sendVoiceAndCheck(chat: String, audio: ByteArray, durationMs: Int, waveform: List<Int>, caption: String? = null): String? =
    problemWith(sendVoiceNote(chat, audio, durationMs, waveform, caption), chat, "Couldn’t send your voice note. Check your connection and try again.")

internal suspend fun HaydnBetaController.sendFileAndCheck(
    chat: String, name: String, mime: String, bytes: ByteArray, caption: String = "", viewOnce: Boolean = false,
): String? {
    val target = state.value.chatWithFiles(chat)
    if (target == null || target.isReadOnlyArchive || target.trustStatus == BetaTrustStatus.KEY_CHANGED) {
        return "Sending is paused. Open the chat and check its status."
    }
    // The chat shows both as a GIF.
    if (isGifFile(name, mime)) gifProblem(bytes)?.let { return it }
    return problemWith(sendFile(chat, name, mime, bytes, caption, viewOnce), chat, "Couldn’t send your file. Check your connection and try again.")
}

/** Also ends the reply that was being written there. */
internal suspend fun HaydnBetaController.sendFileAndCheck(
    drafts: Drafts, chat: String, name: String, mime: String, bytes: ByteArray, caption: String = "", viewOnce: Boolean = false,
): String? {
    val reply = drafts.replyIn(state.value.meAccountIdHex, chat)
    return sendFileAndCheck(chat, name, mime, bytes, caption, viewOnce).also { if (it == null) drafts.endReply(reply) }
}
