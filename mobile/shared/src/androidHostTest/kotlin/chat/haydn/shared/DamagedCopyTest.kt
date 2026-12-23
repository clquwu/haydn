package chat.haydn.shared

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class DamagedCopyTest {
    /** Answers everything with [body]. */
    private fun serve(body: ByteArray, code: () -> Int = { 200 }): ServerSocket {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    socket.getOutputStream().run {
                        write("HTTP/1.1 ${code()} OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                        flush()
                    }
                }
            }
        }
        return server
    }

    @Test
    fun aDamagedBackupChunkIsFetchedFromTheNextServer() {
        val whole = ByteArray(500) { 1 }
        val hash = PlatformCrypto.sha256(whole).toHexLower()
        serve(ByteArray(500) { 2 }).use { bad ->
            serve(whole).use { good ->
                val (badUrl, goodUrl) = listOf(bad, good).map { "http://127.0.0.1:${it.localPort}" }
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
    fun allServersAreAskedForARecordAtTheSameTime() {
        val both = CountDownLatch(2)
        // Each of them only answers once the other was asked too.
        val together = { both.countDown(); if (both.await(5, TimeUnit.SECONDS)) 200 else 500 }
        val record = """{"revision":1}""".toByteArray()
        serve(record, together).use { one ->
            serve(record, together).use { two ->
                val relay = HttpRelayClient(listOf(one, two).map { "http://127.0.0.1:${it.localPort}" }, autoTwoHopOhttp = false)
                runBlocking { relay.fetchAccountStatementsFromChecked("ab".repeat(32), 2, { _, _ -> "digest" }, true, 1, "digest", false) }
                assertEquals(0, both.count)
            }
        }
    }
}
