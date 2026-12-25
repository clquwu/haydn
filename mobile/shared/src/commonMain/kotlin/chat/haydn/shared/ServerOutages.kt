package chat.haydn.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Which servers don't answer, so that one of them can't hold up the chats on the others.
 *
 * Only while another server does answer. If none does, it is the phone that has no connection.
 */
class ServerOutages {
    private class Outage(val failures: Int, val sentAtMs: Long, val failedAtMs: Long, val retryAtMs: Long)

    private class Known(val outages: Map<String, Outage> = emptyMap(), val answers: Map<String, Long> = emptyMap())

    // Many requests end at the same moment, and none of them may undo what another found out.
    private val state = MutableStateFlow(Known())

    /** True while [server] doesn't answer and others do. */
    fun isDown(server: String): Boolean = known(server) != null

    /** True since the last request to [server] failed. Perhaps no other answers either, or the phone has no connection. */
    fun isSilent(server: String): Boolean = state.value.outages[server] != null

    /** The same, and it isn't time yet for the next try. */
    fun isSilentNow(server: String, nowMs: Long): Boolean = state.value.outages[server]?.let { nowMs in it.failedAtMs..<it.retryAtMs } == true

    /** True when a request to [server] would only wait in vain. */
    fun skip(server: String, nowMs: Long): Boolean {
        val outage = known(server) ?: return false
        return nowMs in outage.failedAtMs..<outage.retryAtMs
    }

    /** The next try after a failure gets less time than usual. */
    fun timeoutMs(server: String, usual: Int): Int = if (known(server) == null) usual else minOf(usual, RETRY_TIMEOUT_MS)

    /**
     * A request from [sentAtMs]. Another server that answered since shows that the phone has a connection, and an answer
     * from this one that it isn't down.
     */
    fun failed(server: String, sentAtMs: Long, nowMs: Long) = state.update { known ->
        if (known.answers[server]?.let { it in sentAtMs..nowMs } == true) return@update known
        val failures = (known.outages[server]?.failures ?: 0) + 1
        val pause = (FIRST_PAUSE_MS shl minOf(failures - 1, 4)).coerceAtMost(LONGEST_PAUSE_MS)
        Known(known.outages + (server to Outage(failures, sentAtMs, nowMs, nowMs + pause)), known.answers)
    }

    fun answered(server: String, nowMs: Long) = state.update { Known(it.outages - server, it.answers + (server to nowMs)) }

    /** The next request goes to [server] in any case, because the user asked for it. */
    fun forget(server: String) = state.update { Known(it.outages - server, it.answers) }

    private fun known(server: String): Outage? {
        val known = state.value
        return known.outages[server]?.takeIf { outage -> known.answers.any { (other, atMs) -> other != server && atMs >= outage.sentAtMs } }
    }

    companion object {
        const val RETRY_TIMEOUT_MS = 4_000
        private const val FIRST_PAUSE_MS = 10_000L
        private const val LONGEST_PAUSE_MS = 30_000L
    }
}
