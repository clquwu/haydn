package chat.haydn.shared

import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** What the parts of one file have in common: its size, and which servers have the parts before. The next one goes there too. */
class WholeFile(val bytes: Int, val servers: List<String>, /** They had it once. Others come first. */ val lostBy: List<String> = emptyList())

/**
 * Where a file goes that isn't kept on all servers of a chat: where there is room, then where it is clearly faster, and
 * otherwise to one that we know, because that also keeps a copy on Sia.
 *
 * It learns only from files that are sent anyway. All of this is about ways, which are a server and the one in between
 * that passes everything on, see [ServerDelays.wayOf]. It stays in the memory of this phone, and is never sent or logged.
 */
class UploadChoice(private val random: Random = Random.Default) {
    /** The last file and the one before it, in milliseconds for a MB. */
    private data class Speed(val last: Double, val before: Double?, val atMs: Long, val network: Int) {
        /** The better one, so that a single bad moment counts for nothing. */
        val msPerMb get() = minOf(last, before ?: last)
    }
    private data class Pause(val times: Int, val untilMs: Long)
    private data class Known(
        val speeds: Map<String, Speed> = emptyMap(),
        /** Clearly slower than another one. */
        val slow: Map<String, Pause> = emptyMap(),
        /** Didn't take a file that another one took right after. */
        val refused: Map<String, Pause> = emptyMap(),
        /** This phone's lot for a server that gets tight, from 0 to 1. */
        val lots: Map<String, Double> = emptyMap(),
        /** Left because its room got tight. */
        val leftUntilMs: Map<String, Long> = emptyMap(),
        val lookedAtMs: Long? = null,
        val sending: Int = 0,
        val started: Int = 0,
        /** Files that are there, by name. */
        val there: Map<String, Pair<List<String>, Long>> = emptyMap(),
    )

    private val state = MutableStateFlow(Known())

    /** What the choice for one file depends on. [network] is another number after each change of the connection. */
    class Now(val atMs: Long, val network: Int, val way: (String) -> String, val roomOf: (String) -> Room, val isKnown: (String) -> Boolean)

    /** False: only if nothing else is left, however many people could read it there. */
    fun mayTake(server: String, now: Now): Boolean =
        now.roomOf(server).let { it != Room.FULL && it != Room.STOPPED } && !state.value.refused.isOn(now.way(server), now.atMs)

    /** [servers] for a file with [bytes], the best first. They come in the order that counts if nothing else does. */
    fun order(servers: List<String>, bytes: Int, now: Now): List<String> {
        noteRooms(servers, now)
        val known = state.value
        fun isSlow(server: String) = known.slow.isOn(now.way(server), now.atMs)
        val (good, others) = servers.partition { mayTake(it, now) && !hasLeft(it, now) }
        val best = good.sortedWith(compareBy({ isSlow(it) }, { !now.isKnown(it) }))
        val rest = others.sortedWith(compareBy({ !mayTake(it, now) }, { isSlow(it) }, { !now.isKnown(it) }))
        return (listOfNotNull(toLookAt(best, ::isSlow, bytes, now)) + best + rest).distinct()
    }

    /** One that nothing is known about here gets a single file, if the usual one took long and there is something to gain. */
    private fun toLookAt(best: List<String>, isSlow: (String) -> Boolean, bytes: Int, now: Now): String? {
        val usual = best.firstOrNull()?.let { speedOf(it, now) } ?: return null
        if (bytes < LEAST_BYTES || usual.msPerMb * bytes / MB < WORTH_LOOKING_MS) return null
        val other = best.drop(1).firstOrNull { !isSlow(it) && speedOf(it, now) == null } ?: return null
        val before = state.getAndUpdate { if (it.mayLook(now.atMs)) it.copy(lookedAtMs = now.atMs) else it }
        return other.takeIf { before.mayLook(now.atMs) }
    }

    private fun Known.mayLook(nowMs: Long) = lookedAtMs == null || nowMs - lookedAtMs !in 0 until LOOK_EVERY_MS

    private fun speedOf(server: String, now: Now): Speed? = state.value.speedOn(now.way(server), now)
    private fun Known.speedOn(way: String, now: Now) = speeds[way]?.takeIf { it.network == now.network && now.atMs - it.atMs in 0 until SPEED_COUNTS_MS }

    private fun Map<String, Pause>.isOn(way: String, nowMs: Long) = this[way]?.let { nowMs < it.untilMs } == true

    // --- Room ---

    private fun hasLeft(server: String, now: Now) = state.value.leftUntilMs[now.way(server)]?.let { now.atMs < it } == true

    /**
     * Most phones leave a server when it gets tight, and each comes back at another time after that. Those that stay
     * use what is left there slowly, so that they don't all have to go at the moment when it is full.
     */
    private fun noteRooms(servers: List<String>, now: Now) = state.update { known ->
        var next = known
        for (server in servers) {
            val room = now.roomOf(server)
            if (room == Room.FREE) continue
            val way = now.way(server)
            val lot = next.lots[way] ?: random.nextDouble()
            next = next.copy(lots = next.lots + (way to lot))
            if (room == Room.TIGHT && lot >= LEAVE_WHEN_TIGHT || (next.leftUntilMs[way] ?: 0) > now.atMs + STAY_AWAY_MS / 2) continue
            next = next.copy(leftUntilMs = next.leftUntilMs + (way to now.atMs + STAY_AWAY_MS / 2 + upTo(STAY_AWAY_MS)))
        }
        next
    }

    /** [server] didn't take it, but another one did. So it isn't this phone's connection. */
    fun refused(server: String, now: Now) = state.update { known ->
        val way = now.way(server)
        known.copy(refused = known.refused + (way to known.refused[way].next(FIRST_REFUSAL_MS, LONGEST_REFUSAL_MS, now.atMs)))
    }

    /** Longer each time, and never as long as on other phones. */
    private fun Pause?.next(firstMs: Long, longestMs: Long, nowMs: Long): Pause {
        val times = (this?.times ?: 0) + 1
        val ms = (firstMs shl minOf(times - 1, 10)).coerceAtMost(longestMs)
        return Pause(times, nowMs + ms + upTo(ms))
    }

    private fun upTo(ms: Long) = random.nextLong(ms)

    // --- Speed ---

    /** How one file got there. */
    inner class Upload internal constructor(private val number: Int?) {
        /** All of it took [ms], through the server in between and with the answer. */
        fun arrived(server: String, name: String, bytes: Int, ms: Long, now: Now) {
            val way = now.way(server)
            state.update { known ->
                val before = known.there[name]?.first.orEmpty()
                known.copy(
                    // Small ones also get through when an address has sent too much.
                    refused = if (bytes >= LEAST_BYTES) known.refused - way else known.refused,
                    there = (known.there + (name to ((before + server).distinct() to now.atMs))).entries.filter { now.atMs - it.value.second < IS_THERE_MS }
                        .takeLast(MOST_NAMES).associate { it.key to it.value },
                ).let {
                    // While two share the connection, the time says little.
                    val alone = number != null && it.sending == 1 && it.started == number
                    if (alone && bytes >= LEAST_BYTES && ms > 0) it.measured(way, ms * MB.toDouble() / bytes, now) else it
                }
            }
        }

        internal fun ended() = number?.let { state.update { it.copy(sending = it.sending - 1) } }
    }

    /** [upload] sends one file of [bytes] to one server. */
    suspend fun <T> during(bytes: Int, upload: suspend (Upload) -> T): T {
        val isLarge = bytes >= LEAST_BYTES
        val before = if (isLarge) state.getAndUpdate { it.copy(sending = it.sending + 1, started = it.started + 1) } else null
        val one = Upload(before?.let { it.started + 1 }?.takeIf { before.sending == 0 } ?: if (isLarge) 0 else null)
        return try { upload(one) } finally { one.ended() }
    }

    private fun Known.measured(way: String, msPerMb: Double, now: Now): Known {
        val old = speedOn(way, now)
        val all = speeds + (way to Speed(msPerMb, old?.last, now.atMs, now.network))
        val next = copy(speeds = all)
        val here = all.keys.mapNotNull { one -> next.speedOn(one, now)?.let { one to it } }
        return here.fold(next) { known, (one, its) ->
            val fastest = here.filter { it.first != one }.minOfOrNull { it.second.msPerMb } ?: return@fold known
            val was = slow[one]
            when {
                was != null && now.atMs < was.untilMs ->
                    if (isClearly(its.msPerMb, fastest, STILL_SLOWER)) known else known.copy(slow = known.slow - one)
                !isClearly(its.msPerMb, fastest, CLEARLY_SLOWER) -> if (one == way) known.copy(slow = known.slow - one) else known
                its.before == null && was == null -> known
                // After that it begins anew, with nothing against it.
                else -> known.copy(slow = known.slow + (one to was.next(FIRST_SLOW_MS, LONGEST_SLOW_MS, now.atMs)), speeds = known.speeds - one)
            }
        }
    }

    private fun isClearly(slow: Double, fast: Double, times: Double) = slow >= fast * times && (slow - fast) * PHOTO_MB >= NOTICED_MS

    /** Whether a file with this name got to [server] a while ago. The pieces of a large one keep their names when it is tried again. */
    fun isThere(server: String, name: String, nowMs: Long): Boolean =
        state.value.there[name]?.let { (servers, atMs) -> server in servers && nowMs - atMs in 0 until IS_THERE_MS } == true

    companion object {
        /** How many servers keep a large file, unless people need more because they have none in common. */
        const val COPIES = 1
        /** Smaller ones go to all servers of a chat, and say more about the distance than about the connection. */
        const val LEAST_BYTES = 512 * 1024
        private const val MB = 1_000_000

        /** See docs/LIMITS.md in haydn-nodes for how these were measured. */
        const val CLEARLY_SLOWER = 2.0
        private const val STILL_SLOWER = 1.5
        private const val PHOTO_MB = 1.6
        private const val NOTICED_MS = 1_000

        private const val WORTH_LOOKING_MS = 2_000
        private const val LOOK_EVERY_MS = 3_600_000L
        private const val SPEED_COUNTS_MS = 24 * 3_600_000L
        private const val FIRST_SLOW_MS = 3 * 3_600_000L
        private const val LONGEST_SLOW_MS = 6 * 3_600_000L

        const val LEAVE_WHEN_TIGHT = 0.75
        private const val STAY_AWAY_MS = 12 * 3_600_000L
        private const val FIRST_REFUSAL_MS = 10 * 60_000L
        private const val LONGEST_REFUSAL_MS = 4 * 3_600_000L

        private const val IS_THERE_MS = 3_600_000L
        /** Parts of files. The largest one has 53. */
        private const val MOST_NAMES = 256
    }
}
