package chat.haydn.shared

import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UploadGivesWayTest {
    @Test
    fun aSlowUploadStopsWhenSomebodyWaits() = stops { putBackupChunk("ab".repeat(32), ByteArray(64 * 1024)) { "proof" } }

    @Test
    fun aSlowDownloadStopsToo() {
        stops { getBackupChunk("ab".repeat(32), { "proof" }) }
        stops { getBackupSlotCandidates("ab".repeat(32), { "proof" }) }
    }

    private fun stops(ask: suspend HttpRelayClient.() -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val someoneWaits = AtomicBoolean()
            // Takes the connection and never answers.
            thread(isDaemon = true) {
                try {
                    // Kept, because one that nobody holds may be closed at any time.
                    server.accept().use {
                        someoneWaits.set(true)
                        Thread.sleep(30_000)
                    }
                } catch (_: IOException) {
                }
            }
            val relay = HttpRelayClient(
                operatorUrls = listOf("http://127.0.0.1:${server.localPort}"),
                autoTwoHopOhttp = false,
                givesWay = someoneWaits::get,
            )
            val startedAt = System.nanoTime()
            assertFailsWith<GaveWayException> { runBlocking { relay.ask() } }
            assertTrue(System.nanoTime() - startedAt < 8_000_000_000L)
        }
    }
}
