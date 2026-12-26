package chat.haydn.shared

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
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

internal data class SpaceVoiceSignalFrame(
    val spaceId: String,
    val channelId: String,
    val fromAccount: String,
    val kind: String,
    val payload: String,
)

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
 * Zero-dependency, fail-closed RFC 6455 foreground WebSocket client for `haydn-space-node` (`/v1/streams`).
 * - Supports `http://` -> `ws://` and `https://` -> `wss://` (with TLS SNI + strict hostname verification).
 * - Honors fail-closed SOCKS5 proxy settings when configured.
 * - Multiplexes live channel chat events, Space-wide Audio VC presence (`voice_state`), and
 *   audio-only WebRTC signaling (`voice_signal`) over a single foreground connection.
 * - Sends `{"op":"park"}` + Close frame cleanly when it ends by itself. Cancelling closes the socket at once, which
 *   tells the hub the same.
 */
internal class SpaceWebSocketClient(
    private val socks5ProxyAddress: String = "",
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val rng = SecureRandom()

    suspend fun streamSession(
        hubUrl: String,
        sessionToken: String,
        spaceId: String,
        channelId: String?,
        outgoingCommands: Channel<String>? = null,
        onConnected: suspend () -> Unit = {},
        onAuthRejected: suspend () -> Unit = {},
        onResyncRequired: suspend () -> Unit = {},
        onEvent: suspend (SpaceMessageInfo) -> Unit = {},
        onVoiceState: suspend (SpaceVoiceSnapshot) -> Unit = {},
        onVoiceSignal: suspend (SpaceVoiceSignalFrame) -> Unit = {},
        onRefused: suspend (error: String) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val parsed = URL(hubUrl.trim().trimEnd('/'))
        val isTls = parsed.protocol.equals("https", ignoreCase = true)
        val host = parsed.host
        val port = if (parsed.port > 0) parsed.port else if (isTls) 443 else 80
        val hostHeader = if ((isTls && port == 443) || (!isTls && port == 80)) host else "$host:$port"

        val rawSocket = newSocket()
        val writes = WatchedWrites()
        // Connecting and reading don't notice that they were cancelled. Closing what is below TLS never waits for the hub.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                writes.awaitStuck()
            } finally {
                runCatching { rawSocket.close() }
            }
        }
        var socket = rawSocket
        val writeLock = Any()
        try {
            socket = connect(rawSocket, host, port, isTls)
            socket.soTimeout = 4_000
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = writes.to(socket.getOutputStream())

            performHandshake(input, output, hostHeader, "/v1/streams")

            sendTextFrame(
                output,
                writeLock,
                command("op" to "auth", "token" to sessionToken),
            )
            val authReply = awaitNextTextFrame(input, output, writeLock)
                ?: throw IOException("Space stream closed during auth")
            if (!saysOk(authReply)) {
                onAuthRejected()
                throw IOException("Space stream auth rejected")
            }

            if (channelId != null) {
                sendTextFrame(
                    output,
                    writeLock,
                    command("op" to "subscribe_foreground", "space_id" to spaceId, "channel_id" to channelId),
                )
                val subReply = awaitNextTextFrame(input, output, writeLock)
                    ?: throw IOException("Space stream closed during subscribe")
                if (!saysOk(subReply)) {
                    throw IOException("Space stream subscribe rejected")
                }
            } else {
                sendTextFrame(
                    output,
                    writeLock,
                    command("op" to "subscribe_space", "space_id" to spaceId),
                )
            }
            onConnected()

            coroutineScope {
                val writerJob = outgoingCommands?.let { ch ->
                    launch(Dispatchers.IO) {
                        for (cmd in ch) {
                            sendTextFrame(output, writeLock, cmd)
                        }
                    }
                }
                try {
                    val texts = Texts()
                    var heardAtMs = android.os.SystemClock.elapsedRealtime()
                    var pinged = false
                    while (currentCoroutineContext().isActive) {
                        val frame = try {
                            readFrame(input)
                        } catch (_: IdleReadTimeout) {
                            // A dead network looks just like a quiet channel, so ask.
                            val silentMs = android.os.SystemClock.elapsedRealtime() - heardAtMs
                            if (silentMs > 60_000L) throw IOException("Space stream stopped answering")
                            if (silentMs > 25_000L && !pinged) {
                                sendRawFrame(output, writeLock, SpaceWsFrameCodec.OPCODE_PING, ByteArray(0))
                                pinged = true
                            }
                            continue
                        } ?: break
                        heardAtMs = android.os.SystemClock.elapsedRealtime()
                        pinged = false

                        when (frame.opcode) {
                            SpaceWsFrameCodec.OPCODE_TEXT, SpaceWsFrameCodec.OPCODE_CONTINUATION -> texts.add(frame)?.let { text ->
                                dispatchIncomingText(text, spaceId, channelId, onEvent, onVoiceState, onVoiceSignal, onResyncRequired, onRefused)
                            }
                            SpaceWsFrameCodec.OPCODE_PING -> {
                                sendRawFrame(output, writeLock, SpaceWsFrameCodec.OPCODE_PONG, frame.payload)
                            }
                            SpaceWsFrameCodec.OPCODE_CLOSE -> break
                        }
                    }
                } finally {
                    writerJob?.cancel()
                }
            }
        } catch (e: IOException) {
            // Closing the socket looks like a failure too.
            ensureActive()
            throw e
        } finally {
            runCatching {
                val out = writes.to(socket.getOutputStream())
                sendTextFrame(out, writeLock, """{"op":"park"}""")
                sendRawFrame(out, writeLock, SpaceWsFrameCodec.OPCODE_CLOSE, ByteArray(0))
            }
            runCatching { socket.close() }
            closer.cancel()
        }
    }

    private fun command(vararg fields: Pair<String, String>) =
        JsonObject(fields.associate { (name, value) -> name to JsonPrimitive(value) }).toString()

    private fun saysOk(reply: String) = json.parseToJsonElement(reply).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true

    private suspend fun dispatchIncomingText(
        text: String,
        spaceId: String,
        channelId: String?,
        onEvent: suspend (SpaceMessageInfo) -> Unit,
        onVoiceState: suspend (SpaceVoiceSnapshot) -> Unit,
        onVoiceSignal: suspend (SpaceVoiceSignalFrame) -> Unit,
        onResyncRequired: suspend () -> Unit,
        onRefused: suspend (error: String) -> Unit,
    ) {
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        fun textOf(name: String) = (obj[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if ("error" in obj) return onRefused(textOf("error"))
        when (textOf("type")) {
            "resync_required" -> {
                onResyncRequired()
            }
            "voice_state" -> {
                val snap = runCatching { json.decodeFromString<SpaceVoiceSnapshot>(text) }.getOrNull()
                if (snap != null && snap.spaceId == spaceId) {
                    onVoiceState(snap)
                }
            }
            "voice_signal" -> {
                val sid = textOf("space_id")
                val cid = textOf("channel_id")
                val from = textOf("from_account")
                val kind = textOf("kind")
                val payload = textOf("payload")
                if (sid == spaceId && cid.isNotBlank() && from.isNotBlank() && kind.isNotBlank()) {
                    onVoiceSignal(SpaceVoiceSignalFrame(sid, cid, from, kind, payload))
                }
            }
            else -> {
                val parsedEvent = runCatching {
                    json.decodeFromString<SpaceMessageInfo>(text)
                }.getOrNull()
                if (parsedEvent != null &&
                    parsedEvent.spaceId == spaceId &&
                    (channelId == null || parsedEvent.channelId == channelId)
                ) {
                    onEvent(parsedEvent)
                }
            }
        }
    }

    private fun newSocket(): Socket {
        val trimmedProxy = socks5ProxyAddress.trim()
        if (trimmedProxy.isEmpty()) return Socket()
        val (pHost, pPort) = RelayAttestationVerifier.parseSocks5Address(trimmedProxy)
            ?: throw IOException("Invalid SOCKS5 proxy address: $trimmedProxy")
        return Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(pHost, pPort)))
    }

    private fun connect(rawSocket: Socket, host: String, port: Int, isTls: Boolean): Socket {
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
                throw IOException("TLS hostname verification failed for Space hub $host")
            }
            sslSocket
        } catch (t: Throwable) {
            runCatching { rawSocket.close() }
            throw t
        }
    }

    private fun performHandshake(
        input: InputStream,
        output: OutputStream,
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

        val statusLine = readHeaderLine(input) ?: throw IOException("Empty WebSocket handshake response")
        if (!statusLine.startsWith("HTTP/1.1 101")) {
            throw IOException("WebSocket upgrade failed: $statusLine")
        }
        var acceptHeader: String? = null
        var lineCount = 0
        while (true) {
            val line = readHeaderLine(input) ?: throw IOException("Truncated WebSocket headers")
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

    private fun readHeaderLine(input: InputStream): String? {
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

    private fun sendTextFrame(output: OutputStream, lock: Any, text: String) {
        sendRawFrame(output, lock, SpaceWsFrameCodec.OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    private fun sendRawFrame(output: OutputStream, lock: Any, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4).also { rng.nextBytes(it) }
        val encoded = SpaceWsFrameCodec.encodeMaskedClientFrame(opcode, payload, mask)
        synchronized(lock) {
            output.write(encoded)
            output.flush()
        }
    }

    private fun awaitNextTextFrame(input: InputStream, output: OutputStream, lock: Any): String? {
        val texts = Texts()
        while (true) {
            val frame = readFrame(input) ?: return null
            when (frame.opcode) {
                SpaceWsFrameCodec.OPCODE_TEXT, SpaceWsFrameCodec.OPCODE_CONTINUATION -> texts.add(frame)?.let { return it }
                SpaceWsFrameCodec.OPCODE_PING -> sendRawFrame(output, lock, SpaceWsFrameCodec.OPCODE_PONG, frame.payload)
                SpaceWsFrameCodec.OPCODE_CLOSE -> return null
            }
        }
    }

    private class IdleReadTimeout : IOException("Idle read timeout before frame start")

    private data class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    /** Audit H-11: puts messages together that come in several frames (RFC 6455). */
    private class Texts {
        private var begun: ByteArrayOutputStream? = null

        /** The whole text, or null if more of it follows. */
        fun add(frame: WsFrame): String? {
            if (frame.opcode == SpaceWsFrameCodec.OPCODE_TEXT) {
                if (begun != null) throw IOException("Unexpected new TEXT frame while fragmented message in progress")
                if (frame.fin) return frame.payload.toString(Charsets.UTF_8)
                begun = ByteArrayOutputStream(frame.payload.size.coerceAtLeast(256))
            }
            val buf = begun ?: throw IOException("Unexpected WebSocket continuation frame")
            if (buf.size() + frame.payload.size > SpaceWsFrameCodec.MAX_RECEIVED_BYTES) throw IOException("Fragmented WebSocket message exceeds bounded limit")
            buf.write(frame.payload)
            if (!frame.fin) return null
            begun = null
            return buf.toByteArray().toString(Charsets.UTF_8)
        }
    }

    private fun isDnsHostName(host: String): Boolean {
        val clean = host.trim().trimStart('[').trimEnd(']')
        if (clean.isEmpty() || clean.contains(':')) return false
        val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        return !ipv4.matches(clean)
    }

    private fun readFrame(input: InputStream): WsFrame? {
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
            val ext = readExact(input, 2)
            len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            val ext = readExact(input, 8)
            len = 0L
            for (i in 0 until 8) {
                len = (len shl 8) or (ext[i].toLong() and 0xFFL)
            }
        }
        if (len < 0L || len > SpaceWsFrameCodec.MAX_RECEIVED_BYTES.toLong()) {
            throw IOException("WebSocket frame exceeds bounded limit")
        }
        val maskKey = if (masked) readExact(input, 4) else null
        val payload = readExact(input, len.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
            }
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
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
