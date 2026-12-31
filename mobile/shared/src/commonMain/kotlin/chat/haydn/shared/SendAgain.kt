package chat.haydn.shared

import kotlinx.serialization.Serializable

/*
 * A file that the servers lost comes again by itself: the phone that misses it asks, and the one that sent it brings the same
 * encrypted parts to another server. This should hardly ever happen, so both sides are strict.
 */

/** What this phone knows about a file that it can't get. */
@Serializable
data class LostFile(
    val chat: String,
    /** Its servers haven't answered since then. */
    val silentSinceMs: Long? = null,
    /** This phone asks then. In a group everybody waits for a different time, so that one question is enough. */
    val askAtMs: Long? = null,
    /** This phone asked, or somebody else in the group did. */
    val askedAtMs: Long? = null,
    /** Where the new copy is. */
    val servers: List<String> = emptyList(),
    val foundAtMs: Long? = null,
)

/** A file that this phone brings to a server again, or did. */
@Serializable
data class GivenAgain(val chat: String, val atMs: Long, val bytes: Long, val tries: Int = 0, val isDone: Boolean = false)

/** What a chat says about a file that isn't there. */
enum class FileSearch { COMING, GONE, WAITS }

object SendAgain {
    const val DAY_MS = 24 * 3_600_000L
    const val WEEK_MS = 7 * DAY_MS
    /** The new copy of a photo is usually there sooner. */
    const val LONGEST_WAIT_MS = 60_000L
    /** Whoever sent it may be offline for days. After this nobody waits any more. */
    const val HOPE_MS = 2 * WEEK_MS
    /** A server that doesn't answer for so long counts as gone. */
    const val OUT_FOR_MS = DAY_MS
    /** So much a phone asks for in one chat in a day, and so much it brings again. */
    const val MOST_A_DAY = 10
    const val MOST_BYTES_A_DAY = 100L * 1024 * 1024
    /** On mobile data. Larger ones wait for Wi-Fi. */
    const val SMALL_ENOUGH = 2L * 1024 * 1024
    const val MOST_TRIES = 5
    private const val MOST_KEPT = 200

    private fun Long?.isWithin(time: Long, nowMs: Long) = this != null && nowMs - this < time

    /** Servers usually keep files for 7 days. What nobody looked at until then is loaded shortly before, so that it isn't lost. */
    fun goesSoon(ageMs: Long): Boolean = ageMs in 5 * DAY_MS..<WEEK_MS

    /** What to note when a file is gone. Null if nobody should ask now: it was asked for already, or there were many. */
    fun toAsk(known: Map<String, LostFile>, id: String, chat: String, isGroup: Boolean, random: Double, nowMs: Long): LostFile? {
        val before = known[id]
        if (before != null && listOf(before.askAtMs, before.askedAtMs, before.foundAtMs).any { it.isWithin(WEEK_MS, nowMs) }) return null
        if (known.values.count { it.chat == chat && (it.askedAtMs ?: it.askAtMs).isWithin(DAY_MS, nowMs) } >= MOST_A_DAY) return null
        return LostFile(chat, askAtMs = if (isGroup) nowMs + (random * LONGEST_WAIT_MS).toLong() else nowMs)
    }

    /** This phone still has to ask. Somebody else's question, or the new copy, came first otherwise. */
    fun isDue(lost: LostFile?): Boolean = lost?.askAtMs != null && lost.askedAtMs == null && lost.foundAtMs == null

    fun isOutForLong(lost: LostFile?, nowMs: Long): Boolean = lost?.silentSinceMs?.let { nowMs - it > OUT_FOR_MS } == true

    /** Somebody in the group asked for a file that this phone doesn't have either. */
    fun heardQuestion(before: LostFile?, chat: String, nowMs: Long): LostFile =
        if (before?.foundAtMs.isWithin(WEEK_MS, nowMs)) checkNotNull(before) else (before ?: LostFile(chat)).copy(askedAtMs = nowMs, servers = emptyList(), foundAtMs = null)

    fun found(before: LostFile?, chat: String, servers: List<String>, nowMs: Long): LostFile =
        (before ?: LostFile(chat)).copy(servers = servers, foundAtMs = nowMs, silentSinceMs = null)

    fun search(lost: LostFile?, nowMs: Long): FileSearch =
        if (lost != null && lost.foundAtMs == null && (lost.askedAtMs ?: lost.askAtMs).isWithin(HOPE_MS, nowMs)) FileSearch.COMING else FileSearch.GONE

    /** Whether to bring a file again that somebody asks for. */
    fun mayGive(given: Map<String, GivenAgain>, id: String, chat: String, bytes: Long, nowMs: Long): Boolean {
        if (given[id]?.atMs.isWithin(WEEK_MS, nowMs)) return false
        val today = given.values.filter { it.chat == chat && it.atMs.isWithin(DAY_MS, nowMs) }
        return today.size < MOST_A_DAY && today.sumOf { it.bytes } + bytes <= MOST_BYTES_A_DAY
    }

    fun isWaiting(given: GivenAgain, isMetered: Boolean, nowMs: Long): Boolean =
        !given.isDone && given.tries < MOST_TRIES && given.atMs.isWithin(WEEK_MS, nowMs) && (!isMetered || given.bytes <= SMALL_ENOUGH)

    fun trimLost(all: Map<String, LostFile>, nowMs: Long): Map<String, LostFile> =
        all.filterValues { it.lastMs.isWithin(HOPE_MS, nowMs) }.newest { it.lastMs }

    fun trimGiven(all: Map<String, GivenAgain>, nowMs: Long): Map<String, GivenAgain> = all.filterValues { it.atMs.isWithin(WEEK_MS, nowMs) }.newest { it.atMs }

    private val LostFile.lastMs: Long get() = listOfNotNull(silentSinceMs, askAtMs, askedAtMs, foundAtMs).maxOrNull() ?: 0

    private fun <T> Map<String, T>.newest(at: (T) -> Long): Map<String, T> =
        if (size <= MOST_KEPT) this else entries.sortedByDescending { at(it.value) }.take(MOST_KEPT).associate { it.key to it.value }
}
