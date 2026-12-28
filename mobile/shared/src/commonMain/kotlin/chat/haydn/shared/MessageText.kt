package chat.haydn.shared

/** About how many bytes this takes in the saved state: exact for ASCII, and at most three for any other character. */
internal val String.savedLength: Long
    get() {
        var bytes = length.toLong()
        for (c in this) bytes += when {
            c < ' ' -> if (c in "\b\t\n\u000C\r") 1 else 5 // JSON writes the others as \u0000.
            c == '"' || c == '\\' -> 1
            c > '\u007f' -> 2
            else -> 0
        }
        return bytes
    }

/** No message is older than Haydn itself. */
private const val FIRST_MESSAGE_MS = 1_767_225_600_000L

/** When a message counts as sent. The sender's clock can be wrong, and nobody may put a message far into the future. */
internal fun messageTime(sentAtMs: Long, nowMs: Long): Long = maxOf(FIRST_MESSAGE_MS, minOf(sentAtMs, nowMs + 600_000L))

fun BetaMessage.isGif(): Boolean = isGifFile(fileName, fileMimeType)

/** At the end of the name of an animated WebP that somebody chose as a GIF. Older apps show it as a still photo. */
const val ANIMATED_WEBP = ".gif.webp"

fun isGifFile(name: String?, mime: String?): Boolean =
    mime.equals("image/gif", ignoreCase = true) || listOf(".gif", ANIMATED_WEBP).any { name?.endsWith(it, ignoreCase = true) == true }

fun BetaMessage.imageLabel(): String? = when {
    isGif() -> "GIF"
    fileMimeType?.startsWith("image/", ignoreCase = true) == true -> "Photo"
    else -> null
}

/** What a quote of this message says. */
fun BetaMessage.summary(): String? = if (viewOnce) (if (isDeleted) "Photo opened" else "View-once photo") else if (isDeleted) "Message deleted" else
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
