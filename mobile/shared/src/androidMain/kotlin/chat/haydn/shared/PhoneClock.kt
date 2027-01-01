package chat.haydn.shared

import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Servers refuse what is signed more than 5 minutes off, and nothing else tells the user why. */
object PhoneClock {
    private val check = ClockCheck()
    private val flow = MutableStateFlow(false)
    val isWrong: StateFlow<Boolean> = flow.asStateFlow()

    internal fun heard(server: String, saysMs: Long, sentAtMs: Long) {
        flow.value = check.heard(server, saysMs, sentAtMs, System.currentTimeMillis(), steadyMs())
    }

    internal fun failed(server: String, error: Throwable) {
        flow.value = check.failed(server, error, steadyMs())
    }

    // Not SystemClock, which doesn't work in host tests.
    private fun steadyMs() = System.nanoTime() / 1_000_000
}

internal class ClockCheck {
    private class Said(val atMs: Long, val isOff: Boolean, val isExpired: Boolean = false)
    private val said = HashMap<String, Said>()

    @Synchronized
    fun heard(server: String, saysMs: Long, sentAtMs: Long, arrivedAtMs: Long, steadyMs: Long): Boolean {
        // 0: no Date header. Arrived before it was sent: somebody set the clock meanwhile.
        if (saysMs > 0 && arrivedAtMs >= sentAtMs) {
            // The header only has whole seconds.
            val off = maxOf(sentAtMs - (saysMs + 1_000), saysMs - arrivedAtMs, 0L)
            said[server] = Said(steadyMs, off > MOST_OFF_MS)
        }
        return isWrong(steadyMs)
    }

    @Synchronized
    fun failed(server: String, error: Throwable, steadyMs: Long): Boolean {
        if (error.causes().any { it is CertificateNotYetValidException }) said[server] = Said(steadyMs, true)
        else if (error.causes().any { it is CertificateExpiredException }) said[server] = Said(steadyMs, true, isExpired = true)
        return isWrong(steadyMs)
    }

    /** All have to agree, so that one server alone can't claim it. A single expired certificate may really be expired. */
    private fun isWrong(steadyMs: Long): Boolean {
        said.values.removeAll { steadyMs - it.atMs > KNOWN_MS }
        return said.isNotEmpty() && said.values.all { it.isOff } && (said.size > 1 || said.values.none { it.isExpired })
    }

    private companion object {
        const val MOST_OFF_MS = 4 * 60_000L
        const val KNOWN_MS = 10 * 60_000L
    }
}

/** Why nothing gets through, if Haydn knows. */
fun whyUnreachable(
    state: HaydnAppState,
    error: Throwable? = null,
    clockWrong: Boolean = PhoneClock.isWrong.value,
    online: Boolean = NetworkWatch.online.value,
): String? = when {
    clockWrong -> HaydnErrorCopy.CLOCK_WRONG
    state.socks5ProxyAddress.isBlank() || !online -> null
    error == null || state.isOnboarded -> HaydnErrorCopy.PROXY_SILENT.takeIf { !state.relayConnected }
    // During the setup nothing else says whether there is a connection. An answer with an error is an IOException too.
    error.causes().any { it is SocketException || it is SocketTimeoutException } -> HaydnErrorCopy.PROXY_SILENT
    else -> null
}
