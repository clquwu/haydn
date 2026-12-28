package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class SiaFilesTest {
    private var now = 1_000L
    private val ticket = SiaTicket("{}", 1_000, fromTestServer = false)

    @Test
    fun afterAFailureTheNodesAreLeftAloneForFiveMinutes() = runBlocking {
        var broken = true
        val files = SiaFiles({ _, _, _ -> if (broken) throw IOException("no") else byteArrayOf(1) }, { now })
        assertTrue(files.worthTrying())
        assertNull(files.load(ticket, ""))
        assertFalse(files.worthTrying())
        now += 5 * 60_000L
        assertTrue(files.worthTrying())
        broken = false
        assertContentEquals(byteArrayOf(1), files.load(ticket, ""))
        assertTrue(files.worthTrying())
    }

    @Test
    fun aLargeFileGetsMoreTime() {
        assertEquals(15_000L, SiaFiles.limitMs(0))
        assertEquals(35_000L, SiaFiles.limitMs(1_000_000))
        assertEquals(SiaFiles.limitMs(64L * 1024 * 1024), SiaFiles.limitMs(Long.MAX_VALUE), "a server can't make a phone wait for ever")
    }

    @Test
    fun aTicketIsPassedOnAsItCame() {
        val text = """{"v":1,"size":77,"slabs":[]}"""
        val ticket = SiaFiles.ticketOf(text.encodeToByteArray(), "https://relay.example")!!
        assertEquals(Triple(text, 77L, false), Triple(ticket.text, ticket.size, ticket.fromTestServer))
        assertNull(SiaFiles.ticketOf("no ticket".encodeToByteArray(), "https://relay.example"))
    }

    /** Its disk may be broken while Sia nodes have the file. */
    @Test
    fun aServerThatCouldNotSendTheFileIsStillAskedForATicket() {
        localServer().onRequest { socket, head, _ ->
            if ("/sia-ticket" in head) socket.reply("200 OK", "ticket".encodeToByteArray()) else socket.reply("503 Service Unavailable")
        }.use { server ->
            val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
            val id = "ab".repeat(32)
            runBlocking {
                assertTrue(relay.getEncryptedBlobChecked(id) is MediaDownloadResult.Unavailable)
                assertNull(relay.siaTicket(id), "the next photo doesn't wait for it")
                assertEquals("ticket", relay.siaTicket(id, afterFailure = true)?.second?.decodeToString())
            }
        }
    }

    /** The live servers give none until the Sia nodes may be used. */
    @Test
    fun aServerThatGivesNoTicketsIsNotAskedForEveryPhoto() {
        val asked = CopyOnWriteArrayList<String>()
        fun server(status: String) = localServer().onRequest { socket, head, _ ->
            asked += "$status ${head.substringAfter("GET ").substringBefore(' ')}"
            socket.reply(status)
        }
        val servers = TicketServers { now }
        server("501 Not Implemented").use { without ->
            server("404 Not Found").use { other ->
                val relay = HttpRelayClient(listOf(without.url, other.url), autoTwoHopOhttp = false, ticketServers = servers)
                val id = "ab".repeat(32)
                repeat(2) { assertNull(runBlocking { relay.siaTicket(id) }) }
                assertEquals(1, asked.count { it == "501 Not Implemented /v1/blobs/$id/sia-ticket" }, "$asked")
                assertEquals(2, asked.count { it.startsWith("404") }, "this one may have the next file")
                now += 6 * 60 * 60_000L
                runBlocking { relay.siaTicket(id) }
                assertEquals(2, asked.count { it.startsWith("501") })
            }
        }
    }
}
