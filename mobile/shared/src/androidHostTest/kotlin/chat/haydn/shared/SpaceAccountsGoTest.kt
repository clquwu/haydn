package chat.haydn.shared

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** An account that goes must not show which other Spaces are the same person's. */
class SpaceAccountsGoTest {
    private class Hub(private val status: String = "401 Unauthorized", private val spaces: String = "[]", private val deletes: String = "204 No Content") {
        val asked = ConcurrentLinkedQueue<String>()
        val server = localServer().onRequest { socket, head, body ->
            val path = head.split(" ")[1]
            when {
                path.endsWith("/statement") -> socket.reply(status)
                path == "/v1/spaces" -> socket.reply("200 OK", spaces.toByteArray())
                path.endsWith("/delete") -> { asked += body; socket.reply(deletes) }
                else -> socket.reply("500 X").also { asked += path }
            }
        }
        val url = server.url
    }

    private val me = "07".repeat(32)

    private fun <T> with(vararg hubs: Hub, ask: suspend HttpSpaceClient.() -> T): T = try {
        val client = HttpSpaceClient(me, tokensByHub = ConcurrentHashMap(hubs.associate { "${it.url}|$me" to ("token" to Long.MAX_VALUE) }), proofSigner = { _, _, _, _ -> "proof" })
        runBlocking { client.ask() }
    } finally {
        hubs.forEach { it.server.close() }
    }

    @Test
    fun anAccountThatGoesNamesNoOtherSpace() {
        val agreed = setOf("club", "choir", "new")
        val hub = Hub(spaces = Json.encodeToString(listOf(SpaceManifestInfo("choir", "Choir"), SpaceManifestInfo("new", "New"))))
        with(hub) {
            assertEquals("club", ownOn(hub.url, "club", setOf("club", "choir")))
            // No hub had confirmed it, so the phone only knows that it isn't one of the others.
            assertEquals("new", ownOn(hub.url, null, setOf("club", "choir")))
            assertNull(ownOn(hub.url, null, setOf("choir", "new")))
            deleteAccount(hub.url, "club", agreed)
            deleteAccount(hub.url, "shop", agreed)
            deleteAccount(hub.url, null, agreed)
        }
        assertEquals(listOf("""{"spaces":["club"]}""", """{"spaces":[]}""", """{"spaces":[]}"""), hub.asked.toList())
    }

    @Test
    fun theAccountOfADeletedSpaceIsKeptUntilNoHubHasIt() {
        val (there, unknown, gone, broken) = listOf(Hub(), Hub(status = "404 Not Found"), Hub(status = "410 Gone"), Hub(deletes = "503 X"))
        val hubs = listOf(there, unknown, gone, broken).map { it.url } + "http://127.0.0.1:1"
        val left = with(there, unknown, gone, broken) { deleteOn(hubs, "club") }
        assertEquals(hubs.drop(3), left)
        assertEquals(listOf("""{"spaces":["club"]}"""), there.asked.toList())
        assertTrue(unknown.asked.isEmpty() && gone.asked.isEmpty(), "asking there would make the account anew")

        val other = SpaceAccount("other", listOf(there.url))
        val phone = PersistedBetaBundle(spaceAccounts = mapOf("club" to SpaceAccount("secret", hubs, isOver = true), "choir" to other))
        val waiting = phone.withAccountLeftOn("club", left)
        assertEquals(SpaceAccount("secret", left, isOver = true) to other, waiting.spaceAccounts["club"] to waiting.spaceAccounts["choir"])
        assertEquals(mapOf("choir" to other), waiting.withAccountLeftOn("club", emptyList()).spaceAccounts)
    }
}
