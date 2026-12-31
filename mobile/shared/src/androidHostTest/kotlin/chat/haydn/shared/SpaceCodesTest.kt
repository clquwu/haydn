package chat.haydn.shared

import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** Servers whose operator limits who creates Spaces there. */
class SpaceCodesTest {
    private val servers = mutableListOf<ServerSocket>()
    private val club = SpaceManifestInfo("s", "Club", founderAccountHex = "me", channels = listOf(SpaceChannelInfo("general", "General")))
    private val manifest = Json.encodeToString(club)

    @AfterTest
    fun stop() = servers.forEach { it.close() }

    /** Takes a new Space with the code "good", or whatever comes if [open]. */
    private inner class Limited(val open: Boolean = false, val says: String? = """{"space_code":"wrong"}""") {
        val codes = CopyOnWriteArrayList<String>()
        val asked = CopyOnWriteArrayList<String>()
        @Volatile var has = false
        @Volatile var losesAnswer = false
        val url = localServer().onRequest { socket, head, _ ->
            val (method, path) = head.split(" ")
            val code = Regex("(?i)x-haydn-space-code: (.*)").find(head)?.groupValues?.get(1)?.trim()
            asked += "$method ${path.substringBefore("?")}"
            if (code != null) codes += code
            when {
                path == "/v1/health" -> socket.reply("200 OK", """{"ok":true${says?.let { ""","spaces_created_by":"$it"""" }.orEmpty()}}""".toByteArray())
                method == "GET" && path == "/v1/spaces" -> socket.reply("200 OK", (if (has) "[$manifest]" else "[]").toByteArray())
                method == "GET" -> socket.reply("200 OK", """{"manifest":$manifest,"channel_events":{}}""".toByteArray())
                !open && !has && code != "good" -> socket.reply("403 Forbidden", says.orEmpty().toByteArray())
                else -> {
                    has = true
                    if (losesAnswer) socket.reply("503 Service Unavailable") else socket.reply("200 OK", manifest.toByteArray())
                }
            }
        }.also { servers += it }.url
    }

    private fun client(vararg hubs: Limited) = HttpSpaceClient(
        me = "me", tokensByHub = ConcurrentHashMap(hubs.associate { "${it.url}|me" to ("token" to Long.MAX_VALUE) }),
    )

    @Test
    fun onlyTheServerThatWasChosenGetsTheCodeAndNoOtherOneMakesTheSpace() = runBlocking {
        val (first, second) = Limited() to Limited(open = true)
        val client = client(first, second)
        val unsure = mutableSetOf<String>()
        suspend fun create(code: String) = client.createSpace(
            listOf(first.url, second.url), "Club", "", "Me", unsure.toSet(), code,
            beforeAsking = {}, note = { hub, isUnsure -> if (isUnsure) unsure += hub else unsure -= hub },
        )
        for (code in listOf("", "bad")) {
            val refused = assertFailsWith<SpaceHttpStatusException> { create(code) }
            assertEquals(SpaceCode.WRONG.userMessage, assertIs<SpaceCodeException>(refused.aboutCode()).userMessage)
        }
        assertTrue(second.asked.isEmpty())
        assertTrue(unsure.isEmpty(), "it said no, so nothing is unclear")
        assertEquals(first.url to "s", create("good").let { it.first to it.second.spaceId })
        assertEquals(listOf("bad", "good"), first.codes.toList())

        // One that doesn't answer: the next one makes the Space, but doesn't see the code.
        val gone = localServer().also { it.close() }
        client.createSpace(listOf(gone.url, second.url), "Club", "", "Me", emptySet(), "good", {}, { _, _ -> }).let { assertEquals(second.url, it.first) }
        assertTrue(second.codes.isEmpty())
    }

    @Test
    fun aLostAnswerNeedsNoSecondCode() = runBlocking {
        val hub = Limited().apply { losesAnswer = true }
        val client = client(hub)
        suspend fun create(code: String) = client.createSpace(listOf(hub.url), "Club", "", "Me", emptySet(), code, {}, { _, _ -> }).second.spaceId
        assertEquals("s", create("good"))
        assertEquals("s", create(""))
        assertEquals(1, hub.asked.count { it.startsWith("POST") })
    }

    @Test
    fun aBackupServerGetsItsCodeOnlyForANewCopy() = runBlocking {
        val (main, backup) = Limited(open = true).apply { has = true } to Limited(says = """{"space_code":"needed"}""")
        val client = client(main, backup)
        val refused = assertFailsWith<SpaceHttpStatusException> { client.copyToNew(main.url, backup.url, "s") {} }
        assertEquals("This server needs a code before it takes a Space. Nothing was changed.", refused.aboutCode(asBackup = true)?.userMessage)
        assertEquals(true, client.copyToNew(main.url, backup.url, "s", "good") {})
        assertEquals(true, client.copyToNew(main.url, backup.url, "s") {}, "it has the Space already")
        assertEquals(listOf("good"), backup.codes.toList())
        assertTrue(main.codes.isEmpty())
    }

    @Test
    fun aServerSaysWhoMayCreateSpaces() = runBlocking {
        for ((says, means) in listOf("me" to SpaceCreators.ME, "invited" to SpaceCreators.INVITED, "everybody" to SpaceCreators.EVERYBODY, "friends" to null, null to null)) {
            val hub = Limited(says = says)
            assertEquals(means, HttpSpaceClient(me = "").whoCreates(hub.url))
            assertEquals(listOf("GET /v1/health"), hub.asked.toList(), "no account is named")
        }
    }

    @Test
    fun refusalsAreToldApart() {
        fun said(body: String) = spaceCodeIn(body.toByteArray())
        for (code in SpaceCode.entries) assertEquals(code, said("""{"space_code":"${code.name.lowercase()}"}"""))
        assertEquals(SpaceCode.NEEDED, said("""{"space_code":"something new"}"""))
        for (other in listOf("", "no", "[]", """{"other":1}""", """{"space_code":{}}""")) assertNull(said(other))
        assertNull(SpaceHttpStatusException(403, "").aboutCode())
        assertEquals(HaydnErrorCopy.MANY_CODES, SpaceHttpStatusException(429, "").aboutCode()?.userMessage)
    }

    @Test
    fun aPastedCodeCanBeSent() {
        assertEquals("0123abcd", cleanSpaceCode(" 0123\n abcd\u00a0"))
        assertEquals("a??b", cleanSpaceCode("aé—b"))
        assertEquals(200, cleanSpaceCode("a".repeat(5_000)).length)
    }
}
