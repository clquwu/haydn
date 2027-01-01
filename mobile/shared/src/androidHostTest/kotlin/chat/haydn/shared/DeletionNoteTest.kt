package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

class DeletionNoteTest {
    @Test
    fun theDocumentIsTheSameAsOnTheServer() {
        val account = "ab".repeat(32)
        val doc = deletionNoteDocument(account, "/origin/relay.example.org/v1/accounts/$account/delete")
        assertEquals(account, doc.getValue("group").jsonPrimitive.content)
        assertEquals("dff1155cb21e075a9ea709cb40dbd0b71598f87eb3ce8a4fe89f7b106610834c", doc.getValue("scope").jsonPrimitive.content)
        assertEquals(1, doc.getValue("revision").jsonPrimitive.int)
        assertEquals("8858f8cf45bc717ee2ef06ed4291da157077bd2a9c7e708a1faaa49903861958", doc.getValue("digest").jsonPrimitive.content)
    }

    @Test
    fun anOlderListProvesNothing() {
        val pinned = 2L to "aa"
        assertTrue(listMayProve(2, "aa", pinned), "same revision, same digest")
        assertFalse(listMayProve(2, "bb", pinned), "same revision, other digest")
        assertTrue(listMayProve(3, "bb", pinned), "newer revision")
        assertFalse(listMayProve(1, "aa", pinned), "older revision")
        assertTrue(listMayProve(1, "aa", pinned = null), "nothing pinned")
    }

    @Test
    fun whatIsNoNoteIsIgnored() {
        assertNotNull(deletionNoteIn("""{"statement":{"revision":1},"device":"aa","signature":"bb"}""".toByteArray()))
        val deep = """{"statement":""" + "[".repeat(1000) + "]".repeat(1000) + ""","device":"aa","signature":"bb"}"""
        val oversized = """{"statement":{"pad":"${"x".repeat(65 * 1024)}"},"device":"aa","signature":"bb"}"""
        for (bad in listOf(
            ByteArray(0),
            "<html>410 Gone</html>".toByteArray(),
            """{"statement":{}}""".toByteArray(),
            """{"device":"aa","signature":"bb"}""".toByteArray(),
            """{"statement":[],"device":"aa","signature":"bb"}""".toByteArray(),
            """{"statement":{},"device":123,"signature":"bb"}""".toByteArray(),
            """{"statement":{},"device":"aa","signature":true}""".toByteArray(),
            deep.toByteArray(),
            oversized.toByteArray(),
            byteArrayOf(0xff.toByte(), 0xfe.toByte()),
        )) {
            assertNull(deletionNoteIn(bad))
        }
    }

    @Test
    fun theNoteComesWithThe410() {
        val body = """{"statement":{"revision":1},"device":"aa","signature":"bb"}""".toByteArray()
        localServer().onRequest { socket, _, _ -> socket.reply("410 Gone", body) }.use { server ->
            val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
            val account = "ab".repeat(32)
            runBlocking {
                val answer = relay.latestAnswer(server.url, account)
                assertNotNull(answer)
                assertEquals(410, answer.first)
                assertContentEquals(body, answer.second)
                assertEquals(410, relay.accountStatus(server.url, account))
            }
        }
    }
}
