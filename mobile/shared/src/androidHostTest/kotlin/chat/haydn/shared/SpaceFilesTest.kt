package chat.haydn.shared

import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SpaceFilesTest {
    private val servers = mutableListOf<ServerSocket>()

    @AfterTest
    fun close() = servers.forEach { it.close() }

    private fun client(vararg urls: String) = HttpSpaceClient(tokensByHub = ConcurrentHashMap(urls.associate { "$it|me" to ("token" to Long.MAX_VALUE) }))

    /** Keeps files by their name, like a hub. */
    private inner class Hub(var isFull: Boolean = false) {
        val files = ConcurrentHashMap<String, String>()
        /** Named by posts here. */
        val wanted = ConcurrentHashMap<String, Long>()
        val asked = ConcurrentLinkedQueue<String>()
        val bodies = ConcurrentLinkedQueue<String>()
        val url = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            val id = path.substringAfterLast("/")
            asked += "$method ${path.substringAfterLast("/channels/general/")}"
            when {
                path.endsWith("/files/missing") -> socket.reply("200 OK", (wanted - files.keys).entries
                    .joinToString(",", "[", "]") { """{"channel_id":"general","id":"${it.key}","size":${it.value}}""" }.toByteArray())
                method == "PUT" -> if (isFull) socket.reply("507 Insufficient Storage") else { files[id] = body; socket.reply("201 Created") }
                "/files/" in path -> files[id]?.let { socket.reply("200 OK", it.toByteArray()) } ?: socket.reply("404 Not Found")
                else -> {
                    bodies += body
                    val post = Json.parseToJsonElement(body).jsonObject
                    val named = post["files"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("id").jsonPrimitive.content }
                    if (!files.keys.containsAll(named)) socket.reply("424 Failed Dependency")
                    else socket.reply("200 OK", Json.encodeToString(SpaceMessageInfo(1, "s", "general", EVENT, "me", "Me", body = "")).toByteArray())
                }
            }
        }.also { servers += it }.url
    }

    private fun idOf(content: String) = PlatformCrypto.sha256(content.encodeToByteArray()).toHexLower()
    private fun file(content: String) = SpacePostFile(idOf(content), content.length.toLong(), "about")

    private suspend fun post(hub: Hub, vararg contents: String, lost: Boolean = false) = client(hub.url).postMessage(
        listOf(hub.url), "me", "s", "general", EVENT, "", SpaceChannelPrivacyTier.MEMBERS_ONLY, files = contents.map(::file),
        contentOf = { wanted -> contents.first { idOf(it) == wanted.id }.encodeToByteArray().takeUnless { lost } },
    )

    @Test
    fun aFileIsSentOnceAndOnlyIfTheHubLacksIt() = runBlocking {
        val hub = Hub()
        post(hub, "photo", "preview")
        assertEquals(listOf("POST events", "PUT files/${idOf("photo")}", "PUT files/${idOf("preview")}", "POST events"), hub.asked.toList())
        hub.asked.clear()
        // The answer got lost, so the phone tries again.
        post(hub, "photo", "preview")
        assertEquals(listOf("POST events"), hub.asked.toList())
    }

    @Test
    fun theUserHearsWhyAFileWasNotSent() = runBlocking {
        assertEquals(HaydnErrorCopy.NO_ROOM, assertFailsWith<NotDoneException> { post(Hub(isFull = true), "photo") }.userMessage)
        assertEquals(HaydnErrorCopy.FILE_LOST, assertFailsWith<NotDoneException> { post(Hub(), "photo", lost = true) }.userMessage)
        val waiting = mutableListOf(WaitingPost("general", "", eventId = "a", atMs = 1), WaitingPost("general", "Hi", eventId = "b", atMs = 2))
        val told = mutableListOf<String>()
        val done = sendInOrder(
            next = { waiting.firstOrNull() },
            send = { if (it.eventId == "a") throw NotDoneException(HaydnErrorCopy.NO_ROOM) else waiting.remove(it) },
            refuse = { post, why -> told += why; waiting.remove(post) },
            tooFast = { "" },
        )
        assertTrue(done, "it doesn't hold up the others")
        assertEquals(listOf(HaydnErrorCopy.NO_ROOM), told)
    }

    @Test
    fun aFileComesFromWhicheverHubHasIt() = runBlocking {
        val (first, second, third) = listOf(Hub(), Hub(), Hub())
        first.files[idOf("photo")] = "something else"
        third.files[idOf("photo")] = "photo"
        val hubs = listOf(first.url, second.url, third.url)
        assertEquals("photo", client(*hubs.toTypedArray()).file(hubs, "me", "s", "general", idOf("photo"))?.decodeToString())
        assertNull(client(*hubs.toTypedArray()).file(hubs, "me", "s", "general", idOf("other")))
        assertFailsWith<Exception>("one that doesn't answer may have it") {
            client(second.url).file(listOf(second.url, "http://127.0.0.1:1"), "me", "s", "general", idOf("other"))
        }
        Unit
    }

    @Test
    fun aBackupGetsWhatItLacksAndNoMoreThanAllowed() = runBlocking {
        val (main, backup) = listOf(Hub(), Hub())
        for (content in listOf("one", "two", "three")) {
            main.files[idOf(content)] = content
            backup.wanted[idOf(content)] = content.length.toLong()
        }
        val client = client(main.url, backup.url)
        assertFalse(client.bringFiles(main.url, backup.url, "me", "s", mostBytes = 8))
        assertTrue(backup.files.size < 3)
        backup.wanted[idOf("nobody has it")] = 1
        assertTrue(client.bringFiles(main.url, backup.url, "me", "s", mostBytes = 100))
        assertEquals(main.files.toMap(), backup.files.toMap())
    }

    @Test
    fun anEditKeepsTheFilesOfThePost() = runBlocking {
        val hub = Hub()
        hub.files[idOf("photo")] = "photo"
        val shown = SpaceMessageInfo(1, "s", "general", EVENT, "me", "Me", body = "Old", files = listOf(file("photo")))
        client(hub.url).editMessage(listOf(hub.url), "me", "s", "general", EVENT, "New", SpaceChannelPrivacyTier.MEMBERS_ONLY, shown)
        assertEquals("""[{"id":"${idOf("photo")}","size":5,"info":"about"}]""", Json.parseToJsonElement(hub.bodies.single()).jsonObject["files"].toString())
    }

    @Test
    fun whatOthersWroteAboutAFileIsCheckedBeforeItIsShown() {
        val (id, small, key) = listOf("a", "b", "c").map { it.repeat(64) }
        fun shown(info: String, vararg more: SpacePostFile) = (listOf(SpacePostFile(id, 9, info)) + more).attached("e", 5)
        assertNull(shown("{}"))
        assertNull(shown("no JSON"))
        assertNull(shown("""{"key":"../../x"}"""))
        assertNull(shown("""{"key":"$key","voice_ms":-1}"""))
        assertEquals(1500, shown("""{"key":"$key","voice_ms":1500,"later":true}""")?.voiceDurationMs)
        val photo = shown(SpaceFileInfo(key, "../\u202Egnp.exe", "image/png", 2048, preview = SpaceFileInfo.Preview(small, key)).encode())!!
        assertEquals("__gnp.exe" to "2 KB", photo.fileName to photo.fileSizeLabel)
        assertEquals("Photo", photo.attachmentLabel())
        val files = listOf(SpacePostFile(small, 3), SpacePostFile(id, 9, SpaceFileInfo(key, "a.png", "image/png", 9, preview = SpaceFileInfo.Preview(small, key)).encode()))
        assertEquals(small, files.previewOf(files.attached("e", 5)!!).fileObjectIdHex)
        assertEquals(id, files.drop(1).run { previewOf(attached("e", 5)!!) }.fileObjectIdHex, "a preview that isn't part of the post")
    }

    @Test
    fun aChannelIsNamedLikeAChat() {
        assertEquals(SpaceChat("sp-1", "general"), SpaceChat.of(SpaceChat("sp-1", "general").id))
        for (other in listOf("", "ab12", "space:", "space:a", "space:a:", "space:a:b:c")) assertNull(SpaceChat.of(other), other)
    }

    private companion object {
        val EVENT = "ab".repeat(16)
    }
}
