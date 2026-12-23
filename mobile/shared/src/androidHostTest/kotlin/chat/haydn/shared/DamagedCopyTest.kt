package chat.haydn.shared

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class DamagedCopyTest {
    /** Answers everything with [body]. */
    private fun serve(body: ByteArray): ServerSocket {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    socket.getOutputStream().run {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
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
}
