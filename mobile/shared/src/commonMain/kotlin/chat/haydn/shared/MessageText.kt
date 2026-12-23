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

/** The message that a reply to [id] quotes, unless it is hidden on this phone. */
internal fun List<BetaMessage>.quoted(id: String?): BetaMessage? =
    if (id == null) null else firstOrNull { it.eventIdHex == id && !it.hiddenLocally }

/**
 * Fills in the quotes of messages that arrived or were loaded before the one they answer, and takes out those of
 * hidden ones. [hidden] are those that may not be loaded.
 */
internal fun List<BetaMessage>.withQuotes(hidden: Set<String> = emptySet()): List<BetaMessage> {
    if (none { it.replyToEventIdHex != null }) return this
    val (gone, visible) = partition { it.hiddenLocally || it.eventIdHex in hidden }
    val hiddenIds = hidden + gone.map { it.eventIdHex }
    val quotable = visible.associateBy { it.eventIdHex }
    return map { message ->
        val target = message.replyToEventIdHex ?: return@map message
        when {
            target in hiddenIds -> if (message.replyPreviewText == null) message else message.copy(replyPreviewText = null)
            message.replyPreviewText != null -> message
            else -> quotable[target]?.summary()?.let { message.copy(replyPreviewText = it.take(80)) } ?: message
        }
    }
}
