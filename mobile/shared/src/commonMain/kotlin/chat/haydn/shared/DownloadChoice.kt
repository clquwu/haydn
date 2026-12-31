package chat.haydn.shared

import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/**
 * Which server a file comes from when several have it: the closer one first, and the next one as well when that takes long.
 * It learns only from files that are loaded anyway, and all of it stays in the memory of this phone.
 *
 * Most files from 512 KB on are on one server only, see [UploadChoice]. For them there is nothing to choose.
 */
class DownloadChoice(private val random: Random = Random.Default) {
    private class Known(
        /** Until when a way comes last, because another server was quicker although it was asked later. */
        val slowUntilMs: Map<String, Long> = emptyMap(),
        /** Asking a second server didn't help in this network: the phone's own connection is slow. */
        val slowNetwork: Int? = null, val slowNetworkUntilMs: Long = 0,
    )

    private val state = MutableStateFlow(Known())

    class Now(val atMs: Long, val network: Int, val way: (String) -> String, /** Null if unknown. */ val delayOf: (String) -> Int?)

    fun order(servers: List<String>, now: Now): List<String> {
        val slow = state.value.slowUntilMs
        val times = servers.associateWith(now.delayOf)
        val best = times.values.filterNotNull().minOrNull()
        fun isFar(server: String) = times[server].let { it != null && best != null && ServerDelays.isMuch(it, best) }
        return servers.sortedWith(compareBy({ now.atMs < (slow[now.way(it)] ?: 0) }, ::isFar))
    }

    /**
     * Asks [servers] one after the other until an answer [isGood], and gives each other answer to [failed]. If one that is in [have] takes longer than
     * [LONG_MS], the next one that has the file is asked at the same time, and the first good answer counts. What isn't
     * needed any more ends by itself in [scope]. Null when no answer was good.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <T : Any> load(
        servers: List<String>, have: Set<String>, now: Now, scope: CoroutineScope,
        ask: suspend (String) -> T, isGood: (T) -> Boolean, failed: (T) -> Unit,
    ): T? {
        val left = servers.toMutableList()
        val asked = LinkedHashMap<String, Deferred<T>>()
        var late: String? = null
        fun askNext() = left.removeAt(0).let { asked[it] = scope.async { ask(it) } }
        while (true) {
            if (asked.isEmpty()) {
                if (left.isEmpty()) return null
                askNext()
            }
            val mayAskAnother = late == null && asked.keys.all { it in have } && left.firstOrNull() in have && !isSlowHere(now)
            val answer = select<Pair<String, T>?> {
                for ((server, one) in asked) one.onAwait { server to it }
                if (mayAskAnother) onTimeout(LONG_MS) { null }
            }
            if (answer == null) {
                late = asked.keys.first()
                askNext()
                continue
            }
            val (server, got) = answer
            asked -= server
            if (isGood(got)) {
                late?.let { if (asked.isNotEmpty()) learned(late = it, first = server, now) }
                return got
            }
            failed(got)
        }
    }

    private fun isSlowHere(now: Now) = state.value.let { it.slowNetwork == now.network && now.atMs < it.slowNetworkUntilMs }

    /** Both were still loading when [first] was done. */
    private fun learned(late: String, first: String, now: Now) = state.update {
        if (late == first) Known(it.slowUntilMs, now.network, now.atMs + FORGET_MS / 6)
        else Known(it.slowUntilMs.filterValues { until -> now.atMs < until } + (now.way(late) to now.atMs + FORGET_MS + random.nextLong(FORGET_MS)), it.slowNetwork, it.slowNetworkUntilMs)
    }

    companion object {
        /** 512 KB take that long at 1 Mbit/s. */
        const val LONG_MS = 4_000L
        const val FORGET_MS = 3_600_000L
    }
}
