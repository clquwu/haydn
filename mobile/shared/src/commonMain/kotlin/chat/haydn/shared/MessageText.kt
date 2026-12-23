package chat.haydn.shared

/** No message is older than Haydn itself. */
private const val FIRST_MESSAGE_MS = 1_767_225_600_000L

/** When a message counts as sent. The sender's clock can be wrong, and nobody may put a message far into the future. */
internal fun messageTime(sentAtMs: Long, nowMs: Long): Long = maxOf(FIRST_MESSAGE_MS, minOf(sentAtMs, nowMs + 600_000L))

fun BetaMessage.isGif(): Boolean =
    fileMimeType.equals("image/gif", ignoreCase = true) || fileName?.endsWith(".gif", ignoreCase = true) == true

fun BetaMessage.imageLabel(): String? = when {
    isGif() -> "GIF"
    fileMimeType?.startsWith("image/", ignoreCase = true) == true -> "Photo"
    else -> null
}

/** What a quote of this message says. */
fun BetaMessage.summary(): String? =
    text?.takeIf { it.isNotBlank() } ?: imageLabel() ?: when {
        voiceDurationMs != null -> "Voice note"
        else -> fileName?.takeIf { it.isNotBlank() }
    }

/** For a message that not everyone in the group has. After a restore it isn't known any more who that was. */
fun BetaMessage.sentToSomeLabel(): String = when (notSentToNames.size) {
    0 -> "Sent to some people"
    1 -> "Not sent to ${notSentToNames.single()}"
    else -> "Not sent to ${notSentToNames.dropLast(1).joinToString()} and ${notSentToNames.last()}"
}

/** Fills in the quotes of messages that arrived or were loaded before the one they answer. */
internal fun List<BetaMessage>.withQuotes(): List<BetaMessage> {
    if (none { it.replyToEventIdHex != null && it.replyPreviewText == null }) return this
    val visible = filterNot { it.hiddenLocally }.associateBy { it.eventIdHex }
    return map { message ->
        if (message.replyToEventIdHex == null || message.replyPreviewText != null) message
        else visible[message.replyToEventIdHex]?.summary()?.let { message.copy(replyPreviewText = it.take(80)) } ?: message
    }
}
