package chat.haydn.shared

import java.io.IOException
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
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SpaceFilesTest {
    private val servers = mutableListOf<ServerSocket>()

    @AfterTest
    fun close() = servers.forEach { it.close() }

    private fun client(vararg urls: String) = HttpSpaceClient("me", tokensByHub = ConcurrentHashMap(urls.associate { "$it|me" to ("token" to Long.MAX_VALUE) }))

    /** Keeps files by their name and part, like a hub. */
    private inner class Hub(var isFull: Boolean = false) {
        val files = ConcurrentHashMap<String, String>()
        val parts = ConcurrentHashMap<String, String>()
        /** Named by posts here. */
        val wanted = ConcurrentHashMap<String, Long>()
        /** Deleted, or without room for it here. */
        val gone = ConcurrentHashMap.newKeySet<String>()
        var noRoom = 0
        /** What it says is missing, if it lies. */
        var lie: (() -> String)? = null
        val ended = ConcurrentLinkedQueue<String>()
        val asked = ConcurrentLinkedQueue<String>()
        val bodies = ConcurrentLinkedQueue<String>()
        val url = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            val (id, part) = path.substringBefore("?").substringAfterLast("/files/").split("/").let { it[0] to it.getOrNull(1)?.toIntOrNull() }
            asked += "$method ${path.substringAfterLast("/channels/general/")}"
            when {
                path.endsWith("/desk") -> socket.reply("200 OK", """{"invites":[{"code":"of${files.size}","ends_ms":5,"by":"me"}]}""".toByteArray())
                path.endsWith("/end") -> socket.reply("204 No Content").also { ended += path.substringAfter("/invites/") }
                lie != null && path.endsWith("/files/missing") -> socket.reply("200 OK", """{"files":[${lie!!()}],"no_room":0}""".toByteArray())
                path.endsWith("/files/missing") -> socket.reply("200 OK", (wanted - files.keys).entries.take(100)
                    .joinToString(",", """{"files":[""", """],"no_room":$noRoom}""") { """{"channel_id":"general","id":"${it.key}","size":${it.value}}""" }.toByteArray())
                id in gone -> socket.reply("410 Gone")
                method == "PUT" -> if (isFull) socket.reply("507 Insufficient Storage") else {
                    val count = FilePieces.partsIn(path.substringAfter("?size=").toLong())
                    if (part == 0 || parts.containsKey("$id/0")) parts["$id/$part"] = body
                    val missing = (0 until count).filterNot { parts.containsKey("$id/$it") }
                    if (missing.isEmpty()) files[id] = (0 until count).joinToString("") { parts.getValue("$id/$it") }
                    socket.reply("201 Created", """{"missing":$missing}""".toByteArray())
                }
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
        listOf(hub.url), "s", "general", EVENT, "", SpaceChannelPrivacyTier.MEMBERS_ONLY, files = contents.map(::file),
        partOf = { wanted, part -> partOf(contents.first { idOf(it) == wanted.id }, part).takeUnless { lost } },
    )

    private fun partOf(content: String, part: Int): ByteArray = content.encodeToByteArray().let { all ->
        fun start(n: Int) = if (n == 0) 0 else FilePieces.FIRST_PART + (n - 1) * FilePieces.PART
        all.copyOfRange(start(part), minOf(start(part + 1), all.size))
    }

    @Test
    fun aFileIsSentOnceAndOnlyIfTheHubLacksIt() = runBlocking {
        val hub = Hub()
        post(hub, "photo", "preview")
        assertEquals(listOf("POST events", "PUT files/${idOf("photo")}/0?size=5", "PUT files/${idOf("preview")}/0?size=7", "POST events"), hub.asked.toList())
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
    fun anUploadGoesOnWithThePartsThatAreMissing() = runBlocking {
        val hub = Hub()
        // Four parts.
        val video = "v".repeat(FilePieces.FIRST_PART + 2 * FilePieces.PART + 10)
        for (part in listOf(0, 2)) hub.parts["${idOf(video)}/$part"] = partOf(video, part).decodeToString()
        post(hub, video)
        assertEquals(listOf(0, 1, 3), hub.asked.filter { it.startsWith("PUT") }.map { it.substringBefore("?").substringAfterLast("/").toInt() })
        assertEquals(video, hub.files[idOf(video)])
    }

    private suspend fun HttpSpaceClient.first(hubs: List<String>, content: String) =
        filePart(hubs, "s", "general", idOf(content), 0) { it.decodeToString() == content }

    @Test
    fun aFileComesFromWhicheverHubHasIt() = runBlocking {
        val (first, second, third) = listOf(Hub(), Hub(), Hub())
        first.files[idOf("photo")] = "something else"
        third.files[idOf("photo")] = "photo"
        val hubs = listOf(first.url, second.url, third.url)
        assertEquals("photo", client(*hubs.toTypedArray()).first(hubs, "photo")?.decodeToString())
        assertNull(client(*hubs.toTypedArray()).first(hubs, "other"), "one of them can still get it")
        first.gone += idOf("photo")
        assertEquals("photo", client(*hubs.toTypedArray()).first(hubs, "photo")?.decodeToString(), "another one still has it")
        second.gone += idOf("other")
        assertEquals(410, assertFailsWith<SpaceHttpStatusException> { client(*hubs.toTypedArray()).first(hubs, "other") }.statusCode)
        assertFailsWith<Exception>("one that doesn't answer may have it") {
            client(second.url).first(listOf(second.url, "http://127.0.0.1:1"), "other")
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
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = false), client.bringFiles(main.url, backup.url, "s", mostBytes = 8))
        assertTrue(backup.files.size < 3)
        backup.wanted[idOf("nobody has it")] = 1
        // Neither a deleted file nor one without room there holds up the others.
        listOf("no room", "deleted").forEach { backup.wanted[idOf(it)] = 7 }
        main.files[idOf("no room")] = "no room"
        backup.gone += idOf("no room")
        main.gone += idOf("deleted")
        backup.noRoom = 1
        assertEquals(BroughtFiles(isAll = true, hadNoRoom = true), client.bringFiles(main.url, backup.url, "s", mostBytes = 100))
        assertEquals(main.files - idOf("no room"), backup.files.toMap())
        assertTrue(main.files.containsKey(idOf("no room")), "the main hub keeps it")
    }

    @Test
    fun aHubThatAsksForFilesWithoutEndIsLeftAlone() = runBlocking {
        val (main, bad) = listOf(Hub(), Hub())
        main.files[idOf("photo")] = "photo"
        val client = client(main.url, bad.url)
        // Each of them would make room for more.
        bad.lie = { """{"channel_id":"general","id":"${idOf("photo")}","size":-5000000}""" }
        assertFailsWith<IOException> { withTimeout(20_000) { client.bringFiles(main.url, bad.url, "s", mostBytes = 100) } }
        assertTrue(bad.files.isEmpty())
        var asked = 0
        bad.lie = { """{"channel_id":"general","id":"${idOf("${asked++}")}","size":1}""" }
        val brought = withTimeout(20_000) { client.bringFiles(main.url, bad.url, "s", mostBytes = 100) }
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = false), brought)
        assertEquals(200, asked, "bounded by the 200-page limit")
        assertEquals(200, main.asked.size, "the main hub is asked once for each file")
        assertTrue(bad.files.isEmpty())
    }

    @Test
    fun manyFilesTakeSeveralRunsAndAFullHubIsStillNoticed() = runBlocking {
        val (main, backup) = listOf(Hub(), Hub())
        for (content in List(250) { "file $it" }) {
            main.files[idOf(content)] = content
            backup.wanted[idOf(content)] = content.length.toLong()
        }
        backup.noRoom = 1
        val client = client(main.url, backup.url)
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = true), client.bringFiles(main.url, backup.url, "s", mostBytes = 10_000))
        assertEquals(200, backup.files.size)
        assertEquals(BroughtFiles(isAll = true, hadNoRoom = true), client.bringFiles(main.url, backup.url, "s", mostBytes = 10_000))
        assertEquals(main.files.toMap(), backup.files.toMap())
    }

    @Test
    fun invitesEndOnEveryHub() = runBlocking {
        val (main, backup) = listOf(Hub(), Hub())
        backup.files["f"] = "another number of files, so another invite"
        client(main.url, backup.url).endAllInvites(listOf(main.url, backup.url), "s")
        assertEquals(listOf("of0/end"), main.ended.toList())
        assertEquals(listOf("of1/end"), backup.ended.toList())
        assertFailsWith<Exception>("the user has to know") { client(main.url).endAllInvites(listOf("http://127.0.0.1:1", main.url), "s") }
        assertEquals(2, main.ended.size, "the others end theirs all the same")
    }

    @Test
    fun anEditKeepsTheFilesOfThePost() = runBlocking {
        val hub = Hub()
        hub.files[idOf("photo")] = "photo"
        val shown = SpaceMessageInfo(1, "s", "general", EVENT, "me", "Me", body = "Old", files = listOf(file("photo")))
        client(hub.url).editMessage(listOf(hub.url), "s", "general", EVENT, "New", SpaceChannelPrivacyTier.MEMBERS_ONLY, shown)
        assertEquals("""[{"id":"${idOf("photo")}","size":5,"info":"about"}]""", Json.parseToJsonElement(hub.bodies.single()).jsonObject["files"].toString())
    }

    @Test
    fun whatOthersWroteAboutAFileIsCheckedBeforeItIsShown() {
        val (id, key) = listOf("a", "c").map { it.repeat(64) }
        fun shown(info: String, size: Long = FilePieces.SLOT.toLong()) = listOf(SpacePostFile(id, size, info)).attached("e", 5)
        assertNull(shown("{}"))
        assertNull(shown("no JSON"))
        assertNull(shown("""{"key":"../../x"}"""))
        assertNull(shown("""{"key":"$key","bytes":9,"voice_ms":-1}"""))
        assertEquals(1500, shown("""{"key":"$key","bytes":9,"voice_ms":1500,"later":true}""")?.voiceDurationMs)
        val photo = shown(SpaceFileInfo(key, "../\u202Egnp.exe", "image/png", 2048, width = 40, height = 30).encode())!!
        assertEquals("__gnp.exe" to "2 KB", photo.fileName to photo.fileSizeLabel)
        assertEquals("Photo", photo.attachmentLabel())
        assertEquals(ChatFile(id, key, listHash = id, sizeBytes = 2048, width = 40, height = 30), photo.file)
        // What it says has to fit what the hub has.
        for (bytes in listOf(-1L, 0L, 100_000L, 30_000_000L)) assertNull(shown("""{"key":"$key","bytes":$bytes}"""), "$bytes")
        assertNull(shown("""{"key":"$key","bytes":9}""", size = 9))
    }

    @Test
    fun aChannelIsNamedLikeAChat() {
        assertEquals(SpaceChat("sp-1", "general"), SpaceChat.of(SpaceChat("sp-1", "general").id))
        for (other in listOf("", "ab12", "space:", "space:a", "space:a:", "space:a:b:c")) assertNull(SpaceChat.of(other), other)
    }

    @Test
    fun bringFilesPagesPastUnobtainableFilesAndNeverReportsIsAllWhileMoreRemains() = runBlocking {
        val (main, backup) = listOf(Hub(), Hub())
        val unobtainable = List(100) { idOf("gone-$it") }
        val olderId = idOf("older-real")
        main.files[olderId] = "older"
        val pathsAsked = ConcurrentLinkedQueue<String>()
        var mode = "paged"
        var endlessCount = 0
        val pagingBackup = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            pathsAsked += "$method $path"
            when {
                path.contains("/files/missing") -> {
                    val after = if ("after=" in path) path.substringAfter("after=").substringBefore("&") else null
                    val bodyJson = when {
                        mode == "missing_cursor" -> """{"files":[],"no_room":0,"more":1}"""
                        mode == "oversized_cursor" -> """{"files":[],"no_room":0,"more":1,"next":"${"x".repeat(257)}"}"""
                        mode == "cyclic_cursor" -> """{"files":[],"no_room":0,"more":1,"next":"loop"}"""
                        mode == "endless_fresh_cursors" -> {
                            endlessCount++
                            """{"files":[],"no_room":0,"more":1,"next":"fresh-$endlessCount"}"""
                        }
                        after == null -> {
                            val list = unobtainable.joinToString(",") { """{"channel_id":"general","id":"$it","size":1}""" }
                            """{"files":[$list],"no_room":0,"more":1,"next":"p2"}"""
                        }
                        after == "p2" -> {
                            if (backup.files.containsKey(olderId)) """{"files":[],"no_room":0,"more":0}"""
                            else """{"files":[{"channel_id":"general","id":"$olderId","size":5}],"no_room":0,"more":0}"""
                        }
                        else -> """{"files":[],"no_room":0,"more":0}"""
                    }
                    socket.reply("200 OK", bodyJson.toByteArray())
                }
                method == "PUT" -> {
                    val id = path.substringBefore("?").substringAfterLast("/files/").substringBefore("/")
                    if (id == olderId) {
                        backup.files[id] = body
                        socket.reply("201 Created", """{"missing":[]}""".toByteArray())
                    } else {
                        socket.reply("410 Gone")
                    }
                }
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val client = client(main.url, pagingBackup.url)
        assertEquals(BroughtFiles(isAll = true, hadNoRoom = false), withTimeout(20_000) {
            client.bringFiles(main.url, pagingBackup.url, "s", mostBytes = 100)
        })
        assertEquals("older", backup.files[olderId])
        assertTrue(pathsAsked.any { "after=p2" in it })

        mode = "missing_cursor"
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = false), withTimeout(20_000) {
            client.bringFiles(main.url, pagingBackup.url, "s", mostBytes = 100)
        })
        mode = "oversized_cursor"
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = false), withTimeout(20_000) {
            client.bringFiles(main.url, pagingBackup.url, "s", mostBytes = 100)
        })
        mode = "cyclic_cursor"
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = false), withTimeout(20_000) {
            client.bringFiles(main.url, pagingBackup.url, "s", mostBytes = 100)
        })
        mode = "endless_fresh_cursors"
        endlessCount = 0
        assertEquals(BroughtFiles(isAll = false, hadNoRoom = false), withTimeout(20_000) {
            client.bringFiles(main.url, pagingBackup.url, "s", mostBytes = 100)
        })
        assertEquals(200, endlessCount)
    }

    @Test
    fun bringFilesCopiesOlderFileAfter250UnobtainableFiles() = runBlocking {
        val (main, backup) = listOf(Hub(), Hub())
        val unobtainable = List(250) { idOf("gone-many-$it") }
        val olderId = idOf("older-after-250")
        main.files[olderId] = "older"
        val pagingBackup = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            when {
                path.contains("/files/missing") -> {
                    val after = if ("after=" in path) path.substringAfter("after=").substringBefore("&") else null
                    val bodyJson = when (after) {
                        null -> {
                            val list = unobtainable.subList(0, 100).joinToString(",") { """{"channel_id":"general","id":"$it","size":1}""" }
                            """{"files":[$list],"no_room":0,"more":1,"next":"p2"}"""
                        }
                        "p2" -> {
                            val list = unobtainable.subList(100, 200).joinToString(",") { """{"channel_id":"general","id":"$it","size":1}""" }
                            """{"files":[$list],"no_room":0,"more":1,"next":"p3"}"""
                        }
                        "p3" -> {
                            val list = unobtainable.subList(200, 250).joinToString(",") { """{"channel_id":"general","id":"$it","size":1}""" }
                            """{"files":[$list],"no_room":0,"more":1,"next":"p4"}"""
                        }
                        "p4" -> {
                            if (backup.files.containsKey(olderId)) """{"files":[],"no_room":0,"more":0}"""
                            else """{"files":[{"channel_id":"general","id":"$olderId","size":5}],"no_room":0,"more":0}"""
                        }
                        else -> """{"files":[],"no_room":0,"more":0}"""
                    }
                    socket.reply("200 OK", bodyJson.toByteArray())
                }
                method == "PUT" -> {
                    val id = path.substringBefore("?").substringAfterLast("/files/").substringBefore("/")
                    if (id == olderId) {
                        backup.files[id] = body
                        socket.reply("201 Created", """{"missing":[]}""".toByteArray())
                    } else {
                        socket.reply("410 Gone")
                    }
                }
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val client = client(main.url, pagingBackup.url)
        assertEquals(BroughtFiles(isAll = true, hadNoRoom = false), withTimeout(20_000) {
            client.bringFiles(main.url, pagingBackup.url, "s", mostBytes = 100)
        })
        assertEquals("older", backup.files[olderId])
    }

    @Test
    fun clearOutReturnsFalseAndDoesNotEraseLeavingHubWhenHadNoRoom() = runBlocking {
        val erased = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var mainUrl: String
        lateinit var leavingUrl: String
        val main = localServer().onRequest { socket, head, _ ->
            val (method, path) = head.split(" ")
            val manifest = """{"space_id":"s","name":"Test","active_hubs":["$mainUrl"]}"""
            when {
                method == "GET" && "/replicate" in path ->
                    socket.reply("200 OK", """{"manifest":$manifest,"messages":{},"next_page":"","unreadable":[]}""".toByteArray())
                method == "POST" && "/replicate" in path ->
                    socket.reply("200 OK", """{"space_id":"s","name":"Test","active_hubs":["$mainUrl"],"left_out":0}""".toByteArray())
                path.contains("/files/missing") ->
                    socket.reply("200 OK", """{"files":[],"no_room":1,"more":0}""".toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val leaving = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            val manifest = """{"space_id":"s","name":"Test","active_hubs":["$mainUrl"]}"""
            when {
                method == "POST" && path.endsWith("/hubs") -> {
                    if (Json.parseToJsonElement(body).jsonObject["erase"]?.jsonPrimitive?.content == "true") {
                        erased.set(true)
                    }
                    socket.reply("200 OK", manifest.toByteArray())
                }
                method == "GET" && "/replicate" in path ->
                    socket.reply("200 OK", """{"manifest":$manifest,"messages":{},"next_page":"","unreadable":[]}""".toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        mainUrl = main.url
        leavingUrl = leaving.url
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("$mainUrl|me" to ("token" to Long.MAX_VALUE), "$leavingUrl|me" to ("token" to Long.MAX_VALUE))),
            proofSigner = { _, _, _, _ -> "proof" },
        )
        assertFalse(withTimeout(20_000) { client.clearOut(leavingUrl, mainUrl, "s", listOf(mainUrl), 0L) })
        assertFalse(erased.get(), "leaving hub copy must not be erased when main reported no_room")
    }

    @Test
    fun copyBetweenSendsSmallOwnerProofBeforeLargeFullCopyOn403() = runBlocking<Unit> {
        val me = "ab".repeat(32)
        val gotProof = java.util.concurrent.atomic.AtomicBoolean(false)
        val postSizes = ConcurrentLinkedQueue<Int>()
        val bigPad = "x".repeat(1_200_000)
        var mainUrl = ""
        var backupUrl = ""
        val main = localServer().onRequest { socket, head, _ ->
            val (method, path) = head.split(" ")
            when {
                method == "GET" && path == "/v1/spaces" ->
                    socket.reply("200 OK", """[{"space_id":"s","name":"Big","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"]}]""".toByteArray())
                method == "GET" && "/replicate" in path && "since_ms=${Long.MAX_VALUE}" in path -> {
                    val member = """{"account_id_hex":"$me","display_name":"Owner","role_ids":["member"],"joined_at_ms":1,"banned":false}"""
                    val body = """{"manifest":{"space_id":"s","name":"Big","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"]},"members":{"$me":$member},"channel_events":{},"changes":{},"origin":{"changes":[{"from":"${"cd".repeat(32)}","to":"$me"}]}}"""
                    socket.reply("200 OK", body.toByteArray())
                }
                method == "GET" && "/replicate" in path -> {
                    val body = """{"manifest":{"space_id":"s","name":"Big","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"]},"members":{},"channel_events":{"general":[{"body":"$bigPad"}]},"changes":{},"next_page":"","unreadable":[]}"""
                    socket.reply("200 OK", body.toByteArray())
                }
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val backup = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            when {
                method == "GET" && "/replicate" in path ->
                    if (!gotProof.get()) socket.reply("403 Forbidden")
                    else socket.reply("200 OK", """{"manifest":{"space_id":"s","name":"Big","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"]},"members":{},"channel_events":{},"changes":{},"next_page":"","unreadable":[]}""".toByteArray())
                method == "POST" && "/replicate" in path -> {
                    val bytes = body.toByteArray().size
                    postSizes += bytes
                    if (!gotProof.get()) {
                        if (bytes > 1024 * 1024) {
                            socket.reply("403 Forbidden")
                        } else {
                            gotProof.set(true)
                            socket.reply("200 OK", """{"space_id":"s","name":"Big","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"],"left_out":0}""".toByteArray())
                        }
                    } else {
                        socket.reply("200 OK", """{"space_id":"s","name":"Big","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"],"left_out":0}""".toByteArray())
                    }
                }
                path.contains("/files/missing") ->
                    socket.reply("200 OK", """{"files":[],"no_room":0,"more":0}""".toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        mainUrl = main.url
        backupUrl = backup.url
        val space = BetaSpace(
            manifest = SpaceManifestInfo(
                spaceId = "s",
                name = "Big",
                founderAccountHex = me,
                activeHubs = listOf(mainUrl, backupUrl),
            ),
            activeHubUrl = mainUrl,
            me = me,
        )
        val client = HttpSpaceClient(
            me = me,
            tokensByHub = ConcurrentHashMap(mapOf("$mainUrl|$me" to ("token" to Long.MAX_VALUE), "$backupUrl|$me" to ("token" to Long.MAX_VALUE))),
            proofSigner = { _, _, _, _ -> "proof" },
        )
        val copied = withTimeout(20_000) {
            client.copyBetween(space, mainUrl, beforeFilling = {})
        }
        assertEquals(1, copied)
        assertTrue(gotProof.get(), "backup must receive small ownerProof before large full copy")
        val sizes = postSizes.toList()
        assertTrue(sizes.size >= 2 && sizes[0] < 1024 * 1024 && sizes[1] > 1024 * 1024, "expected small proof then >1 MiB copy, got $sizes")
    }

    @Test
    fun copyBetweenDoesNotSendOwnerProofTo404WipedHubWithSavedCursor() = runBlocking<Unit> {
        val me = "ab".repeat(32)
        val gotProof = java.util.concurrent.atomic.AtomicBoolean(false)
        val askedSince = ConcurrentLinkedQueue<Long>()
        var mainUrl = ""
        var backupUrl = ""
        val main = localServer().onRequest { socket, head, _ ->
            val (method, path) = head.split(" ")
            when {
                method == "GET" && path == "/v1/spaces" ->
                    socket.reply("200 OK", """[{"space_id":"s","name":"Wiped","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"]}]""".toByteArray())
                method == "GET" && "/replicate" in path -> {
                    val since = path.substringAfter("since_ms=").substringBefore("&").toLongOrNull() ?: 0L
                    askedSince += since
                    val body = """{"manifest":{"space_id":"s","name":"Wiped","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"]},"members":{},"channel_events":{},"changes":{},"next_page":"","unreadable":[]}"""
                    socket.reply("200 OK", body.toByteArray())
                }
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val backup = localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            when {
                method == "GET" && path == "/v1/spaces" ->
                    socket.reply("200 OK", "[]".toByteArray())
                method == "GET" && "/replicate" in path ->
                    socket.reply("404 Not Found")
                method == "POST" && "/replicate" in path -> {
                    if ("since_ms\":${Long.MAX_VALUE}" in body) gotProof.set(true)
                    socket.reply("200 OK", """{"space_id":"s","name":"Wiped","founder_account_hex":"$me","active_hubs":["$mainUrl","$backupUrl"],"left_out":0}""".toByteArray())
                }
                path.contains("/files/missing") ->
                    socket.reply("200 OK", """{"files":[],"no_room":0,"more":0}""".toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        mainUrl = main.url
        backupUrl = backup.url
        val space = BetaSpace(
            manifest = SpaceManifestInfo(
                spaceId = "s",
                name = "Wiped",
                founderAccountHex = me,
                activeHubs = listOf(mainUrl, backupUrl),
            ),
            activeHubUrl = mainUrl,
            me = me,
        )
        val client = HttpSpaceClient(
            me = me,
            tokensByHub = ConcurrentHashMap(mapOf("$mainUrl|$me" to ("token" to Long.MAX_VALUE), "$backupUrl|$me" to ("token" to Long.MAX_VALUE))),
            proofSigner = { _, _, _, _ -> "proof" },
        )
        val staleCursor = CopyCursor(sinceMs = 123_456L, page = "old-page", startedAtMs = 123_456L)
        withTimeout(20_000) {
            client.copyBetween(space, mainUrl, getCursor = { _, _ -> staleCursor }, beforeFilling = {})
        }
        assertFalse(gotProof.get(), "404 wiped hub must NOT receive ownerProof before full copy")
        assertTrue(askedSince.any { it == 0L }, "wiped hub must be filled from sinceMs = 0, saw $askedSince")
    }

    @Test
    fun bringPostsToReturnsFalseWhenOwnPostFileIsGoneWith410() = runBlocking<Unit> {
        val now = 10_000L
        val fileId = idOf("expired-attachment")
        val ownPostJson = """{"seq":1,"space_id":"s","channel_id":"general","event_id":"$EVENT","author_account_hex":"me","author_name":"Me","created_at_ms":${now - 1_000L},"body":"with photo","files":[{"id":"$fileId","size":100}]}"""
        val backup = localServer().onRequest { socket, head, _ ->
            val (method, path) = head.split(" ")
            when {
                method == "POST" && path == "/v1/digests" ->
                    socket.reply("200 OK", """[{"space_id":"s","channel_id":"general","latest_seq":1,"unread_count":0,"latest_at_ms":${now - 1_000L}}]""".toByteArray())
                method == "GET" && "/events?" in path ->
                    socket.reply("200 OK", """{"events":[$ownPostJson],"changes":[],"changes_until":0,"latest_change":0,"latest_seq":1}""".toByteArray())
                method == "GET" && "/files/$fileId/" in path ->
                    socket.reply("410 Gone")
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val main = localServer().onRequest { socket, head, _ ->
            val (method, path) = head.split(" ")
            when {
                method == "GET" && "/events?" in path ->
                    socket.reply("200 OK", """{"events":[],"changes":[],"changes_until":0,"latest_change":0,"latest_seq":0}""".toByteArray())
                method == "POST" && path.endsWith("/events") ->
                    socket.reply("424 Failed Dependency")
                method == "PUT" && "/files/$fileId" in path ->
                    socket.reply("201 Created", """{"missing":[0]}""".toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val space = BetaSpace(
            manifest = SpaceManifestInfo(
                spaceId = "s",
                name = "Test",
                activeHubs = listOf(main.url, backup.url),
                channels = listOf(SpaceChannelInfo(channelId = "general", name = "general")),
            ),
            activeHubUrl = backup.url,
            leftMainAtMs = now - 5_000L,
        )
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("${main.url}|me" to ("token" to Long.MAX_VALUE), "${backup.url}|me" to ("token" to Long.MAX_VALUE))),
            proofSigner = { _, _, _, _ -> "proof" },
        )
        assertEquals(false, withTimeout(20_000) { client.bringPostsTo(main.url, space, now) })
    }

    private companion object {
        val EVENT = "ab".repeat(16)
    }
}
