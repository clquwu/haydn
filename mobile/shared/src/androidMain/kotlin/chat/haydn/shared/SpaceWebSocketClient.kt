package chat.haydn.shared

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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
import java.io.ByteArrayOutputStream
import java.io.IOException

internal data class SpaceVoiceSignalFrame(
    val spaceId: String,
    val channelId: String,
    val fromAccount: String,
    val kind: String,
    val payload: String,
)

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
        val connection = WebSocketConnection(socks5ProxyAddress)
        // Connecting and reading don't notice that they were cancelled.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                connection.awaitStuck()
            } finally {
                connection.cut()
            }
        }
        try {
            connection.connect(hubUrl, "/v1/streams", readTimeoutMs = 4_000)

            connection.sendText(command("op" to "auth", "token" to sessionToken))
            val authReply = awaitNextText(connection)
                ?: throw IOException("Space stream closed during auth")
            if (!saysOk(authReply)) {
                onAuthRejected()
                throw IOException("Space stream auth rejected")
            }

            if (channelId != null) {
                connection.sendText(command("op" to "subscribe_foreground", "space_id" to spaceId, "channel_id" to channelId))
                val subReply = awaitNextText(connection)
                    ?: throw IOException("Space stream closed during subscribe")
                if (!saysOk(subReply)) {
                    throw IOException("Space stream subscribe rejected")
                }
            } else {
                connection.sendText(command("op" to "subscribe_space", "space_id" to spaceId))
            }
            onConnected()

            coroutineScope {
                val writerJob = outgoingCommands?.let { ch ->
                    launch(Dispatchers.IO) {
                        for (cmd in ch) {
                            connection.sendText(cmd)
                        }
                    }
                }
                try {
                    val texts = Texts()
                    var heardAtMs = android.os.SystemClock.elapsedRealtime()
                    var pinged = false
                    while (currentCoroutineContext().isActive) {
                        val frame = try {
                            connection.read()
                        } catch (_: WebSocketConnection.IdleReadTimeout) {
                            // A dead network looks just like a quiet channel, so ask.
                            val silentMs = android.os.SystemClock.elapsedRealtime() - heardAtMs
                            if (silentMs > 60_000L) throw IOException("Space stream stopped answering")
                            if (silentMs > 25_000L && !pinged) {
                                connection.send(SpaceWsFrameCodec.OPCODE_PING, ByteArray(0))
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
                                connection.send(SpaceWsFrameCodec.OPCODE_PONG, frame.payload)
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
            runCatching { connection.sendText("""{"op":"park"}""") }
            connection.close()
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

    private fun WebSocketConnection.sendText(text: String) = send(SpaceWsFrameCodec.OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    private fun awaitNextText(connection: WebSocketConnection): String? {
        val texts = Texts()
        while (true) {
            val frame = connection.read() ?: return null
            when (frame.opcode) {
                SpaceWsFrameCodec.OPCODE_TEXT, SpaceWsFrameCodec.OPCODE_CONTINUATION -> texts.add(frame)?.let { return it }
                SpaceWsFrameCodec.OPCODE_PING -> connection.send(SpaceWsFrameCodec.OPCODE_PONG, frame.payload)
                SpaceWsFrameCodec.OPCODE_CLOSE -> return null
            }
        }
    }

    /** Audit H-11: puts messages together that come in several frames (RFC 6455). */
    private class Texts {
        private var begun: ByteArrayOutputStream? = null

        /** The whole text, or null if more of it follows. */
        fun add(frame: WebSocketConnection.WsFrame): String? {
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
}
