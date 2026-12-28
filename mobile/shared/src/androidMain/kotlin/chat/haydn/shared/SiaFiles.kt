package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** `core/haydn-sia-reader/src/android.rs`. It blocks until the file is there, and throws an [IOException]. */
internal object SiaNative {
    init {
        // The reader is part of this library.
        System.loadLibrary("haydn_quil_delivery")
    }

    external fun read(ticket: String, sha256: String, maxBytes: Int, limitMs: Long, ownNetwork: Boolean): ByteArray
}

/** With this, a phone can read one file from the Sia nodes. A server gives it out and pays the nodes. */
internal class SiaTicket(val text: String, val size: Long, val fromTestServer: Boolean)

/**
 * Reads files straight from the Sia nodes. They see the phone's IP address, and which pieces of which file it takes. They
 * don't see who wants it, or what is in it.
 */
internal class SiaFiles(
    private val read: (SiaTicket, sha256: String, limitMs: Long) -> ByteArray,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var restUntilMs = 0L

    /** False for a while after the nodes didn't answer, or every photo of a chat would wait for them. */
    fun worthTrying(): Boolean = nowMs() >= restUntilMs

    /** `null` when the nodes didn't send the file. */
    suspend fun load(ticket: SiaTicket, sha256: String): ByteArray? = try {
        runInterruptible(Dispatchers.IO) { read(ticket, sha256, limitMs(ticket.size)) }.also { restUntilMs = 0L }
    } catch (_: IOException) {
        restUntilMs = nowMs() + REST_MS
        null
    }

    companion object {
        private const val REST_MS = 5 * 60_000L

        /** 15 seconds, and time for at least 50 KB each second. */
        fun limitMs(size: Long): Long = 15_000L + size.coerceIn(0L, 64L * 1024 * 1024) / 50

        fun ticketOf(answer: ByteArray, server: String): SiaTicket? = try {
            val text = answer.decodeToString()
            SiaTicket(text, reading.decodeFromString<Size>(text).size, fromTestServer = server.startsWith("http://"))
        } catch (_: IllegalArgumentException) {
            null
        }

        private val reading = Json { ignoreUnknownKeys = true }

        @Serializable
        private class Size(val size: Long)
    }
}

/** Servers that give no tickets are left alone for a while. */
class TicketServers(private val nowMs: () -> Long = System::currentTimeMillis) {
    private val askAgainAtMs = ConcurrentHashMap<String, Long>()

    fun gives(server: String): Boolean = nowMs() >= (askAgainAtMs[server] ?: 0L)

    fun givesNone(server: String) {
        askAgainAtMs[server] = nowMs() + 6 * 60 * 60_000L
    }
}
