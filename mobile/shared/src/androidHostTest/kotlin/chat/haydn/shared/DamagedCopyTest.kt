package chat.haydn.shared

import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class DamagedCopyTest {
    /** Answers everything with [body]. */
    private fun serve(body: ByteArray, code: () -> Int = { 200 }) =
        localServer().onRequest { socket, _, _ -> socket.reply("${code()} OK", body) }

    @Test
    fun aDamagedBackupChunkIsFetchedFromTheNextServer() {
        val whole = ByteArray(500) { 1 }
        val hash = PlatformCrypto.sha256(whole).toHexLower()
        serve(ByteArray(500) { 2 }).use { bad ->
            serve(whole).use { good ->
                val (badUrl, goodUrl) = listOf(bad, good).map { it.url }
                val failed = mutableListOf<String>()
                val found = mutableListOf<String>()
                fun fetch(vararg servers: String) = runBlocking {
                    HttpRelayClient(servers.toList(), autoTwoHopOhttp = false)
                        .getBackupChunk("ab".repeat(32), { "proof" }, { failed += it }, { found += it }, hash)
                }
                assertContentEquals(whole, fetch(badUrl, goodUrl))
                assertEquals(listOf(goodUrl), found)
                assertEquals(listOf(badUrl), failed)
                assertNull(fetch(badUrl))
            }
        }
    }

    @Test
    fun aBackupListWithoutItsNumberIsNotTakenForNone() {
        serve(ByteArray(500)).use { server ->
            val failed = mutableListOf<String>()
            val lists = runBlocking { HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false).getBackupSlotCandidates("ab".repeat(32), { "proof" }) { failed += it } }
            assertEquals(0 to listOf(server.url), lists.size to failed)
        }
    }

    @Test
    fun aServerThatAnswersByteByByteOrStopsReadingHoldsNothingUpForLong() {
        fun client(server: ServerSocket) = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false, longestMs = 700)
        val trickles = localServer().onRequest { socket, _, _ ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".toByteArray())
            repeat(1000) { out.write(1); out.flush(); Thread.sleep(100) }
        }
        // Takes connections, and never reads.
        val deaf = localServer()
        for ((server, ask) in listOf<Pair<ServerSocket, suspend (HttpRelayClient) -> Any?>>(
            trickles to { it.getBackupSlotCandidates("ab".repeat(32), { "proof" }) {} },
            deaf to { it.putBackupChunk("ab".repeat(32), ByteArray(8 * 1024 * 1024)) { "proof" } },
        )) server.use {
            val startedAt = System.nanoTime()
            runBlocking { runCatching { ask(client(server)) } }
            assertTrue((System.nanoTime() - startedAt) / 1_000_000 in 600..5_000, "${(System.nanoTime() - startedAt) / 1_000_000} ms")
        }
    }

    @Test
    fun aServerThatJustFailedIsAskedLastForTheNextFile() {
        val whole = ByteArray(500) { 1 }
        val asked = AtomicInteger()
        serve(ByteArray(0)) { asked.incrementAndGet(); 500 }.use { bad ->
            serve(whole).use { good ->
                // The server of one chat, which isn't one of the user's own.
                val client = HttpRelayClient(listOf(good.url), autoTwoHopOhttp = false, otherChatServers = setOf(bad.url))
                repeat(3) {
                    val found = runBlocking { client.getEncryptedBlobChecked("cd".repeat(32), listOf(bad.url, good.url), null) }
                    assertContentEquals(whole, (found as MediaDownloadResult.Ok).bytes)
                }
            }
        }
        assertEquals(1, asked.get())
    }

    @Test
    fun aServerWithAnotherChunkOfThatNameSaysSo() {
        serve(ByteArray(0)) { 409 }.use { server ->
            assertFailsWith<IllegalStateException> {
                runBlocking { HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false).putBackupChunk("ab".repeat(32), ByteArray(64)) { "proof" } }
            }
        }
    }

    /** The first one only answers once the other has the backup too. */
    @Test
    fun bothServersGetTheBackupAtTheSameTime() {
        val both = CountDownLatch(2)
        fun server(status: String) = localServer().onRequest { socket, _, _ ->
            both.countDown()
            socket.reply(if (both.await(5, TimeUnit.SECONDS)) status else "500 Too late")
        }
        server("200 OK").use { first ->
            server("409 Conflict").use { second ->
                val relay = HttpRelayClient(listOf(first.url, second.url), autoTwoHopOhttp = false)
                assertEquals(listOf(first.url), runBlocking { relay.putBackupSlot("ab".repeat(32), 2, ByteArray(64)) { "proof" } })
            }
        }
    }

    @Test
    fun healthyServersAreAskedAgainAfterAMomentOrAChange() {
        val healthy = AllHealthy(listOf("a", "b"), networkReturns = 1, atNanos = 0)
        assertTrue(healthy.stillCounts(listOf("a", "b"), 1, 4_000_000_000L))
        assertFalse(healthy.stillCounts(listOf("a", "b"), 1, 5_000_000_000L))
        assertFalse(healthy.stillCounts(listOf("a"), 1, 1L), "other servers")
        assertFalse(healthy.stillCounts(listOf("a", "b"), 2, 1L), "the network was away")
    }

    @Test
    fun noOtherServerIsAskedOnceNobodyWaits() {
        val stalled = CountDownLatch(1)
        val left = CountDownLatch(1)
        val asked = AtomicInteger()
        localServer().onRequest { socket, _, _ -> stalled.countDown(); left.await(5, TimeUnit.SECONDS); socket.close() }.use { first ->
            serve(byteArrayOf(1)) { asked.incrementAndGet(); 200 }.use { second ->
                val relay = HttpRelayClient(listOf(first.url, second.url), autoTwoHopOhttp = false)
                runBlocking {
                    val waiting = launch(Dispatchers.IO) { relay.getEncryptedBlobChecked("ab".repeat(32), emptyList(), null) }
                    stalled.await(5, TimeUnit.SECONDS)
                    waiting.cancel()
                    left.countDown()
                    waiting.join()
                }
                assertEquals(0, asked.get())
            }
        }
    }

    @Test
    fun allServersAreAskedForARecordAtTheSameTime() {
        val both = CountDownLatch(2)
        // Each of them only answers once the other was asked too.
        val together = { both.countDown(); if (both.await(5, TimeUnit.SECONDS)) 200 else 500 }
        val record = """{"revision":1}""".toByteArray()
        serve(record, together).use { one ->
            serve(record, together).use { two ->
                val relay = HttpRelayClient(listOf(one, two).map { it.url }, autoTwoHopOhttp = false)
                runBlocking { relay.fetchAccountStatementsFromChecked("ab".repeat(32), 2, { _, _ -> "digest" }, true, 1, "digest", false) }
                assertEquals(0, both.count)
            }
        }
    }

    @Test
    fun allServersAreAskedForTheBackupListAtTheSameTime() {
        val both = CountDownLatch(2)
        fun list(revision: Int) = localServer().onRequest { socket, _, _ ->
            both.countDown()
            val status = if (both.await(5, TimeUnit.SECONDS)) "200 OK" else "500 X"
            socket.reply("$status\r\nX-Haydn-Backup-Revision: $revision", byteArrayOf(1))
        }
        list(3).use { one ->
            list(4).use { two ->
                val lists = runBlocking { HttpRelayClient(listOf(one, two).map { it.url }, autoTwoHopOhttp = false).getBackupSlotCandidates("ab".repeat(32), { "proof" }) }
                assertEquals(listOf(4L, 3L), lists.map { it.first })
            }
        }
    }

    @Test
    fun aServerThatStopsInTheMiddleOfItsAnswerDoesNotCountAsWorking() {
        localServer().onRequest { socket, _, _ ->
            socket.use { it.getOutputStream().write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n64\r\n{".toByteArray()) }
        }.use { server ->
            val outages = ServerOutages()
            val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false, outages = outages)
            runBlocking { relay.getBackupSlotCandidates("ab".repeat(32), { "proof" }) }
            assertTrue(outages.isSilent(server.url))
        }
    }
}
