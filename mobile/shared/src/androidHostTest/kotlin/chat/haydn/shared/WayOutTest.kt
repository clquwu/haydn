package chat.haydn.shared

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketImpl
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Clients that somebody holds from before the network settings changed. */
class WayOutTest {
    /** Takes connections and says nothing. */
    private class Silent : AutoCloseable {
        val door = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val links = CopyOnWriteArrayList<Socket>()
        val came get() = links.size
        val address = "127.0.0.1:${door.localPort}"
        init {
            thread(isDaemon = true) {
                while (true) {
                    links += runCatching { door.accept() }.getOrNull() ?: break
                }
            }
        }
        /** Whether the phone has ended the connection. */
        fun hasEnded(link: Socket) = runCatching { link.soTimeout = 5_000; while (link.getInputStream().read() >= 0) Unit }.exceptionOrNull() !is java.net.SocketTimeoutException
        /** Everybody who connected before this. On a busy computer, the thread above can be late. */
        suspend fun allWhoCame(): List<Socket> = Socket().use { last ->
            last.connect(door.localSocketAddress, 5_000)
            val port = last.localPort
            withTimeout(10_000) { while (links.none { it.port == port }) delay(5) }
            links.takeWhile { it.port != port }
        }
        override fun close() { door.close(); links.forEach { it.close() } }
    }

    private val server = Silent()
    private val proxy = Silent()

    @BeforeTest fun start() { WayOut.now = Way() }
    @AfterTest fun stop() { WayOut.now = null; server.close(); proxy.close() }

    private fun noneAtTheServer(what: suspend () -> Any?) = runBlocking {
        val before = server.came
        val result = withTimeout(20_000) { runCatching { what() } }
        assertTrue(result.isFailure, "$result")
        delay(100)
        assertEquals(before, server.came, "Something went around the proxy")
    }

    private suspend fun until(what: () -> Boolean) = withTimeout(10_000) { while (!what()) delay(10) }

    private fun relay(live: Boolean) = HttpRelayClient(listOf("http://${server.address}"), liveWay = if (live) ({ WayOut.current() }) else null, longestMs = 1_500)

    @Test fun aClientOfTheServersFollowsTheNewProxyOrOpensNothing() {
        val old = relay(live = false)
        val live = relay(live = true)
        val name = "ab".repeat(32)
        val requests: List<suspend (HttpRelayClient) -> Any?> = listOf(
            { it.health("http://${server.address}") },
            { it.postWake(name, WakeKind.MESSAGE, "http://${server.address}") },
            { check(it.fetchReleasePiece("http://${server.address}", "app", 0) == null) },
        )
        WayOut.use(Way(proxy.address))
        for (request in requests) {
            noneAtTheServer { request(old) }
            val before = proxy.came
            // The proxy never answers, and closing its end is quicker than waiting.
            val closer = thread(isDaemon = true) { while (proxy.came == before) Thread.sleep(5); proxy.links.forEach { it.close() } }
            noneAtTheServer { request(live) }
            closer.join(5_000)
            assertTrue(proxy.came > before, "It should have gone through the proxy")
        }
    }

    @Test fun aRequestThatWaitsEndsAndCountsAgainstNobody() = runBlocking {
        val outages = ServerOutages()
        val relay = HttpRelayClient(listOf("http://${server.address}"), liveWay = { WayOut.current() }, outages = outages)
        val asked = async(Dispatchers.IO) { runCatching { relay.health("http://${server.address}") } }
        until { server.links.size == 1 }
        WayOut.use(Way(proxy.address))
        assertTrue(WayOut.awaitOnlyNew())
        assertTrue(asked.await().exceptionOrNull() is OldWayException)
        assertTrue(server.hasEnded(server.links[0]))
        assertFalse(outages.isDown("http://${server.address}"))
        assertEquals(1, server.came)
    }

    @Test fun anotherGatewayEndsRequestsToTheServersButNotToSpaces() = runBlocking {
        val relay = relay(live = true)
        val space = HttpSpaceClient("me", proxy = { WayOut.current().proxy }, tokensByHub = java.util.concurrent.ConcurrentHashMap(mapOf("http://${server.address}|me" to ("token" to Long.MAX_VALUE))))
        val one = async(Dispatchers.IO) { runCatching { relay.health("http://${server.address}") } }
        until { server.links.size == 1 }
        val two = async(Dispatchers.IO) { runCatching { space.manifest("http://${server.address}", "s") } }
        until { server.links.size == 2 }
        WayOut.use(Way(gateway = "https://gateway.example"))
        assertTrue(one.await().exceptionOrNull() is OldWayException)
        assertTrue(WayOut.awaitOnlyNew())
        assertFalse(two.isCompleted)
        server.links[1].close()
        assertFalse(two.await().exceptionOrNull() is OldWayException)
    }

    @Test fun nothingOpensWhileTheProxyIsUnknown() {
        WayOut.now = null
        val relay = relay(live = true)
        val space = HttpSpaceClient("me", proxy = { WayOut.current().proxy }, tokensByHub = java.util.concurrent.ConcurrentHashMap(mapOf("http://${server.address}|me" to ("token" to Long.MAX_VALUE))))
        noneAtTheServer { relay.health("http://${server.address}") }
        noneAtTheServer { space.manifest("http://${server.address}", "s") }
        assertEquals(HaydnErrorCopy.PROXY_UNKNOWN, assertFailsWith<java.io.IOException> { WayOut.current() }.message)
    }

    @Test fun aClientOfASpaceAndItsFilesNeverGoAroundTheProxy() {
        val address = "http://${server.address}"
        val tokens = java.util.concurrent.ConcurrentHashMap(mapOf("$address|me" to ("token" to Long.MAX_VALUE)))
        val old = HttpSpaceClient("me", tokensByHub = tokens)
        WayOut.use(Way(proxy.address))
        noneAtTheServer { old.manifest(address, "s") }
    }

    @Test fun aWebSocketFromBeforeNeverOpensAndAnOpenOneEnds() = runBlocking {
        val early = WebSocketConnection()
        val open = WebSocketConnection()
        val opening = async(Dispatchers.IO) { runCatching { open.connect("http://${server.address}", "/v1/streams", 60_000) } }
        until { server.links.size == 1 }
        WayOut.use(Way(proxy.address))
        assertTrue(opening.await().isFailure)
        assertTrue(server.hasEnded(server.links[0]))
        noneAtTheServer { early.connect("http://${server.address}", "/v1/streams", 1_000) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            noneAtTheServer { QuestionLine("http://${server.address}", scope, HoldTimes()).ask("https://a.example", ByteArray(3)) }
        } finally {
            scope.cancel()
        }
    }

    /** An open connection to a server in between isn't used for a question that was meant for another one. */
    @Test fun aSharedConnectionEndsWithTheGatewayItWasFor() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val line = QuestionLine("http://${server.address}", scope, HoldTimes())
        val asked = async(Dispatchers.IO) { runCatching { line.ask("https://a.example", ByteArray(3), isAllowed = { it.gateway.isEmpty() }) } }
        until { server.links.size == 1 }
        WayOut.use(Way(gateway = "https://gateway.example"))
        assertTrue(asked.await().isFailure)
        noneAtTheServer { line.ask("https://a.example", ByteArray(3), isAllowed = { it.gateway.isEmpty() }) }
        scope.cancel()
    }

    @Test fun aCallThroughTheOldProxyGetsNoNewConnection() {
        val inside = CallTunnels.through(proxy.address, listOf(TurnCredentials(username = "one", credential = "c", urls = listOf("turn:calls.example:3478?transport=tcp"), ttlSeconds = 60))).single()
        val port = Regex(":(\\d+)\\?").find(inside.urls.single())!!.groupValues[1].toInt()
        WayOut.use(Way("127.0.0.1:1"))
        Socket("127.0.0.1", port).use {
            it.soTimeout = 5_000
            assertEquals(-1, runCatching { it.getInputStream().read() }.getOrDefault(-1))
        }
        assertEquals(0, proxy.came)
        CallTunnels.close()
    }

    @Test fun nothingAsksOverUdpWithAProxy() {
        java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { place ->
            place.soTimeout = 500
            WayOut.use(Way(proxy.address))
            assertFalse(tellsAddress("127.0.0.1" to place.localPort))
            assertFailsWith<java.net.SocketTimeoutException> { place.receive(java.net.DatagramPacket(ByteArray(100), 100)) }
        }
    }

    /** Below TLS, where Android keeps connections for later. */
    @Test fun aKeptConnectionEndsAndNoneIsMadeWithTheOldProxy() = runBlocking {
        val early = WayOut.request(URL("https://${server.address}/"), "") { true }
        val asked = async(Dispatchers.IO) { runCatching { early.connection.responseCode } }
        until { server.links.size == 1 }
        WayOut.use(Way(proxy.address))
        assertTrue(asked.await().isFailure)
        early.over()
        assertTrue(server.hasEnded(server.links[0]))
        assertFailsWith<OldWayException> { WayOut.request(URL("https://${server.address}/"), "") { true } }
        Unit
    }

    /** Many at the same moment as the change. After it, none is open and none opens. */
    @Test fun nothingSlipsThroughBetweenSavingAndEnding() = runBlocking {
        repeat(20) {
            WayOut.now = Way()
            server.links.clear()
            val isOver = AtomicBoolean()
            val asking = List(8) {
                async(Dispatchers.IO) {
                    while (!isOver.get()) {
                        runCatching { Socket().use { socket ->
                            WayOut.begin({ it.proxy.isEmpty() }, socket)
                            socket.connect(server.door.localSocketAddress, 1_000)
                            while (socket.getInputStream().read() >= 0) Unit
                        } }
                        Thread.sleep(1)
                    }
                }
            }
            try {
                delay(5)
                WayOut.use(Way(proxy.address))
                assertTrue(WayOut.awaitOnlyNew())
                delay(50)
                // How many came says nothing: some from before are only counted now. But whoever slipped through is still connected.
                assertEquals(0, server.allWhoCame().count { !server.hasEnded(it) }, "Still connected without the proxy")
            } finally {
                // Otherwise they would go on for ever.
                isOver.set(true)
                server.links.forEach { it.close() }
            }
            asking.forEach { it.await() }
        }
    }

    /** Android sets a socket up while it connects. Whoever closes it just before that closes nothing. */
    @Test fun aSocketThatIsJustConnectingIsReallyClosed() = runBlocking {
        val inside = object : SocketImpl() {
            @Volatile var isClosed = false
            override fun create(stream: Boolean) {}
            override fun connect(host: String?, port: Int) {}
            override fun connect(address: InetAddress?, port: Int) {}
            override fun connect(address: SocketAddress?, timeout: Int) {}
            override fun bind(host: InetAddress?, port: Int) {}
            override fun listen(backlog: Int) {}
            override fun accept(s: SocketImpl?) {}
            override fun getInputStream(): InputStream = InputStream.nullInputStream()
            override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
            override fun available() = 0
            override fun close() { isClosed = true }
            override fun sendUrgentData(data: Int) {}
            override fun setOption(optID: Int, value: Any?) {}
            override fun getOption(optID: Int): Any = 0
        }
        WayOut.begin({ it.proxy.isEmpty() }, object : Socket(inside) {})
        WayOut.use(Way(proxy.address))
        until { inside.isClosed }
    }

    @Test fun whatOpensItsOwnConnectionsHearsOfAnotherProxyAtOnce() {
        val before = WayOut.proxyChanged
        var heard = emptyList<String>()
        try {
            WayOut.proxyChanged = { heard += WayOut.now!!.proxy }
            WayOut.use(Way(gateway = "https://gateway.example"))
            WayOut.use(Way(proxy.address))
            WayOut.use(Way(proxy.address))
        } finally {
            WayOut.proxyChanged = before
        }
        assertEquals(listOf(proxy.address), heard)
    }

    @Test fun webSocketRefusesPlainHttpWhenDisallowed() {
        val before = WebSocketConnection.allowsPlain
        try {
            WebSocketConnection.allowsPlain = false
            val ws = WebSocketConnection()
            noneAtTheServer { ws.connect("http://${server.address}", "/", 1_000) }
        } finally {
            WebSocketConnection.allowsPlain = before
        }
    }
}
