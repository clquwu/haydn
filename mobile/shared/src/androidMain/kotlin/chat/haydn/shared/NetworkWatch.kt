package chat.haydn.shared

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Ends requests when the phone loses its connection. They would wait for an answer for up to ten seconds, and
 * sending a message has to wait for them.
 */
object NetworkWatch {
    private val open: MutableSet<HttpURLConnection> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val returnsFlow = MutableStateFlow(0)
    private val closer = Executors.newSingleThreadExecutor { Thread(it, "network-watch").apply { isDaemon = true } }

    private val onlineFlow = MutableStateFlow(true)
    /** Whether the phone has any connection. True as long as Android didn't say otherwise. */
    val online: StateFlow<Boolean> = onlineFlow.asStateFlow()

    /** Goes up each time the phone is online again, which is a good moment to look for messages. */
    val returns: StateFlow<Int> = returnsFlow.asStateFlow()

    /** Mobile data, or a Wi-Fi that somebody pays for by the amount. */
    val metered: StateFlow<Boolean> get() = meteredFlow.asStateFlow()
    val isMetered: Boolean get() = meteredFlow.value
    private val meteredFlow = MutableStateFlow(false)

    /** Ends what isn't an [HttpURLConnection]. */
    @Volatile internal var endOthers: () -> Unit = {}

    internal fun <T : HttpURLConnection> watch(connection: T): T = connection.also { open += it }

    internal fun start(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        // Some phones refuse this when too many apps ask. Then everything works as before, only slower.
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onlineFlow.value = true
                    returnsFlow.update { it + 1 }
                    CrashTrail.step(CrashStep.ONLINE)
                }

                override fun onCapabilitiesChanged(network: Network, now: NetworkCapabilities) {
                    meteredFlow.value = !now.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    CrashTrail.network(
                        when {
                            now.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                            now.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                            else -> "other"
                        },
                    )
                }

                override fun onLost(network: Network) {
                    onlineFlow.value = false
                    CrashTrail.step(CrashStep.OFFLINE)
                    CrashTrail.network("none")
                    endAll(closer)
                }
            })
        }
    }

    /** Only those open right now. By the time [closer] gets to them, new ones may use another network. */
    internal fun endAll(closer: Executor) {
        // Not with toList(), which asks for the size first. Android can drop a connection right after, and then it throws.
        val waiting = synchronized(open) { buildList { for (connection in open) add(connection) }.also { open.clear() } }
        val others = endOthers
        closer.execute {
            waiting.forEach { runCatching { it.disconnect() } }
            runCatching { others() }
        }
    }
}
