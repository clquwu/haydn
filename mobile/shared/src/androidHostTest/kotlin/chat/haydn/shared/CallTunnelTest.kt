package chat.haydn.shared

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CallTunnelTest {
    private val asked = LinkedBlockingQueue<String>()
    private val sockets = mutableListOf<ServerSocket>()

    /** Speaks just enough SOCKS5, notes the name it was asked for, and then sends everything back. */
    private fun proxy(answer: Int = 0): ServerSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { door ->
        sockets += door
        thread(isDaemon = true) {
            while (true) {
                val link = runCatching { door.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    link.use {
                        runCatching {
                            val input = DataInputStream(it.getInputStream())
                            val out = it.getOutputStream()
                            input.readByte(); input.readFully(ByteArray(input.readUnsignedByte()))
                            out.write(byteArrayOf(5, 0))
                            input.readFully(ByteArray(3))
                            val name = if (input.readUnsignedByte() == 3) ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString() else "an address"
                            asked += "$name:${input.readUnsignedShort()}"
                            out.write(byteArrayOf(5, answer.toByte(), 0, 1, 127, 0, 0, 1, 0, 0))
                            if (answer != 0) return@use
                            val bytes = ByteArray(1024)
                            while (true) { val read = input.read(bytes); if (read < 0) break; out.write(bytes, 0, read) }
                        }
                    }
                }
            }
        }
    }

    private fun server(name: String, vararg urls: String) = TurnCredentials(username = name, credential = "c", urls = urls.toList(), ttlSeconds = 60)
    private fun through(proxy: ServerSocket, vararg servers: TurnCredentials) = CallTunnels.through("127.0.0.1:${proxy.localPort}", servers.toList())
    private fun portOf(server: TurnCredentials) = Regex("turn:127\\.0\\.0\\.1:(\\d+)\\?transport=tcp").matchEntire(server.urls.single())!!.groupValues[1].toInt()

    @AfterTest fun close() { CallTunnels.close(); sockets.forEach { it.close() } }

    @Test fun aCallGoesThroughTheProxyAndTheProxyLooksTheNameUp() {
        val both = server("one", "turn:calls.example:3478?transport=udp", "turn:calls.example:3478?transport=tcp")
        val inside = through(proxy(), both).single()
        assertEquals("one" to "c", inside.username to inside.credential)
        Socket("127.0.0.1", portOf(inside)).use {
            it.soTimeout = 5_000
            val sent = PlatformCrypto.randomBytes(100_000)
            thread(isDaemon = true) { it.getOutputStream().write(sent) }
            assertContentEquals(sent, ByteArray(sent.size).also(DataInputStream(it.getInputStream())::readFully))
        }
        assertEquals("calls.example:3478", asked.poll(5, TimeUnit.SECONDS))
    }

    @Test fun aServerThatOnlyTakesUdpIsLeftOut() {
        val proxy = proxy()
        assertTrue(through(proxy, server("udp", "turn:calls.example:3478", "turns:calls.example:5349?transport=tcp")).isEmpty())
        assertEquals(1, through(proxy, server("udp", "turn:a.example"), server("tcp", "turn:b.example?transport=tcp")).size)
    }

    @Test fun nothingGoesAroundAProxyThatRefuses() {
        val inside = through(proxy(answer = 5), server("one", "turn:127.0.0.1:9?transport=tcp")).single()
        Socket("127.0.0.1", portOf(inside)).use {
            it.soTimeout = 5_000
            assertEquals(-1, runCatching { it.getInputStream().read() }.getOrDefault(-1))
        }
        assertFailsWith<java.io.IOException> { CallTunnels.through("not a proxy", emptyList()) }
    }

    @Test fun theSameServerKeepsItsPortUntilTheProxyChanges() {
        val first = proxy()
        val one = server("one", "turn:calls.example:3478?transport=tcp")
        val port = portOf(through(first, one).single())
        assertEquals(port, portOf(through(first, one).single()))
        val next = portOf(through(proxy(), one).single())
        assertTrue(next != port)
        assertFailsWith<java.io.IOException> { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 2_000) } }
    }

    @Test fun aProxyHidesTheAddressInCallsWhateverTheSwitchSays() {
        assertTrue(HaydnAppState(socks5ProxyAddress = "127.0.0.1:9050", hideIpFromContacts = false).callsHideIp)
        assertEquals(false, HaydnAppState(hideIpFromContacts = false).callsHideIp)
    }
}
