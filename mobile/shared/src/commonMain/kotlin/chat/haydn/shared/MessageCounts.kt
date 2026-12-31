package chat.haydn.shared

import kotlinx.serialization.Serializable

/*
 * How a phone notices that a message got lost, for example because a server took it and never gave it to anybody.
 *
 * - Whoever sends numbers what the other person would miss, inside the encrypted message, so no server sees it. Everything
 *   else says how many there were so far. A number that never came is a message that got lost.
 * - A phone that misses one reads both servers of the chat to the end, waits a little, and asks for it in the chat. The other
 *   phone sends the same message again, through the other server. If that doesn't help, a line in the chat says so.
 * - Everything also says up to which number this phone has it all. That is how a sender hears that the last message arrived.
 *   If they don't, they say once more how many there were, through the other server, and the other phone can ask.
 */

/** Until then a message counts as late, not as lost. */
internal const val LATE_MS = 10_000L

/** The most that one question or answer is about. */
internal const val MOST_ASKED = 50

private const val MOST_MISSING = 200
/** More at once is no loss but somebody who counts wrong. */
private const val MOST_AT_ONCE = 1_000
private const val MOST_ASKS = 3
private const val MOST_TIMES_AGAIN = 3
private const val MOST_REMEMBERED = 200
private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS

/** How long to wait at each step. */
internal class Patience(
    val beforeAsking: Long,
    /** If one of the servers didn't answer. */
    val withoutSecondServer: Long,
    val beforeAskingAgain: Long,
    /** After the question, if the other phone was there since. */
    val forAnswer: Long,
    val forPhoneThatIsOff: Long,
    /** Whether something is sent only to say how far this phone is. */
    val saysHowFar: Boolean,
) {
    companion object {
        val SERVERS = Patience(MINUTE_MS, 10 * MINUTE_MS, 6 * HOUR_MS, HOUR_MS, DAY_MS, saysHowFar = true)

        /** There a message can take hours, and phones leave it again every two days until the other one has it. */
        val QUILIBRIUM = Patience(6 * HOUR_MS, 6 * HOUR_MS, 2 * DAY_MS, 2 * DAY_MS, 5 * DAY_MS, saysHowFar = false)
    }
}

/** Not even this long after it, a sender hears that their last message arrived. */
private const val UNSURE_MS = HOUR_MS
/** What came is confirmed after this long, if nothing else was sent until then. */
private const val CONFIRM_MS = 10 * MINUTE_MS

@Serializable
data class MissingMessage(
    val number: Long,
    val sinceMs: Long,
    /** When every server of the chat had been read to the end without it. */
    val lookedAtMs: Long = 0,
    val firstAskedAtMs: Long = 0,
    val askedAtMs: Long = 0,
    val asks: Int = 0,
)

/** A line in the chat about messages that didn't arrive. */
@Serializable
data class LostLine(val eventIdHex: String, val numbers: List<Long>)

/** What two phones know of each other's messages in one chat. In a group, this is about one member and only what comes. */
@Serializable
data class MessageCounts(
    /** The last number that this phone gave out, and when. */
    val sent: Long = 0,
    val sentAtMs: Long = 0,
    /** Up to here the other phone has everything. */
    val theyHave: Long = 0,
    /** The value of [sent] that was said once more, because nobody confirmed it. */
    val saidAgain: Long = 0,
    /** Numbers of messages that were taken back before they were sent. The other phone has to hear it, or it would miss them. */
    val takenBack: List<Long> = emptyList(),
    /** What the other phone asked for, and how often it got each. */
    val wanted: List<Long> = emptyList(),
    val timesAgain: Map<Long, Int> = emptyMap(),
    /** The highest number that came. Null for somebody whose messages this phone doesn't read from the first one on. */
    val came: Long? = 0,
    val missing: List<MissingMessage> = emptyList(),
    /** Since when something came that this phone didn't confirm. 0 if there is nothing. */
    val unconfirmedSinceMs: Long = 0,
    /** When something last came. */
    val heardAtMs: Long = 0,
    val lines: List<LostLine> = emptyList(),
    /** In a group: numbers above [came] that came over Quilibrium, while those before them may still be on their way. */
    val ahead: List<Long> = emptyList(),
) {
    /** Up to which number this phone has everything, or has stopped waiting for it. */
    val have: Long get() = missing.minOfOrNull { it.number - 1 } ?: came ?: 0L

    // --- What comes ---

    /** One of the other person's messages came. */
    fun withNumber(number: Long, atMs: Long, nowMs: Long, awayUntilMs: Long = 0): MessageCounts =
        upTo(number - 1, atMs, nowMs, awayUntilMs).withoutMissing(setOf(number))
            .let { it.copy(came = maxOf(it.came ?: 0, number), unconfirmedSinceMs = if (it.unconfirmedSinceMs == 0L) nowMs else it.unconfirmedSinceMs) }

    /**
     * There were messages up to [number] before [atMs]. This phone was away until [awayUntilMs] for longer than servers keep
     * anything, so what is missing from before that isn't lost through anybody's fault.
     */
    fun upTo(number: Long, atMs: Long, nowMs: Long, awayUntilMs: Long = 0): MessageCounts {
        val from = came ?: number
        if (number <= from) return copy(came = from.coerceAtLeast(0), heardAtMs = nowMs)
        val new = if (atMs < awayUntilMs || number - from > MOST_AT_ONCE) emptyList() else (from + 1..number).filter { it !in ahead }.map { MissingMessage(it, nowMs) }
        return copy(came = number, missing = (missing + new).takeLast(MOST_MISSING), heardAtMs = nowMs, ahead = ahead.filter { it > number })
    }

    /** One of a group member's letters came, and it says nothing about those before it. */
    fun withNumberAhead(number: Long): MessageCounts {
        val last = came ?: return this
        if (number <= last) return withoutMissing(setOf(number))
        val known = (ahead + number).toHashSet()
        var next = last
        while (known.remove(next + 1)) next++
        return copy(came = next, ahead = known.sorted().takeLast(MOST_MISSING))
    }

    /** They came, or nobody has to wait for them. */
    fun withoutMissing(numbers: Set<Long>): MessageCounts {
        if (missing.none { it.number in numbers } && lines.none { line -> line.numbers.any { it in numbers } }) return this
        return copy(
            missing = missing.filter { it.number !in numbers },
            lines = lines.map { it.copy(numbers = it.numbers - numbers) }.filter { it.numbers.isNotEmpty() },
        )
    }

    /** What an [event] of the other person says about both sides. */
    fun heard(event: HaydnEvent, nowMs: Long, awayUntilMs: Long = 0): MessageCounts {
        var next = copy(theyHave = maxOf(theyHave, minOf(event.have, sent)), heardAtMs = nowMs)
        event.number?.let { next = next.withNumber(it, event.createdAtMs, nowMs, awayUntilMs) }
        event.numbersBefore?.let { next = next.upTo(it, event.createdAtMs, nowMs, awayUntilMs) }
        return when (val kind = event.kind) {
            is EventKind.SendAgain -> next.copy(wanted = (next.wanted + kind.numbers).distinct().takeLast(MOST_MISSING))
            is EventKind.NotComing -> next.withoutMissing(kind.numbers.toSet())
            is EventKind.HowFar -> if (kind.asks && next.unconfirmedSinceMs == 0L) next.copy(unconfirmedSinceMs = nowMs) else next
            else -> next
        }
    }

    // --- What goes ---

    /** [event] with its number, and with how far this phone is. */
    fun counted(event: HaydnEvent, nowMs: Long): Pair<HaydnEvent, MessageCounts> {
        val next = copy(unconfirmedSinceMs = 0)
        if (!event.kind.isMissedWhenLost) return event.copy(numbersBefore = sent, have = have) to next
        return event.copy(number = sent + 1, have = have) to next.copy(sent = sent + 1, sentAtMs = nowMs)
    }

    fun withTakenBack(numbers: List<Long>): MessageCounts =
        if (numbers.isEmpty()) this else copy(takenBack = (takenBack + numbers).distinct().takeLast(MOST_MISSING))

    fun withSentAgain(numbers: Collection<Long>): MessageCounts =
        copy(timesAgain = (timesAgain + numbers.map { it to (timesAgain[it] ?: 0) + 1 }).entries.sortedBy { it.key }.takeLast(MOST_REMEMBERED).associate { it.key to it.value })

    fun mayGoAgain(number: Long): Boolean = (timesAgain[number] ?: 0) < MOST_TIMES_AGAIN

    // --- What to do next ---

    /** Whether the other server of the chat should be read too. */
    fun wantsLook(nowMs: Long): Boolean = missing.any { it.lookedAtMs == 0L && it.asks == 0 && nowMs - it.sinceMs >= LATE_MS }

    /** Every server was read to the end, beginning at [startedAtMs]. */
    fun looked(startedAtMs: Long): MessageCounts {
        fun isNew(it: MissingMessage) = it.lookedAtMs == 0L && startedAtMs - it.sinceMs >= LATE_MS
        return if (missing.none(::isNew)) this else copy(missing = missing.map { if (isNew(it)) it.copy(lookedAtMs = startedAtMs) else it })
    }

    private fun isDueToAsk(it: MissingMessage, nowMs: Long, patience: Patience): Boolean =
        if (it.asks > 0) it.asks < MOST_ASKS && nowMs - it.askedAtMs >= patience.beforeAskingAgain
        else nowMs - it.sinceMs >= if (it.lookedAtMs != 0L) patience.beforeAsking else patience.withoutSecondServer

    internal fun toAsk(nowMs: Long, patience: Patience): List<Long> =
        missing.filter { isDueToAsk(it, nowMs, patience) }.map { it.number }.take(MOST_ASKED)

    fun withAsked(numbers: Collection<Long>, nowMs: Long): MessageCounts = copy(
        missing = missing.map {
            if (it.number !in numbers) it
            else it.copy(firstAskedAtMs = if (it.asks == 0) nowMs else it.firstAskedAtMs, askedAtMs = nowMs, asks = it.asks + 1)
        },
    )

    private fun isGivenUp(it: MissingMessage, nowMs: Long, patience: Patience): Boolean {
        val waitedMs = nowMs - it.firstAskedAtMs
        val wasThere = heardAtMs - it.firstAskedAtMs >= MINUTE_MS
        return it.asks > 0 && (waitedMs >= patience.forPhoneThatIsOff || wasThere && waitedMs >= patience.forAnswer)
    }

    internal fun toGiveUp(nowMs: Long, patience: Patience): List<Long> = missing.filter { isGivenUp(it, nowMs, patience) }.map { it.number }

    /** In a group nobody is asked: each member brings a message to both servers. */
    fun toGiveUpInGroup(nowMs: Long): List<Long> =
        missing.filter { it.lookedAtMs - it.sinceMs >= HOUR_MS || nowMs - it.sinceMs >= 3 * DAY_MS }.map { it.number }

    /** The same as [looked], but an hour later, because a second server can have been down. */
    fun lookedInGroup(startedAtMs: Long): MessageCounts {
        fun isNew(it: MissingMessage) = it.lookedAtMs - it.sinceMs < HOUR_MS && startedAtMs - it.sinceMs >= HOUR_MS
        return if (missing.none(::isNew)) this else copy(missing = missing.map { if (isNew(it)) it.copy(lookedAtMs = startedAtMs) else it })
    }

    fun wantsLookInGroup(nowMs: Long): Boolean = missing.any { it.lookedAtMs - it.sinceMs < HOUR_MS && nowMs - it.sinceMs >= HOUR_MS }

    /** They are waited for no longer, and [line] says so. */
    fun givenUp(numbers: List<Long>, line: String): MessageCounts =
        if (numbers.isEmpty()) this
        else copy(missing = missing.filter { it.number !in numbers }, lines = (lines + LostLine(line, numbers)).takeLast(MOST_REMEMBERED))

    /** The other phone should hear how far this one is, although there is nothing else to say. */
    internal fun owesWord(nowMs: Long, patience: Patience): Boolean =
        patience.saysHowFar && unconfirmedSinceMs != 0L && nowMs - unconfirmedSinceMs >= CONFIRM_MS

    /** The last messages may be lost: the other phone never said that it has them. */
    internal fun isUnsure(nowMs: Long, patience: Patience): Boolean =
        patience.saysHowFar && theyHave < sent && saidAgain < sent && nowMs - sentAtMs >= UNSURE_MS

    /** [mayLook] is false for a while after the other server was tried. */
    internal fun hasWork(nowMs: Long, patience: Patience, mayLook: Boolean = true): Boolean =
        wanted.isNotEmpty() || takenBack.isNotEmpty() || (mayLook && wantsLook(nowMs)) || toAsk(nowMs, patience).isNotEmpty() ||
            missing.any { isGivenUp(it, nowMs, patience) } || owesWord(nowMs, patience) || isUnsure(nowMs, patience)
}

/** What people would miss. What only connects two phones, or says who is typing, is worth nothing later. */
internal val EventKind.isMissedWhenLost: Boolean
    get() = when (this) {
        is EventKind.Text, is EventKind.VoiceNote, is EventKind.FileCard, is EventKind.ViewOnce, is EventKind.LargeFile -> true
        is EventKind.Edit, is EventKind.Delete, is EventKind.DisappearingTimer, is EventKind.GroupKeys -> true
        else -> false
    }

internal fun lostLineText(name: String, count: Int): String =
    if (count == 1) "A message from $name didn’t arrive." else "$count messages from $name didn’t arrive."
