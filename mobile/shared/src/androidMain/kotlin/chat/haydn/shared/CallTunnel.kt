package chat.haydn.shared

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/*
 * With a proxy set, everything goes through it. WebRTC can't use a SOCKS5 proxy itself, and most of them, Tor too, carry
 * no UDP. So a call then only goes over servers for calls, over TCP, to a port on this phone. From there it goes on
 * through the proxy. Without an answer from the proxy there is no call: nothing goes around it.
 */

/** One port on this phone that leads to one server through one proxy. */
private class CallTunnel(val proxy: Pair<String, Int>, val server: Pair<String, Int>) {
    private val door = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val free = Semaphore(MOST_LINKS)
    val url = "turn:127.0.0.1:${door.localPort}?transport=tcp"
    val isOpen get() = !door.isClosed

    init {
        thread(isDaemon = true, name = "call-tunnel") {
            while (true) {
                val inside = try { door.accept() } catch (_: IOException) { break }
                if (free.tryAcquire()) thread(isDaemon = true, name = "call-tunnel-link") { try { link(inside) } finally { free.release() } }
                else runCatching { inside.close() }
            }
            close()
        }
    }

    private fun link(inside: Socket) = inside.use {
        runCatching {
            Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxy.first, proxy.second))).use { outside ->
                // The proxy looks the name up, so that no question for it leaves this phone.
                outside.connect(InetSocketAddress.createUnresolved(server.first, server.second), CONNECT_MS)
                for (socket in listOf(inside, outside)) socket.tcpNoDelay = true
                val back = thread(isDaemon = true, name = "call-tunnel-back") { pass(outside, inside) }
                pass(inside, outside)
                back.join()
            }
        }
    }

    /** One end that stops ends both, or the other one would wait for ever. */
    private fun pass(from: Socket, to: Socket) {
        runCatching {
            val bytes = ByteArray(16 * 1024)
            val out = to.getOutputStream()
            while (true) {
                val read = from.getInputStream().read(bytes)
                if (read < 0) break
                out.write(bytes, 0, read)
            }
        }
        for (socket in listOf(from, to)) runCatching { socket.close() }
    }

    fun close() = runCatching { door.close() }.let { }

    private companion object {
        /** Each person in a group call takes one for every server. */
        const val MOST_LINKS = 32
        const val CONNECT_MS = 20_000
    }
}

internal object CallTunnels {
    private const val MOST = 8
    private val open = ArrayDeque<CallTunnel>()

    /** [servers] with addresses on this phone only. One that can't be reached over TCP is left out. */
    @Synchronized
    fun through(socks5: String, servers: List<TurnCredentials>): List<TurnCredentials> {
        val proxy = RelayAttestationVerifier.parseSocks5Address(socks5.trim()) ?: throw IOException("Invalid SOCKS5 proxy address: $socks5")
        open.removeAll { tunnel -> (tunnel.proxy != proxy || !tunnel.isOpen).also { if (it) tunnel.close() } }
        return servers.mapNotNull { server ->
            val place = server.urls.firstNotNullOfOrNull(::turnTcpAddress) ?: return@mapNotNull null
            val tunnel = open.firstOrNull { it.server == place } ?: CallTunnel(proxy, place).also {
                open.addLast(it)
                if (open.size > MOST) open.removeFirst().close()
            }
            server.copy(urls = listOf(tunnel.url))
        }
    }

    @Synchronized
    fun close() {
        open.forEach { it.close() }
        open.clear()
    }
}
