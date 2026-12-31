package chat.haydn.shared

import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Over real connections. The first server stops in the middle of the file, without closing the connection. */
class DownloadFromServersTest {
    private val file = ByteArray(300_000) { (it * 7).toByte() }

    private fun server(asked: AtomicInteger, bytes: Int) = localServer().also { socket ->
        thread(isDaemon = true) {
            while (true) {
                val one = try { socket.accept() } catch (_: java.io.IOException) { break }
                thread(isDaemon = true) {
                    runCatching {
                        one.getInputStream().readHead()
                        asked.incrementAndGet()
                        one.getOutputStream().run { write("HTTP/1.1 200 OK\r\nContent-Length: ${file.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(file, 0, bytes); flush() }
                        if (bytes < file.size) Thread.sleep(60_000)
                        one.close()
                    }
                }
            }
        }
    }

    private fun answers(status: String) = localServer().also { socket ->
        thread(isDaemon = true) {
            while (true) {
                val one = try { socket.accept() } catch (_: java.io.IOException) { break }
                runCatching { one.use { it.getInputStream().readHead(); it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) } }
            }
        }
    }

    /** Only then the sender is asked for it again. */
    @Test
    fun aFileIsGoneOnlyIfTheServersThatShouldHaveItSaySo() = runBlocking {
        answers("404 Not Found").use { lost -> answers("410 Gone").use { over -> answers("503 Service Unavailable").use { busy ->
            val relay = HttpRelayClient(listOf(lost.url, over.url, busy.url))
            suspend fun load(vararg from: String) = relay.getEncryptedBlobChecked("ab".repeat(32), from.toList()) { true }
            assertIs<MediaDownloadResult.NotFoundOrExpired>(load(lost.url))
            assertIs<MediaDownloadResult.NotFoundOrExpired>(load(lost.url, over.url))
            assertIs<MediaDownloadResult.Unavailable>(load(busy.url))
            assertIs<MediaDownloadResult.Unavailable>(load(lost.url, busy.url))
            // This phone doesn't use that server, so nobody asked it.
            assertIs<MediaDownloadResult.Unavailable>(load(lost.url, "https://else.example"))
            Unit
        } } }
    }

    @Test
    fun aServerThatStopsInTheMiddle() = runBlocking {
        val (first, second) = AtomicInteger() to AtomicInteger()
        server(first, 100_000).use { stops -> server(second, file.size).use { works ->
            val relay = HttpRelayClient(listOf(stops.url, works.url))
            suspend fun load(): Long {
                val began = System.nanoTime()
                assertContentEquals(file, assertIs<MediaDownloadResult.Ok>(relay.getEncryptedBlobChecked("ab".repeat(32), listOf(stops.url, works.url)) { it.contentEquals(file) }).bytes)
                return (System.nanoTime() - began) / 1_000_000
            }
            val ms = load()
            assertTrue(ms in DownloadChoice.LONG_MS..DownloadChoice.LONG_MS + 5_000, "$ms ms")
            assertTrue(load() < 3_000)
            assertEquals(1 to 2, first.get() to second.get())
        } }
    }
}
