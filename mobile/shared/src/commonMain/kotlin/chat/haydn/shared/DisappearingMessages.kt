package chat.haydn.shared

/** Timer choices and expiry rules for disappearing messages. */
object DisappearingMessages {
    /** Seconds. 0 turns the timer off. */
    val OPTIONS: List<Int> = listOf(0, 3_600, 86_400, 604_800)

    fun isValidTimer(seconds: Int): Boolean = seconds == 0 || seconds in 60..2_592_000

    /** What to choose from. Another app can have set a time that isn't in [OPTIONS]. */
    fun choices(current: Int): List<Int> = (OPTIONS + current).distinct().sorted()

    fun label(seconds: Int): String {
        if (seconds <= 0) return "Off"
        var left = seconds
        return listOf(86_400 to "day", 3_600 to "hour", 60 to "minute", 1 to "second").mapNotNull { (size, unit) ->
            val count = left / size
            left %= size
            if (count == 0) null else if (count == 1) "1 $unit" else "$count ${unit}s"
        }.joinToString(" ")
    }

    /** The line everyone in the chat sees when the timer changes. */
    fun notice(who: String?, seconds: Int): String = when {
        seconds <= 0 -> "${who ?: "You"} turned off disappearing messages"
        else -> "${who ?: "You"} set new messages to disappear after ${label(seconds)}"
    }

    fun deadline(createdAtMs: Long, timerSeconds: Int): Long? =
        if (timerSeconds > 0) createdAtMs + timerSeconds * 1_000L else null

    const val ENDED_EARLY = "A disappearing message ended before it arrived. If that seems wrong, check the time on both phones."

    /** Until when the note about it stays: as long as the message would have. Null if there is nothing to say. */
    fun endedEarly(event: HaydnEvent, nowMs: Long): Long? {
        val expires = event.expiresAtMs ?: return null
        val lasts = expires - event.createdAtMs
        val isMessage = event.kind is EventKind.Text || event.kind is EventKind.VoiceNote || event.kind is EventKind.ViewOnce || event.kind is EventKind.FileCard || event.kind is EventKind.LargeFile
        return if (isMessage && lasts > 0 && expires <= nowMs) nowMs + lasts else null
    }

    /**
     * The deadline a receiving phone uses. The sender's clock may run ahead, so a message never stays
     * longer than its own timer after it arrives. [knownMs] is the deadline from when it did, if this isn't the first time.
     */
    fun localDeadline(event: HaydnEvent, nowMs: Long, knownMs: Long? = null): Long? = event.expiresAtMs?.let { expires ->
        minOf(expires, nowMs + (expires - event.createdAtMs).coerceAtLeast(0L), knownMs ?: Long.MAX_VALUE)
    }
}

internal fun BetaMessage.isExpired(nowMs: Long): Boolean = expiresAtMs?.let { it <= nowMs } == true

/** Removes messages past their deadline, and any quote of them. Returns null when nothing changed. */
internal fun List<BetaMessage>.withoutExpired(nowMs: Long): List<BetaMessage>? {
    val expired = filter { it.isExpired(nowMs) }.mapTo(HashSet()) { it.eventIdHex }
    // A quote carries its own deadline, because the quoted message may not be loaded.
    fun quotesExpired(m: BetaMessage) = m.replyPreviewText != null &&
        (m.replyToEventIdHex in expired || m.replyExpiresAtMs?.let { it <= nowMs } == true)
    if (expired.isEmpty() && none(::quotesExpired)) return null
    return filterNot { it.eventIdHex in expired }.map { if (quotesExpired(it)) it.copy(replyPreviewText = null) else it }
}

internal fun BetaConversation.withoutExpired(nowMs: Long): BetaConversation? {
    val left = messages.withoutExpired(nowMs) ?: return null
    return copy(messages = left).withoutUnread(messages.filter { it.isExpired(nowMs) }.mapTo(HashSet()) { it.eventIdHex })
}

/** When the next message or quote in it disappears, or [Long.MAX_VALUE]. */
internal val BetaConversation.nextDeadlineMs: Long
    get() = messages.minOfOrNull {
        minOf(it.expiresAtMs ?: Long.MAX_VALUE, it.replyExpiresAtMs.takeIf { _ -> it.replyPreviewText != null } ?: Long.MAX_VALUE)
    } ?: Long.MAX_VALUE

/** [gone] may also be in an older page of the chat. */
internal fun BetaConversation.withoutUnread(gone: Set<String>): BetaConversation {
    val unread = unreadIds.filterNot { it in gone }
    return if (unread.size == unreadIds.size) this else copy(unreadIds = unread, unreadCount = unreadCount - (unreadIds.size - unread.size))
}
