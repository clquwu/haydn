package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ShallowJsonTest {
    @Test
    fun limits_nesting_depth_without_crashing() {
        val ok = "[".repeat(32) + "]".repeat(32)
        assertEquals(ok, requireShallowJson(ok))
        assertFailsWith<IllegalArgumentException> { requireShallowJson("[".repeat(33) + "]".repeat(33)) }
        assertFailsWith<IllegalArgumentException> { requireShallowJson("{".repeat(100_000) + "}".repeat(100_000)) }
        assertFailsWith<IllegalArgumentException> { requireShallowJson("]".repeat(1)) }
    }

    @Test
    fun readAnswerTurnsDeepJsonIntoIoException() {
        assertFailsWith<IOException> { Json.readAnswer("[".repeat(30_000) + "]".repeat(30_000)) }
        assertFailsWith<IOException> { Json.readAnswer("{\"status\":200,\"x\":" + "[".repeat(5_000) + "]".repeat(5_000) + "}") }
        assertFailsWith<IOException> { Json.readAnswer("{bad") }
    }

    @Test
    fun spaceHubDeepJsonOnSessionAndNewsNameThrowsIoException() = runBlocking<Unit> {
        val deep = ("{\"x\":" + "[".repeat(5_000) + "]".repeat(5_000) + "}").toByteArray()
        localServer().onRequest { socket, _, _ ->
            socket.reply("200 OK", deep)
        }.use { hub ->
            val unauthed = HttpSpaceClient(
                me = "ab".repeat(32),
                statementJsonProvider = { """{"version":1}""" },
                proofSigner = { _, _, _, _ -> "proof" },
            )
            assertFailsWith<IOException> { unauthed.obtainSessionToken(hub.url) }
            val authed = HttpSpaceClient(
                me = "ab".repeat(32),
                tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|${"ab".repeat(32)}" to ("tok" to Long.MAX_VALUE))),
            )
            assertFailsWith<IOException> { authed.newsName(hub.url) }
        }
    }

    @Test
    fun refuses_non_json_tricks_and_unterminated_strings() {
        for (bad in listOf("'\"'", "a\"[", "/*\"*/", "#", "{\"a\":\"open", "{\"a\":\"\\")) {
            assertFailsWith<IllegalArgumentException>(bad) { requireShallowJson(bad) }
        }
    }

    @Test
    fun ignores_brackets_and_escaped_quotes_inside_strings() {
        val nestedText = """{"note":"\"${"[".repeat(60)}${"{".repeat(60)}\""}"""
        assertEquals(nestedText, requireShallowJson(nestedText))
        val statement = """{"version":1,"account":"${"ab".repeat(32)}","revision":2,"devices":[{"id":"${"cd".repeat(16)}","public_key":"${"ef".repeat(32)}"}],"expires_at":1800000000,"signature":"sig"}"""
        assertEquals(statement, requireShallowJson(statement))
    }

    @Test
    fun caps_total_json_elements() {
        val ok = "[" + List(9) { "0" }.joinToString(",") + "]"
        assertEquals(ok, requireShallowJson(ok, mostElements = 10))
        assertFailsWith<IllegalArgumentException> { requireShallowJson(ok, mostElements = 9) }
        val tinyFlood = "[" + List(MOST_JSON_ELEMENTS) { "0" }.joinToString(",") + "]"
        assertFailsWith<IllegalArgumentException> { requireShallowJson(tinyFlood) }
        // Replication exports can exceed MOST_JSON_ELEMENTS with many members, so they use MOST_REPLICATE_JSON_ELEMENTS.
        val members = "{\"m\":[" + List(16_000) { "{\"a\":1,\"b\":2,\"c\":3,\"d\":4,\"e\":5,\"f\":6}" }.joinToString(",") + "]}"
        assertFailsWith<IllegalArgumentException> { requireShallowJson(members) }
        assertEquals(members, requireShallowJson(members, mostElements = MOST_REPLICATE_JSON_ELEMENTS))
    }

    @Test
    fun ownerProofHandlesLargeReplicationExportOverDefaultElementCap() = runBlocking<Unit> {
        val me = "ab".repeat(32)
        val manyMembers = (1..16_000).joinToString(",") { i ->
            val acct = "%064x".format(i)
            """"$acct":{"account_id_hex":"$acct","display_name":"m$i","role_ids":["member"],"joined_at_ms":1,"banned":false}"""
        }
        val exportJson = ("""{"manifest":{"space_id":"s","name":"Big","founder_account_hex":"$me"},"members":{$manyMembers},"channel_events":{},"changes":{},"origin":{"changes":[]}}""").toByteArray()
        localServer().onRequest { socket, _, _ ->
            socket.reply("200 OK", exportJson)
        }.use { hub ->
            val client = HttpSpaceClient(
                me = me,
                tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|$me" to ("tok" to Long.MAX_VALUE))),
            )
            assertEquals("", client.ownerProof(hub.url, "s"))
        }
    }
}
