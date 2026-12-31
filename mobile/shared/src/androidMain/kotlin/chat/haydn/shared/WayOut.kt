package chat.haydn.shared

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How requests leave this phone: through the SOCKS5 proxy at [proxy], and to the servers through [gateway]. Empty means without one. */
data class Way(val proxy: String = "", val gateway: String = "")

/** The network settings changed since this was begun. It says nothing about a server. */
internal class OldWayException : IOException("The network settings have changed")

/**
 * The network settings that count right now, for everything that opens a connection. Whoever still holds a client, an address
 * or a decision from before opens nothing with it: each connection says here which settings it was meant for, before it opens.
 * What is already open ends when they change.
 */
internal object WayOut {
    /** Null until the account was read. Nobody has anything to ask before. */
    @Volatile var now: Way? = null
        internal set

    /** The settings that count. Without them nothing may go out, because there could be a proxy. */
    fun current(): Way = now ?: throw IOException(HaydnErrorCopy.PROXY_UNKNOWN)

    /** Told at once when another proxy counts, for what opens its connections outside of this. */
    @Volatile var proxyChanged: () -> Unit = {}

    class Opening internal constructor(private val isAllowed: (Way) -> Boolean, internal val isOver: () -> Boolean, internal val end: () -> Unit) {
        val isOld: Boolean get() = now?.let { !isAllowed(it) } == true
    }

    private val open: MutableSet<Opening> = ConcurrentHashMap.newKeySet()
    private val closer = Executors.newSingleThreadExecutor { Thread(it, "way-out").apply { isDaemon = true } }

    /** Call this before a connection opens, and [over] when it has ended, unless [isOver] says so. Throws if it was meant for other settings. */
    fun begin(isAllowed: (Way) -> Boolean, isOver: () -> Boolean = { false }, end: () -> Unit): Opening {
        open.removeIf { it.isOver() }
        val opening = Opening(isAllowed, isOver, end)
        // In this order. [use] changes the settings first and then looks at what is open, so one of the two always notices.
        open += opening
        if (opening.isOld) {
            open -= opening
            throw OldWayException()
        }
        return opening
    }

    /**
     * The same for a [socket] that isn't connected yet. Android only sets one up while it connects, and closing it in just that
     * moment doesn't stop it: it counts as closed, connects all the same, and nobody can end it any more. So it is set up first.
     */
    fun begin(isAllowed: (Way) -> Boolean, socket: Socket): Opening {
        if (now?.let { !isAllowed(it) } == true) throw OldWayException()
        socket.soTimeout = 0
        return begin(isAllowed, socket::isClosed) { socket.close() }
    }

    fun over(opening: Opening) { open -= opening }

    fun use(way: Way) {
        val before = now
        if (way == before) return
        now = way
        if (way.proxy != before?.proxy) proxyChanged()
        // Closing may wait for the network, and this can be the main thread.
        closer.execute {
            val until = System.nanoTime() + 12 * LONGEST_MS * 1_000_000
            // More than once, because a connection that is just being made can miss it.
            while (endOld() && System.nanoTime() - until < 0) Thread.sleep(AGAIN_MS)
        }
    }

    /** Waits until nothing from before is open. False if something still is after [longestMs]. */
    suspend fun awaitOnlyNew(longestMs: Long = LONGEST_MS): Boolean = withTimeoutOrNull(longestMs) {
        while (open.any { it.isOld && !it.isOver() }) delay(AGAIN_MS / 2)
        true
    } ?: false

    /** Whether there was something left to end. */
    private fun endOld(): Boolean {
        open.removeIf { it.isOver() }
        val old = open.filter { it.isOld }
        for (opening in old) runCatching { opening.end() }
        return old.isNotEmpty()
    }

    private const val AGAIN_MS = 50L
    private const val LONGEST_MS = 5_000L

    /** One for each proxy. Android only uses a connection again for requests that have the same one. */
    private val factories = ConcurrentHashMap<String, SSLSocketFactory>()

    /** A request to [url] that hasn't been sent yet. [Request.over] has to follow. */
    fun request(url: URL, proxy: String, isAllowed: (Way) -> Boolean): Request {
        val through = proxyAt(proxy)
        val connection = NetworkWatch.watch((if (through != null) url.openConnection(through) else url.openConnection()) as HttpURLConnection)
        if (connection is HttpsURLConnection) {
            factories.keys.removeIf { it != proxy }
            connection.sslSocketFactory = factories.computeIfAbsent(proxy) { WatchedSockets(it, HttpsURLConnection.getDefaultSSLSocketFactory()) }
        }
        return Request(connection, begin({ it.proxy == proxy && isAllowed(it) }) { connection.disconnect() })
    }

    class Request internal constructor(val connection: HttpURLConnection, private val opening: Opening) {
        val isOld: Boolean get() = opening.isOld
        fun over() = WayOut.over(opening)
    }

    /**
     * Android keeps connections open for the next request, where nobody could end them. So this one knows them all. They are ended
     * below TLS, which never waits for the server.
     */
    private class WatchedSockets(private val proxy: String, private val usual: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = usual.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = usual.supportedCipherSuites
        override fun createSocket(below: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
            begin({ it.proxy == proxy }, below::isClosed) { below.close() }
            return usual.createSocket(below, host, port, autoClose)
        }

        // Nothing here asks for these. They would open a connection of their own, around the proxy.
        override fun createSocket(host: String?, port: Int): Socket = throw IOException("Not without the proxy")
        override fun createSocket(host: String?, port: Int, from: InetAddress?, fromPort: Int): Socket = throw IOException("Not without the proxy")
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw IOException("Not without the proxy")
        override fun createSocket(host: InetAddress?, port: Int, from: InetAddress?, fromPort: Int): Socket = throw IOException("Not without the proxy")
    }
}

/** Null without a proxy. It gets the names of the servers, so that no question for them leaves this phone. */
internal fun proxyAt(address: String): Proxy? {
    val clean = address.trim()
    if (clean.isEmpty()) return null
    val (host, port) = parseSocks5Address(clean) ?: throw IOException("Invalid SOCKS5 proxy address: $clean")
    return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(host, port))
}

// --- What shows this phone's address to a contact ---

/** Whether the other people in [chat] must not see this phone's IP address. */
internal fun AndroidHaydnBetaController.hidesAddressIn(chat: String): Boolean = bundle.appState.callsHideIp || bundle.isCheckOpen(chat)

internal class HidesAddressException : IOException("This phone hides its address")

/** What two phones need to connect straight away has their addresses in it. */
internal val EventKind.showsAddress: Boolean
    get() = when (this) {
        is EventKind.CallOffer -> !relayOnly
        is EventKind.CallAnswer -> !relayOnly
        is EventKind.CallIce -> " typ relay" !in candidate
        is EventKind.FileOffer, is EventKind.LargeFileOffer -> true
        // Empty means "not now".
        is EventKind.FileAnswer -> sdp.isNotEmpty()
        else -> false
    }

/** Checked again in the step that sends it, because finding the addresses takes a moment. */
internal fun AndroidHaydnBetaController.refuseToShowAddress(chat: String, kind: EventKind) {
    if (kind.showsAddress && hidesAddressIn(chat)) throw HidesAddressException()
}

/** Files that go straight from phone to phone right now. They end as soon as this phone [hides] its address from a chat. */
internal class DirectWays(private val hides: (chat: String) -> Boolean) {
    internal class Open(val chat: String, val end: () -> Unit)

    private val open: MutableSet<Open> = ConcurrentHashMap.newKeySet()

    /** Null if this phone hides its address there. */
    fun begin(chat: String, end: () -> Unit): Open? {
        val way = Open(chat, end)
        // In this order, as in [WayOut.begin].
        open += way
        return if (hides(chat)) null.also { open -= way } else way
    }

    fun over(way: Open) { open -= way }

    fun endHidden() {
        for (way in open) if (hides(way.chat) && open.remove(way)) closer.execute { runCatching(way.end) }
    }

    private companion object {
        /** Closing waits for WebRTC. */
        val closer = Executors.newSingleThreadExecutor { Thread(it, "direct-ways").apply { isDaemon = true } }
    }
}

/** After every change that was saved. What already shows this phone's address in a chat ends, if it must not any more. */
internal fun AndroidHaydnBetaController.endWhatShowsAddress() {
    directWays.endHidden()
    val call = synchronized(callSm) {
        val call = callSm.state
        when {
            !call.showsAddress || !hidesAddressIn(call.conversationId) -> null
            call.isConnecting -> call
            else -> null.also { if (call.phase == CallPhase.INCOMING_RINGING) _activeCall.value = callSm.hideAddress() }
        }
    } ?: return
    controllerScope.launch {
        // Those that still wait to be sent have addresses in them.
        if (call.isGroupCall) runCatching {
            urgentTx { commitBundle(bundle.withSecrets(call.conversationId) { group -> group.copy(posts = group.posts.filter { it.keepSeconds == 0 }) }) }
        }
        endActiveCall("hangup", call.callIdHex)
    }
}
