package chat.haydn.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Whether the servers that should pass requests on really do. If not, one of ours does it for a while, see [ServerChoice].
 * It stays in the memory of this phone.
 */
class PassingOn(private val nowMs: () -> Long = { PlatformCrypto.nowEpochMillis() }) {
    private class Refusals(val inARow: Int, val lastMs: Long)
    private class Looked(val oursHaveTo: Boolean, val atMs: Long)

    private val refusals = MutableStateFlow(emptyMap<String, Refusals>())
    private val looked = MutableStateFlow(emptyMap<String, Looked>())

    fun worked(server: String) = refusals.update { if (server in it) it - server else it }

    /**
     * It answered, but didn't pass the request on, although one of ours just reached the other server. Many requests at the same
     * moment count once: the other server may only just have come back.
     */
    fun refused(server: String) = refusals.update { all ->
        val before = all[server]
        if (before != null && nowMs() - before.lastMs in 0 until NO_COUNTS_MS) all else all + (server to Refusals((before?.inARow ?: 0) + 1, nowMs()))
    }

    /** False after it did nothing useful several times in a row. It gets another chance later. */
    fun isFit(server: String): Boolean = refusals.value[server].let { it == null || it.inARow < MOST_REFUSALS || nowMs() - it.lastMs !in 0 until REST_MS }

    /** What [look] found out about [target], or what it found a moment ago. The others are asked first in any case. */
    fun haveTo(target: String, look: () -> Boolean): Boolean {
        looked.value[target]?.let { if (nowMs() - it.atMs in 0 until if (it.oursHaveTo) YES_COUNTS_MS else NO_COUNTS_MS) return it.oursHaveTo }
        return look().also { found -> looked.update { it + (target to Looked(found, nowMs())) } }
    }

    private companion object {
        const val MOST_REFUSALS = 3
        const val REST_MS = 10 * 60_000L
        const val YES_COUNTS_MS = 2 * 60_000L
        const val NO_COUNTS_MS = 20_000L
    }
}
