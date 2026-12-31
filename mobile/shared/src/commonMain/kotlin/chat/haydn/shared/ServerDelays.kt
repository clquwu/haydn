package chat.haydn.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/**
 * How long requests took on their [ways], as "forwarder > server" with the shortest time of each day. It comes from requests that
 * are sent anyway, stays on this phone and is never logged.
 */
@Serializable
data class ServerDelays(val ways: Map<String, Map<Long, Int>> = emptyMap()) {
    /** From the phone through [forwarder] to [server] and back. Null until there are [LEAST_DAYS]: a trip shouldn't change anything. */
    fun through(forwarder: String, server: String): Int? = usual(wayOf(forwarder, server))

    /** The better way when two servers belong together: either can pass on to the other. */
    fun between(one: String, other: String): Int? = listOfNotNull(through(one, other), through(other, one)).minOrNull()

    /** How close [server] is itself, from what it passed on. */
    fun to(server: String): Int? {
        val start = wayOf(server, "")
        return ways.keys.filter { it.startsWith(start) }.mapNotNull(::usual).minOrNull()
    }

    private fun usual(way: String): Int? {
        val days = ways[way] ?: return null
        if (days.size < LEAST_DAYS) return null
        val times = days.entries.sortedByDescending { it.key }.take(DAYS).map { it.value }.sorted()
        return times[times.size / 2]
    }

    fun with(measured: Map<String, Int>, day: Long): ServerDelays {
        val next = ways.mapValues { (_, days) -> days.filterKeys { day - it in 0 until KEPT_DAYS } }.filterValues { it.isNotEmpty() }.toMutableMap()
        for ((way, ms) in measured) next[way] = next[way].orEmpty().let { it + (day to minOf(ms, it[day] ?: ms)) }
        return if (next == ways) this else ServerDelays(next)
    }

    companion object {
        const val LEAST_DAYS = 3
        private const val DAYS = 7
        private const val KEPT_DAYS = 30L

        fun wayOf(forwarder: String, server: String) = "${OhttpRoutingPolicy.normalizeOrigin(forwarder)} > ${OhttpRoutingPolicy.normalizeOrigin(server)}"

        /** At least 40 ms and a third longer. */
        fun isMuch(ms: Int, thanMs: Int): Boolean = ms - thanMs >= 40 && ms * 3L >= thanMs * 4L
    }
}

/** Collects a few times on each way and day, until they are saved. */
class DelayWatch {
    private class Seen(val day: Long, val counts: Map<String, Int>, val times: Map<String, Int>)

    private val state = MutableStateFlow(Seen(0, emptyMap(), emptyMap()))

    fun took(forwarder: String, server: String, ms: Long, day: Long) = state.update { seen ->
        val now = if (seen.day == day) seen else Seen(day, emptyMap(), emptyMap())
        val way = ServerDelays.wayOf(forwarder, server)
        val count = now.counts[way] ?: 0
        if (count >= A_DAY || ms !in 1..60_000) return@update now
        Seen(day, now.counts + (way to count + 1), now.times + (way to minOf(ms.toInt(), now.times[way] ?: Int.MAX_VALUE)))
    }

    /** What is new since the last call, with its day. */
    fun take(): Pair<Map<String, Int>, Long> {
        val seen = state.value
        state.update { Seen(it.day, it.counts, if (it.day == seen.day) it.times.filter { (way, ms) -> seen.times[way] != ms } else it.times) }
        return seen.times to seen.day
    }

    private companion object {
        /** The first request of a day also opens the connection, so one alone would say little. */
        const val A_DAY = 5
    }
}

/**
 * Since when servers are down. A short outage must not move any chat, such as a restart at night, and neither may two of them
 * with a phone in between that slept.
 */
class DownTimes {
    private class Down(val sinceMs: Long, val seenMs: Long)

    private val state = MutableStateFlow(emptyMap<String, Down>())

    fun note(down: Set<String>, nowMs: Long) = state.update { before ->
        down.associateWith { server -> Down(before[server]?.takeIf { nowMs - it.seenMs in 0..LONGEST_GAP_MS }?.sinceMs ?: nowMs, nowMs) }
    }

    /** Down for ten minutes and a bit, which is different for each [key], so that not all chats move at once. */
    fun isOut(server: String, key: String, nowMs: Long): Boolean {
        val since = state.value[server]?.sinceMs ?: return false
        val more = PlatformCrypto.sha256("$key|$server".encodeToByteArray())[0].toInt().and(0xff) * SPREAD_MS / 256
        return nowMs - since >= REPLACE_AFTER_MS + more
    }

    companion object {
        const val REPLACE_AFTER_MS = 10 * 60_000L
        const val SPREAD_MS = 10 * 60_000L
        private const val LONGEST_GAP_MS = 30 * 60_000L
    }
}
