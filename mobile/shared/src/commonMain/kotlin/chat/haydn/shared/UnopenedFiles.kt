package chat.haydn.shared

import kotlinx.serialization.Serializable

/**
 * What another phone may send straight to this one before somebody opened it. Otherwise it could fill this phone or use up its
 * mobile data. Everything else waits on the servers for a tap.
 */
internal object UnopenedFiles {
    /** On mobile data, larger files wait. */
    const val MOST_ON_MOBILE = 2L * 1024 * 1024
    /** In each chat. */
    const val BYTES_PER_DAY = 100L * 1024 * 1024
    /** Of these on mobile data. Two to ten photos, and at most 300 MB in a month if somebody means harm. */
    const val MOBILE_BYTES_PER_DAY = 10L * 1024 * 1024
    /** What an offer counts at least, because the two phones have to find each other. So endless offers end too. */
    const val LEAST_BYTES = 64L * 1024
    const val DAY_MS = 24 * 60 * 60_000L

    /** [today] with so much more from [chat], null if that is too much. */
    fun take(today: Map<String, CameToday>, chat: String, bytes: Long, onMobile: Long, nowMs: Long): Map<String, CameToday>? {
        val recent = today.filterValues { nowMs - it.sinceMs in 0 until DAY_MS }
        val before = recent[chat] ?: CameToday(nowMs)
        val after = before.copy(bytes = before.bytes + bytes, onMobile = before.onMobile + onMobile)
        // Only what is asked for now can be too much.
        if (bytes > 0 && after.bytes > BYTES_PER_DAY || onMobile > 0 && after.onMobile > MOBILE_BYTES_PER_DAY) return null
        return recent + (chat to after)
    }

    /** Null if the day that began at [sinceMs] is over. */
    fun correct(today: Map<String, CameToday>, chat: String, sinceMs: Long, bytes: Long, onMobile: Long): Map<String, CameToday>? {
        val counted = today[chat]?.takeIf { it.sinceMs == sinceMs } ?: return null
        return today + (chat to counted.copy(bytes = counted.bytes + bytes, onMobile = counted.onMobile + onMobile))
    }
}

/** What came straight from the other phone of a chat without a tap. Saved, because Android closes the app often. */
@Serializable
data class CameToday(val sinceMs: Long, val bytes: Long = 0, val onMobile: Long = 0)

/** Whether one file that nobody opened may come, and may go on coming. */
internal class ComesUnopened(
    private val chat: String,
    private val sizeBytes: Long,
    private val isMetered: () -> Boolean,
    private val nowMs: () -> Long,
    /** Changes what is saved, unless the change is null. Returns what is saved then, or null. */
    private val change: suspend ((Map<String, CameToday>) -> Map<String, CameToday>?) -> Map<String, CameToday>?,
) {
    /** How much was missing when it began, and when it began to use mobile data. */
    private var atFirst: Long? = null
    private var atMobile: Long? = null
    private var sinceMs = 0L

    private fun counts(bytes: Long) = maxOf(bytes, UnopenedFiles.LEAST_BYTES)

    /** [left]: how many encrypted bytes are still missing. All of them count at once, so that several files together can't be too much. */
    suspend fun may(left: Long): Boolean {
        val isMobile = isMetered() && atMobile == null
        if (isMobile && sizeBytes > UnopenedFiles.MOST_ON_MOBILE) return false
        val isFirst = atFirst == null
        if (!isFirst && !isMobile) return true
        val saved = change { UnopenedFiles.take(it, chat, if (isFirst) counts(left) else 0, if (isMobile) counts(left) else 0, nowMs()) } ?: return false
        if (isFirst) {
            atFirst = left
            sinceMs = saved.getValue(chat).sinceMs
        }
        if (isMobile) atMobile = left
        return true
    }

    /** Afterwards only what really [came] counts. If the app was closed before, all of it does. */
    suspend fun ended(came: Long) {
        val first = atFirst ?: return
        val tooMuch = counts(first) - counts(came)
        val tooMuchOnMobile = atMobile?.let { counts(it) - counts(came - (first - it)) } ?: 0
        if (tooMuch != 0L || tooMuchOnMobile != 0L) change { UnopenedFiles.correct(it, chat, sinceMs, -tooMuch, -tooMuchOnMobile) }
    }
}

/**
 * Counts what arrives on a connection, before anybody looks at it. False as soon as more comes than was announced, or more
 * than [mostWaiting] that this phone hasn't looked at yet. Then the connection is closed.
 */
internal class ArrivingBytes(private val mostWaiting: Long) {
    /** How much may come in all. Nothing until it is known. */
    private var most = 0L
    @get:Synchronized var all = 0L
        private set
    private var waiting = 0L

    @Synchronized fun expect(bytes: Long) { most = bytes }
    @Synchronized fun came(bytes: Int): Boolean {
        all += bytes
        waiting += bytes
        return all <= most && waiting <= mostWaiting
    }
    @Synchronized fun looked(bytes: Int) { waiting -= bytes }
}
