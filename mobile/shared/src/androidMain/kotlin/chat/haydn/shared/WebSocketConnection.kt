package chat.haydn.shared

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.delay

/** A write waits for as long as the other side takes nothing, and only closing the connection ends it. This says when that is due. */
internal class WatchedWrites(private val stuckAfterMs: Long = 30_000L) {
    /** When the write that is going on began, or 0. */
    private val since = AtomicLong()

    fun to(output: OutputStream): OutputStream = object : FilterOutputStream(output) {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            since.set(System.nanoTime())
            try { out.write(bytes, offset, length) } finally { since.set(0) }
        }
    }

    suspend fun awaitStuck() {
        do {
            delay(stuckAfterMs / 4)
            val began = since.get()
        } while (began == 0L || System.nanoTime() - began < stuckAfterMs * 1_000_000)
    }
}

/**
 * One WebSocket (RFC 6455) of a phone, over TLS with the usual checks for `https://`. With a proxy nothing goes around it.
 * One thread reads, any may send, and [cut] ends it from everywhere.
 */
internal class WebSocketConnection(
    private val socks5ProxyAddress: String = "",
    /** It ends once these settings no longer count. */
    private val isAllowed: (Way) -> Boolean = { it.proxy == socks5ProxyAddress.trim() },
) {
    /** Nothing came for as long as [readTimeoutMs]. The connection is still good. */
    class IdleReadTimeout : IOException("Idle read timeout before frame start")

    /** The server answered with this [status] instead. */
    class Refused(val status: Int) : IOException("WebSocket upgrade failed: $status")

    class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    companion object {
        /** Only test builds and host tests have servers without TLS. The controller turns this off in all others. */
        @Volatile internal var allowsPlain = true
    }

    private val rng = SecureRandom()
    private val writes = WatchedWrites()
    private val writeLock = Any()
    private val rawSocket = newSocket()
    @Volatile private var socket = rawSocket
    private lateinit var input: InputStream
    private lateinit var output: OutputStream

    fun connect(url: String, path: String, readTimeoutMs: Int) {
        val parsed = URL(url.trim().trimEnd('/'))
        val isTls = parsed.protocol.equals("https", ignoreCase = true)
        if (!isTls && !allowsPlain) throw IOException("Only over TLS")
        val host = parsed.host
        val port = if (parsed.port > 0) parsed.port else if (isTls) 443 else 80
        val hostHeader = if ((isTls && port == 443) || (!isTls && port == 80)) host else "$host:$port"
        socket = connectTo(rawSocket, host, port, isTls)
        socket.soTimeout = readTimeoutMs
        input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
        output = writes.to(socket.getOutputStream())
        performHandshake(hostHeader, path)
    }

    fun setReadTimeout(ms: Int) {
        socket.soTimeout = ms
    }

    suspend fun awaitStuck() = writes.awaitStuck()

    /** Connecting and reading don't notice that they were cancelled. Closing what is below TLS never waits for the server. */
    fun cut() {
        runCatching { rawSocket.close() }
    }

    fun close() {
        runCatching { send(SpaceWsFrameCodec.OPCODE_CLOSE, ByteArray(0)) }
        runCatching { socket.close() }
    }

    fun send(opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4).also { rng.nextBytes(it) }
        val encoded = SpaceWsFrameCodec.encodeMaskedClientFrame(opcode, payload, mask)
        synchronized(writeLock) {
            output.write(encoded)
            output.flush()
        }
    }

    private fun newSocket(): Socket = proxyAt(socks5ProxyAddress)?.let(::Socket) ?: Socket()

    private fun connectTo(rawSocket: Socket, host: String, port: Int, isTls: Boolean): Socket {
        WayOut.begin(isAllowed, rawSocket)
        // Through the proxy, the name must not be looked up here.
        val address = if (socks5ProxyAddress.isBlank()) InetSocketAddress(host, port) else InetSocketAddress.createUnresolved(host, port)
        rawSocket.connect(address, 5_000)
        if (!isTls) return rawSocket
        return try {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val sslSocket = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            val params = sslSocket.sslParameters
            // Audit H-11: RFC 6066 SNI only accepts DNS hostnames (passing an IPv4/IPv6 literal throws IllegalArgumentException).
            if (isDnsHostName(host)) {
                params.serverNames = listOf(SNIHostName(host))
            }
            sslSocket.sslParameters = params
            sslSocket.soTimeout = 5_000
            sslSocket.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sslSocket.session)) {
                throw IOException("TLS hostname verification failed for $host")
            }
            sslSocket
        } catch (t: Throwable) {
            runCatching { rawSocket.close() }
            throw t
        }
    }

    private fun performHandshake(
        hostHeader: String,
        path: String,
    ) {
        val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
        val wsKey = Base64.getEncoder().encodeToString(keyBytes)
        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n\r\n")
        }
        output.write(req.toByteArray(Charsets.US_ASCII))
        output.flush()

        val statusLine = readHeaderLine() ?: throw IOException("Empty WebSocket handshake response")
        if (!statusLine.startsWith("HTTP/1.1 101")) {
            throw Refused(statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0)
        }
        var acceptHeader: String? = null
        var lineCount = 0
        while (true) {
            val line = readHeaderLine() ?: throw IOException("Truncated WebSocket headers")
            if (line.isEmpty()) break
            lineCount++
            if (lineCount > 64) throw IOException("Too many WebSocket response headers")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim()
                if (name.equals("Sec-WebSocket-Accept", ignoreCase = true)) {
                    acceptHeader = line.substring(colon + 1).trim()
                }
            }
        }
        val expectedAccept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((wsKey + WS_GUID).toByteArray(Charsets.US_ASCII)),
        )
        if (acceptHeader != expectedAccept) {
            throw IOException("Invalid Sec-WebSocket-Accept header")
        }
    }

    private fun readHeaderLine(): String? {
        val out = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("US-ASCII")
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.US_ASCII)
            }
            if (out.size() >= 4096) throw IOException("WebSocket header line too long")
            out.write(b)
            prev = b
        }
    }

    private fun isDnsHostName(host: String): Boolean {
        val clean = host.trim().trimStart('[').trimEnd(']')
        if (clean.isEmpty() || clean.contains(':')) return false
        val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        return !ipv4.matches(clean)
    }

    /** Blocks until the next frame. Null at the end. */
    fun read(): WsFrame? {
        // Audit H-11: timeout BEFORE first byte is a harmless idle tick; timeout AFTER b0 is a fatal
        // mid-frame desync and MUST fail the socket cleanly so we reconnect instead of corrupting framing!
        val b0 = try {
            input.read()
        } catch (_: SocketTimeoutException) {
            throw IdleReadTimeout()
        }
        if (b0 < 0) return null
        val b1 = try {
            input.read()
        } catch (e: SocketTimeoutException) {
            throw IOException("WebSocket mid-frame read timeout", e)
        }
        if (b1 < 0) throw EOFException("Truncated WebSocket frame header")
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val ext = readExact(2)
            len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            val ext = readExact(8)
            len = 0L
            for (i in 0 until 8) {
                len = (len shl 8) or (ext[i].toLong() and 0xFFL)
            }
        }
        // Larger ones aren't allowed (RFC 6455), and the answer to one couldn't be sent.
        if (opcode >= 8 && (len > 125 || !fin)) throw IOException("A control frame can’t be this large")
        if (len < 0L || len > SpaceWsFrameCodec.MAX_RECEIVED_BYTES.toLong()) {
            throw IOException("WebSocket frame exceeds bounded limit")
        }
        val maskKey = if (masked) readExact(4) else null
        val payload = readExact(len.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
            }
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun readExact(count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = try {
                input.read(buf, off, count - off)
            } catch (e: SocketTimeoutException) {
                throw IOException("WebSocket mid-frame read timeout", e)
            }
            if (n < 0) throw EOFException("Unexpected EOF in WebSocket frame")
            off += n
        }
        return buf
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
