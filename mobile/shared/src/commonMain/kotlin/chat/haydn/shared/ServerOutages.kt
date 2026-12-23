package chat.haydn.shared

import kotlin.concurrent.Volatile

/**
 * Which servers don't answer, so that one of them can't hold up the chats on the others.
 *
 * Only while another server does answer. If none does, it is the phone that has no connection.
 */
class ServerOutages {
    private class Outage(val failures: Int, val sentAtMs: Long, val failedAtMs: Long, val retryAtMs: Long)

    // Both are replaced as a whole. If two requests end at the same moment one may be missed, and the next one counts.
    @Volatile private var outages: Map<String, Outage> = emptyMap()
    @Volatile private var answers: Map<String, Long> = emptyMap()

    /** True while [server] doesn't answer and others do. */
    fun isDown(server: String): Boolean = known(server) != null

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
    fun failed(server: String, sentAtMs: Long, nowMs: Long) {
        if (answers[server]?.let { it in sentAtMs..nowMs } == true) return
        val failures = (outages[server]?.failures ?: 0) + 1
        val pause = (FIRST_PAUSE_MS shl minOf(failures - 1, 4)).coerceAtMost(LONGEST_PAUSE_MS)
        outages = outages + (server to Outage(failures, sentAtMs, nowMs, nowMs + pause))
    }

    fun answered(server: String, nowMs: Long) {
        if (server in outages) outages = outages - server
        answers = answers + (server to nowMs)
    }

    /** The next request goes to [server] in any case, because the user asked for it. */
    fun forget(server: String) {
        outages = outages - server
    }

    private fun known(server: String): Outage? =
        outages[server]?.takeIf { outage -> answers.any { (other, atMs) -> other != server && atMs >= outage.sentAtMs } }

    companion object {
        const val RETRY_TIMEOUT_MS = 4_000
        private const val FIRST_PAUSE_MS = 10_000L
        private const val LONGEST_PAUSE_MS = 30_000L
    }
}
