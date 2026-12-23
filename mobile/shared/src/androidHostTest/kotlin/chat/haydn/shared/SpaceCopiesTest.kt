package chat.haydn.shared

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class SpaceCopiesTest {
    /** Copies messages like a real hub. Those in a [damaged] channel are left alone, and nothing new gets in. */
    private inner class Hub(vararg messages: Pair<String, Long>) {
        val messages = ConcurrentHashMap(messages.toMap())
        /** Messages of a channel that the other hub deleted. */
        var ofDeletedChannel = 0
        @Volatile var damaged = false
        /** Restored from a backup, until somebody brings everything. */
        @Volatile var lacksMessages = false
        @Volatile var refusesUnsigned = false
        @Volatile var erased = false
        private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).also { servers += it }
        val url = "http://127.0.0.1:${server.localPort}"

        init {
            thread(isDaemon = true) { runCatching { while (true) server.accept().use(::answer) } }
        }

        private fun answer(socket: Socket) {
            val input = socket.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
            val body = input.readNBytes(length).decodeToString()
            val (method, path) = head.split(" ")
            val answer = when {
                path == "/v1/spaces" -> "[$manifest]"
                method == "GET" -> copy(path.substringAfter("since_ms=").substringBefore("&").toLong())
                path.endsWith("/hubs") -> manifest.also { if (parsed(body).getValue("erase").jsonPrimitive.boolean) erased = true }
                else -> take(parsed(body))
            }
            val status = if (answer == null) "404 Not Found" else "200 OK"
            val bytes = answer.orEmpty().toByteArray()
            socket.getOutputStream().run {
                write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                flush()
            }
        }

        private fun copy(sinceMs: Long): String? {
            if (lacksMessages && sinceMs > 0) return null
            return buildJsonObject {
                put("manifest", parsed(manifest))
                put("since_ms", sinceMs)
                putJsonObject("channel_events") {
                    putMessages("general", if (damaged) emptyMap() else messages.filterValues { it >= sinceMs })
                    putMessages("deleted", List(ofDeletedChannel) { "gone$it" to 0L }.toMap())
                }
                if (damaged) putJsonArray("unreadable") { add("general") }
            }.toString()
        }

        private fun JsonObjectBuilder.putMessages(channel: String, messages: Map<String, Long>) = putJsonArray(channel) {
            for ((id, at) in messages) add(buildJsonObject { put("event_id", id); put("created_at_ms", at) })
        }

        private fun take(copy: JsonObject): String? {
            if (lacksMessages && copy.getValue("since_ms").jsonPrimitive.long > 0) return null
            lacksMessages = false
            fun events(channel: String) = copy.getValue("channel_events").jsonObject.getValue(channel).jsonArray.map { it.jsonObject }
            val general = events("general")
            val takes = !damaged && !refusesUnsigned
            if (takes) for (event in general) messages[event.getValue("event_id").jsonPrimitive.content] = event.getValue("created_at_ms").jsonPrimitive.long
            val leftOut = events("deleted").size + if (takes) 0 else general.size
            return JsonObject(parsed(manifest) + ("left_out" to JsonPrimitive(leftOut))).toString()
        }
    }

    private fun parsed(json: String) = Json.parseToJsonElement(json).jsonObject

    private val servers = mutableListOf<ServerSocket>()
    private val space = SpaceManifestInfo("s", "Club", founderAccountHex = "me", adminAccounts = listOf("bob"), channels = listOf(SpaceChannelInfo("general", "General")))
    private val manifest = Json.encodeToString(space)

    @AfterTest
    fun stop() = servers.forEach { it.close() }

    private fun client(vararg hubs: Hub) = HttpSpaceClient(
        proofSigner = { _, _, _, _ -> "proof" },
        tokensByHub = ConcurrentHashMap(hubs.flatMap { hub -> listOf("me", "bob").map { "${hub.url}|$it" to ("token" to Long.MAX_VALUE) } }.toMap()),
    )

    @Test
    fun aHubOnlyDeletesItsCopyOnceTheOthersHaveEverything() = runBlocking {
        val hour = SpaceCopy.OVERLAP_MS
        val (main, leaving) = Hub() to Hub("old" to hour, "new" to 9 * hour)
        leaving.ofDeletedChannel = 2
        val client = client(main, leaving)
        suspend fun clearOut(sinceMs: Long) = client.clearOut(leaving.url, main.url, "me", "s", listOf(main.url), sinceMs)

        // Also without new messages the older ones may only be here.
        main.damaged = true
        assertFalse(clearOut(5 * hour))
        assertFalse(clearOut(10 * hour))
        assertFalse(leaving.erased)

        // Repaired, but from a backup.
        main.damaged = false
        main.lacksMessages = true
        assertTrue(clearOut(5 * hour))
        assertTrue(leaving.erased)
        assertEquals(setOf("old", "new"), main.messages.keys.toSet())
    }

    @Test
    fun aHubWithADamagedChannelDoesNotCountAsUpToDate() = runBlocking {
        val hour = SpaceCopy.OVERLAP_MS
        val (main, backup) = Hub("a" to 9 * hour) to Hub("b" to 9 * hour)
        val client = client(main, backup)
        val copied = BetaSpace(space.copy(activeHubs = listOf(main.url, backup.url)), hubsCopiedAtMs = 9 * hour, hubsCopiedByOwner = true)
        suspend fun copy(me: String = "me") = client.copyBetween(copied, main.url, me) {}

        backup.damaged = true
        assertEquals(0, copy())
        assertEquals(0, copy("bob"))
        assertEquals(setOf("a"), main.messages.keys.toSet())
        backup.damaged = false
        assertEquals(1, copy())
        assertEquals(setOf("a", "b"), main.messages.keys.toSet())
        assertEquals(setOf("a", "b"), backup.messages.keys.toSet())

        // Hubs take what isn't signed only from the owner, so another admin's phone doesn't wait for that.
        backup.refusesUnsigned = true
        assertEquals(1, copy("bob"))
        assertEquals(0, copy("me"))
    }
}
