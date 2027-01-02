package chat.haydn.shared

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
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
        /** Nobody brought the Space here yet. */
        @Volatile var isNew = false
        /** Where its own copy says that the Space is, if that matters. */
        @Volatile var listed: List<String>? = null
        @Volatile var refusesCopies = false
        /** Whether it was asked to give nobody rights, for each copy with settings. */
        val careful = ConcurrentLinkedQueue<Boolean>()
        /** Its posts name a file that it doesn't have. No hub here can give one. */
        @Volatile var lacksFile = false
        @Volatile var noRoom = 0
        /** Gives each message in a part of its own, the newest first. */
        @Volatile var inParts = false
        /** So many parts, then it doesn't answer. */
        @Volatile var takes = Int.MAX_VALUE
        val url = localServer().onRequest(::answer).also { servers += it }.url

        private fun answer(socket: Socket, head: String, body: String) {
            val (method, path) = head.split(" ")
            if ("messages_only=false" in path) careful += "no_new_rights=true" in path
            val answer = when {
                path == "/v1/spaces" -> if (isNew) "[]" else "[${Json.encodeToString(space.copy(activeHubs = listed.orEmpty()))}]"
                path.endsWith("/hubs") && listed != null -> {
                    val request = parsed(body)
                    val leaving = request["leaving"]?.jsonPrimitive?.content
                    if (leaving != null && leaving !in listed!!) return socket.reply("400 Bad Request")
                    if (request.getValue("erase").jsonPrimitive.boolean) erased = true
                    if (leaving == null) listed = request.getValue("active_hubs").jsonArray.map { it.jsonPrimitive.content }
                    manifest
                }
                path.endsWith("/files/missing") -> """{"files":[${if (lacksFile) """{"channel_id":"general","id":"${"a".repeat(64)}","size":1}""" else ""}],"no_room":$noRoom}"""
                "/files/" in path -> return socket.reply("503 Service Unavailable")
                refusesCopies && method == "POST" -> return socket.reply("409 Conflict")
                method == "GET" -> copy(path.substringAfter("since_ms=").substringBefore("&").toLong(), path.substringAfter("page=").toIntOrNull() ?: 0)
                path.endsWith("/hubs") -> manifest.also { if (parsed(body).getValue("erase").jsonPrimitive.boolean) erased = true }
                else -> take(parsed(body))
            }
            socket.reply(if (answer == null) "404 Not Found" else "200 OK", answer.orEmpty().toByteArray())
        }

        private fun copy(sinceMs: Long, part: Int): String? {
            if (lacksMessages && sinceMs > 0) return null
            val all = messages.filterValues { it >= sinceMs }
            val parts = if (inParts) all.entries.sortedByDescending { it.value }.map { mapOf(it.toPair()) } else listOf(all)
            return buildJsonObject {
                if (part < parts.lastIndex) put("next_page", "${part + 1}")
                put("manifest", parsed(manifest))
                put("since_ms", sinceMs)
                putJsonObject("channel_events") {
                    putMessages("general", if (damaged) emptyMap() else parts.getOrNull(part).orEmpty())
                    putMessages("deleted", List(ofDeletedChannel) { "gone$it" to 0L }.toMap())
                }
                if (damaged) putJsonArray("unreadable") { add("general") }
            }.toString()
        }

        private fun JsonObjectBuilder.putMessages(channel: String, messages: Map<String, Long>) = putJsonArray(channel) {
            for ((id, at) in messages) add(buildJsonObject { put("event_id", id); put("created_at_ms", at) })
        }

        private fun take(copy: JsonObject): String? {
            isNew = false
            if (takes-- <= 0 || lacksMessages && copy.getValue("since_ms").jsonPrimitive.long > 0) return null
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

    private fun client(vararg hubs: Hub, me: String = "me") = HttpSpaceClient(
        me = me,
        proofSigner = { _, _, _, _ -> "proof" },
        tokensByHub = ConcurrentHashMap(hubs.flatMap { hub -> listOf("me", "bob").map { "${hub.url}|$it" to ("token" to Long.MAX_VALUE) } }.toMap()),
    )

    @Test
    fun aHubOnlyDeletesItsCopyOnceTheOthersHaveEverything() = runBlocking {
        val hour = SpaceCopy.OVERLAP_MS
        val (main, leaving) = Hub() to Hub("old" to hour, "new" to 9 * hour)
        leaving.ofDeletedChannel = 2
        val client = client(main, leaving)
        suspend fun clearOut(sinceMs: Long) = client.clearOut(leaving.url, main.url, "s", listOf(main.url), sinceMs)

        // Also without new messages the older ones may only be here.
        main.damaged = true
        assertFalse(clearOut(5 * hour))
        assertFalse(clearOut(10 * hour))
        assertFalse(leaving.erased)

        // Repaired, but from a backup.
        main.damaged = false
        main.lacksMessages = true
        // The photos in the posts are still missing.
        main.lacksFile = true
        assertFailsWith<SpaceHttpStatusException> { clearOut(5 * hour) }
        assertFalse(leaving.erased)
        main.lacksFile = false
        assertTrue(clearOut(5 * hour))
        assertTrue(leaving.erased)
        assertEquals(setOf("old", "new"), main.messages.keys.toSet())
    }

    @Test
    fun aHubThatGotOnlyAPartOfASpaceGetsTheRestBeforeTheOtherOneDeletesIt() = runBlocking {
        val hour = SpaceCopy.OVERLAP_MS
        val (leaving, restored) = Hub("old" to hour, "new" to 9 * hour) to Hub()
        val client = client(leaving, restored)
        var here = BetaSpace(
            space.copy(activeHubs = listOf(leaving.url, restored.url)), hubsCopiedAtMs = 9 * hour, hubsCopiedByOwner = true, me = "me",
            leavingHubs = mapOf("https://earlier.example" to 5 * hour),
        )
        restored.lacksMessages = true
        restored.takes = 1
        leaving.inParts = true
        assertEquals(0, client.copyBetween(here, leaving.url) { here = here.withNothingCopied() })
        assertEquals(setOf("new"), restored.messages.keys.toSet())
        assertEquals(listOf(0L, 0L), here.leavingHubs.values + here.notCopiedSinceMs())

        restored.takes = Int.MAX_VALUE
        assertTrue(client.clearOut(leaving.url, restored.url, "s", listOf(restored.url), here.notCopiedSinceMs()))
        assertTrue(leaving.erased)
        assertEquals(setOf("old", "new"), restored.messages.keys.toSet())
    }

    @Test
    fun aNewHubIsNotedBeforeItGetsACopyAndCanDeleteItAgain() = runBlocking {
        val (main, new) = Hub("a" to SpaceCopy.OVERLAP_MS) to Hub()
        new.isNew = true
        val client = client(main, new)
        var noted = 0
        suspend fun give() = client.copyToNew(main.url, new.url, "s") {
            assertTrue(new.messages.isEmpty())
            noted++
        }
        assertEquals(true, give())
        assertEquals(setOf("a"), new.messages.keys.toSet())

        // The main hub refused the new list, so the copy says that the Space is only there. Until every hub has said so, it
        // may also have accepted it.
        new.listed = listOf(main.url)
        assertTrue(runCatching { client.clearOut(new.url, main.url, "s", listOf(main.url), 0L, isSettled = false) }.isFailure)
        assertEquals(listOf(main.url), new.listed)
        assertTrue(client.clearOut(new.url, main.url, "s", listOf(main.url), 0L))
        assertTrue(new.erased)

        // It takes the Space again, but not before it is in the list.
        new.listed = listOf(main.url)
        new.refusesCopies = true
        assertEquals(null, give())
        new.listed = listOf(main.url, new.url)
        assertTrue(runCatching { give() }.isFailure)
        assertEquals(1, noted, "a Space that was there already may be the same one under another address")
    }

    @Test
    fun joiningOnlyAllowsTheHubsOfTheInvite() {
        val listed = space.copy(activeHubs = listOf("https://a.example", "https://b.example", "https://spy.example"))
        fun joined(held: BetaSpace?) =
            JoinedSpace("bob", "Bob", held, listOf("https://a.example", "https://b.example"), "https://a.example", listed, "general", null).space(held)
        val new = joined(null).followingOwner(null) { false }
        assertEquals(listOf("https://a.example", "https://b.example"), new.hubs)
        assertEquals(listOf("https://spy.example"), new.offeredHubs)
        val agreed = new.copy(agreedHubs = listed.activeHubs)
        assertEquals(listed.activeHubs, joined(agreed).followingOwner(agreed) { false }.hubs)
    }

    @Test
    fun whoeverJoinsOnTheBackupHubAlsoJoinsOnTheMainOneOnceItIsBack() {
        val hubs = listOf("https://main.example", "https://backup.example")
        val manifest = space.copy(activeHubs = hubs, inviteCode = "code")
        fun joinedOn(hub: String, agreed: List<String>) = BetaSpace(manifest, activeHubUrl = hub, agreedHubs = agreed).joinedOn(hub).joinMainWith
        assertEquals("code", joinedOn(hubs[1], hubs))
        assertEquals("", joinedOn(hubs[0], hubs))
        // The main hub wasn't in the link, so it doesn't hear of this phone.
        assertEquals("", joinedOn(hubs[1], hubs.drop(1)))
    }

    @Test
    fun aHubIsNotedBeforeItLetsSomebodyIn() = runBlocking {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        var known = false
        // Its answer gets lost.
        val hub = localServer().onRequest { socket, _, _ -> known = asked.isNotEmpty(); socket.close() }.also { servers += it }
        val client = HttpSpaceClient("bob", tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|bob" to ("token" to Long.MAX_VALUE))))
        assertTrue(runCatching { client.joinSpace(listOf(hub.url), "s", "code", "Bob") { asked += it } }.isFailure)
        assertTrue(known)
    }

    @Test
    fun aHubThatMissedTheNewOwnerLearnsItFromThePhone() = runBlocking {
        fun member(id: String) = """"$id":{"account_id_hex":"$id","display_name":"$id","role_ids":["member"],"joined_at_ms":1,"banned":false}"""
        fun copyWith(changes: String) = """{"manifest":$manifest,"members":{${member("me")},${member("bob")}},""" +
            """"channel_events":{"general":[{}]},"changes":{},"origin":{"creator":"bob","salt":"s","changes":$changes},"statements":[{"of":"bob"}],"next_page":"more"}"""
        var copy = copyWith("""[{"proof":"by bob"}]""")
        val knowing = localServer().onRequest { socket, _, _ -> socket.reply("200 OK", copy.toByteArray()) }.also { servers += it }
        var told: JsonObject? = null
        val stale = localServer().onRequest { socket, head, body ->
            if ("/replicate" in head) {
                told = parsed(body)
                socket.reply("200 OK", manifest.toByteArray())
            } else socket.reply(if (told == null) "403 Forbidden" else "204 No Content")
        }.also { servers += it }
        val client = HttpSpaceClient(
            me = "me",
            proofSigner = { _, _, _, _ -> "proof" },
            tokensByHub = ConcurrentHashMap(listOf(knowing, stale).associate { "${it.url}|me" to ("token" to Long.MAX_VALUE) }),
        )
        // Also when it is taken off the Space.
        runCatching { client.clearOut(stale.url, knowing.url, "s", listOf(knowing.url), 0L) }
        assertTrue(told != null)
        told = null
        val proof = client.ownerProof(knowing.url, "s")!!
        copy = copyWith("[]")
        assertEquals("", client.ownerProof(knowing.url, "s"), "every hub knows who made it")
        // It deletes the Space, so from now on only this phone knows.
        knowing.close()
        assertEquals(403, client.deleteSpaceOn(stale.url, "s", ""))
        assertEquals(204, client.deleteSpaceOn(stale.url, "s", proof))
        val sent = told!!
        assertEquals(setOf("me"), sent.getValue("members").jsonObject.keys)
        assertEquals(0, sent.getValue("channel_events").jsonObject.size)
        assertEquals(parsed(copyWith("""[{"proof":"by bob"}]""")).let { it["origin"] to it["statements"] }, sent["origin"] to sent["statements"])
        val me = SpaceMemberInfo("me", "me", listOf("member"))
        assertEquals(memberLeafHash(me).toHexLower(), sent.getValue("manifest").jsonObject.getValue("membership_root_hex").jsonPrimitive.content)
    }

    @Test
    fun aMemberStaysOnTheBackupHubUntilTheMainOneHasItsPosts() = runBlocking {
        val now = 1_000_000_000_000L
        fun post(id: String, by: String, seq: Long, body: String = id) =
            SpaceMessageInfo(seq, "s", "general", id, by, by, createdAtMs = now - 1_000 + seq, body = body, privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY)
        class Posts(vararg posts: SpaceMessageInfo) {
            val posts = java.util.concurrent.CopyOnWriteArrayList(posts.toList())
            var closed = false
            var down = false
            var slow = ""
            var readOnly = false
            val url = localServer().onRequest { socket, head, body ->
                when {
                    closed -> socket.reply("403 Forbidden")
                    down -> socket.reply("503 Service Unavailable")
                    readOnly && head.startsWith("POST") && "/digests" !in head -> socket.reply("403 Forbidden")
                    slow.isNotEmpty() && head.startsWith("POST") && slow in head -> socket.reply("429 Too Many Requests")
                    "/digests" in head -> socket.reply("200 OK", Json.encodeToString(listOf("general", "other").filter { "\"$it\"" in body }.map { SpaceDigestInfo("s", it, 9, 9, latestAtMs = now) }).toByteArray())
                    head.startsWith("GET") -> {
                        val before = head.substringAfter("before=").substringBefore("&").toLong()
                        val page = this.posts.filter { it.seq < before }.takeLast(200)
                        socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(page, emptyList(), 0, 0, latestSeq = 9)).toByteArray())
                    }
                    else -> {
                        val sent = parsed(body)
                        val new = post(sent.getValue("client_event_id").jsonPrimitive.content, "bob", 9, sent.getValue("body").jsonPrimitive.content)
                        this.posts += new
                        socket.reply("200 OK", Json.encodeToString(new).toByteArray())
                    }
                }
            }.also { servers += it }.url
        }
        val before = post("before", "me", 1)
        val main = Posts(before)
        val backup = Posts(before, post("bobs", "bob", 2, "Mine"), post("hers", "ann", 3), post("gone", "ann", 4).copy(deleted = true))
        val tokens = ConcurrentHashMap(listOf(main, backup).associate { "${it.url}|bob" to ("token" to Long.MAX_VALUE) })
        val client = HttpSpaceClient("bob", tokensByHub = tokens)
        val channels = listOf(SpaceChannelInfo("general", "General", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY))
        fun hashesOf(vararg posts: SpaceMessageInfo) = posts.associate { it.eventId to awayPostHash("general", it.body, it.replyToEventId) }
        val baseHashes = hashesOf(
            post("bobs", "bob", 2, "Mine"),
            post("own", "bob", 1),
            post("on the earlier one", "bob", 1),
            post("old own", "bob", 2),
        )
        val away = BetaSpace(space.copy(channels = channels, activeHubs = listOf(main.url, backup.url)), activeHubUrl = backup.url, sentAwayHashes = baseHashes)
        suspend fun mayGoBack(from: BetaSpace = away) = client.bringPostsTo(main.url, from, now) == true

        // Nobody has brought Ann's post yet. Bob's own one goes there from his phone, once.
        assertFalse(mayGoBack())
        assertFalse(mayGoBack())
        assertEquals(listOf("before" to "before", "bobs" to "Mine"), main.posts.map { it.eventId to it.body })
        main.posts += post("hers", "ann", 10)
        assertTrue(mayGoBack())

        // The main hub was restored without the channel's posts. Its numbers start higher then, and somebody has posted since.
        main.posts.clear()
        main.posts += post("later", "ann", 500)
        assertFalse(mayGoBack())
        assertEquals(setOf("later", "bobs"), main.posts.map { it.eventId }.toSet())

        // Nothing to wait for in a channel that this account can't read there any more.
        main.posts.clear()
        assertFalse(mayGoBack())
        main.closed = true
        assertTrue(mayGoBack())
        main.closed = false

        // The only copy may be on a backup hub that fails for a moment.
        backup.down = true
        assertFalse(mayGoBack())
        backup.down = false

        // Several pages, the newest of which somebody else's phone has brought in part. Must arrive oldest-first.
        val (bobs, anns) = List(450) { post("bob$it", "bob", 1L + it) } to List(50) { post("ann$it", "ann", 451L + it) }
        backup.posts.clear()
        backup.posts += bobs + anns
        main.posts.clear()
        main.posts += anns.mapIndexed { i, it -> it.copy(seq = 1L + i) }
        assertTrue(mayGoBack(away.copy(sentAwayHashes = baseHashes + hashesOf(*bobs.toTypedArray()))))
        assertEquals(bobs.map { it.eventId }, main.posts.filter { it.authorAccountHex == "bob" }.map { it.eventId })
        assertEquals(500, main.posts.map { it.eventId }.toSet().size)

        // Bob's own post is behind many that others have brought, and one is on the hub he used before that one failed too.
        val earlier = Posts(post("on the earlier one", "bob", 1))
        backup.posts.clear()
        backup.posts += listOf(post("own", "bob", 1)) + List(400) { post("ann$it", "ann", 2L + it) }
        main.posts.clear()
        main.posts += List(400) { post("ann$it", "ann", 2L + it).copy(seq = 1L + it) }
        val twice = away.copy(manifest = away.manifest.copy(activeHubs = listOf(main.url, earlier.url, backup.url)), leftMainAtMs = now)
        tokens["${earlier.url}|bob"] = "token" to Long.MAX_VALUE
        assertTrue(mayGoBack(twice))
        assertEquals(setOf("own", "on the earlier one"), main.posts.filter { it.authorAccountHex == "bob" }.map { it.eventId }.toSet())
        earlier.down = true
        assertTrue(mayGoBack(twice), "one that isn't used any more must not hold up the way back")

        // The first of Ann's posts is missing, behind a whole page that is on both. That doesn't change by looking twice.
        val gap = away.copy(leftMainAtMs = now)
        backup.posts.clear()
        backup.posts += List(201) { post("ann$it", "ann", 1L + it) }
        main.posts.clear()
        main.posts += List(200) { post("ann${it + 1}", "ann", 2L + it).copy(seq = 1L + it) }
        repeat(2) { assertFalse(mayGoBack(gap)) }
        main.posts += post("ann0", "ann", 1).copy(seq = 201)
        assertTrue(mayGoBack(gap))
        backup.posts.clear()
        backup.posts += post("own", "bob", 1)

        // So much was written on the main hub since that nobody gets to the time of a post that is only on the other one.
        backup.posts.clear()
        backup.posts += listOf(post("hers", "ann", 1), post("old own", "bob", 2))
        main.posts.clear()
        main.posts += List(10_400) { post("new$it", "ann", 3L + it) }
        assertFalse(mayGoBack())
        assertEquals("old own", main.posts.last().eventId, "his own one is brought all the same")
        assertEquals(10_401, main.posts.size)

        // Bob may only read there now, so his post waits for an admin.
        main.posts.clear()
        backup.posts -= backup.posts.first()
        main.readOnly = true
        assertFalse(mayGoBack())
        main.readOnly = false
        backup.posts.clear()
        backup.posts += post("own", "bob", 1)

        // Slow mode in one channel doesn't keep the others waiting.
        val both = away.copy(
            manifest = away.manifest.copy(channels = channels + channels.single().copy(channelId = "other", name = "Other")),
            sentAwayHashes = mapOf("own" to awayPostHash("other", "own", null)),
        )
        main.posts.clear()
        main.slow = "/general/"
        assertEquals(null, client.bringPostsTo(main.url, both, now))
        assertEquals(listOf("own"), main.posts.map { it.eventId })
        main.slow = ""
    }

    @Test
    fun aHubWithADamagedChannelDoesNotCountAsUpToDate() = runBlocking {
        val hour = SpaceCopy.OVERLAP_MS
        val (main, backup) = Hub("a" to 9 * hour) to Hub("b" to 9 * hour)
        val client = client(main, backup)
        val copied = BetaSpace(space.copy(activeHubs = listOf(main.url, backup.url)), hubsCopiedAtMs = 9 * hour, hubsCopiedByOwner = true)
        suspend fun copy(me: String = "me") = client(main, backup, me = me).copyBetween(copied.copy(me = me), main.url) {}

        backup.damaged = true
        assertEquals(0, copy())
        assertEquals(0, copy("bob"))
        assertEquals(setOf("a"), main.messages.keys.toSet())
        backup.damaged = false
        assertEquals(1, copy())
        assertEquals(setOf("a", "b"), main.messages.keys.toSet())
        assertEquals(setOf("a", "b"), backup.messages.keys.toSet())

        // What a backup says gives nobody rights, but what the main hub says does.
        assertEquals(setOf(true) to setOf(false), main.careful.toSet() to backup.careful.toSet())

        // Hubs take what isn't signed only from the owner, so another admin's phone doesn't wait for that.
        backup.refusesUnsigned = true
        assertEquals(1, copy("bob"))
        assertEquals(0, copy("me"))

        // The owner sees which hub has no room for the older files.
        backup.noRoom = 3
        val short = mutableMapOf<String, Boolean>()
        client(main, backup).copyBetween(copied.copy(me = "me"), main.url, { hub, files -> short[hub] = files.hadNoRoom }) {}
        assertEquals(mapOf(main.url to false, backup.url to true), short)
    }

    @Test
    fun aNameChosenForOneSpaceIsTheOnlyOneItsHubsGet() {
        val app = HaydnAppState(meName = "Ada Lovelace")
        assertEquals("Ada Lovelace", app.nameIn(null))
        assertEquals("Ada Lovelace", app.nameIn(BetaSpace(space)))
        val joined = JoinedSpace("bob", "Countess", null, listOf("https://a.example"), "https://a.example", space, "general", null).space(null)
        assertEquals("Countess", app.nameIn(joined))
        assertEquals("Countess", app.nameIn(joined.onHub("https://b.example")))
    }

    @Test
    fun theNewOwnerBringsTheHandoverToAMainHubThatMissedIt() = runBlocking {
        fun member(id: String) = """"$id":{"account_id_hex":"$id","display_name":"$id","role_ids":["member"],"joined_at_ms":1,"banned":false}"""
        val owned = space.copy(founderAccountHex = "me", adminAccounts = listOf("me"))
        val staleManifest = space.copy(founderAccountHex = "alice", adminAccounts = listOf("alice"))
        val proofCopy = """{"manifest":${Json.encodeToString(owned)},"members":{${member("me")},${member("alice")}},""" +
            """"channel_events":{"general":[{}]},"changes":{"name":{"at_ms":1,"by":"me"}},"origin":{"creator":"alice","salt":"s","changes":[{"proof":"to me"}]},"statements":[{"of":"alice"}]}"""
        val normalCopy = """{"manifest":${Json.encodeToString(owned)},"members":{${member("me")}},"channel_events":{},"changes":{}}"""

        class MainHub(initialOwner: String) {
            @Volatile var owner = initialOwner
            val proofs = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
            val copies = ConcurrentLinkedQueue<String>()
            val url = localServer().onRequest { socket, head, body ->
                val (method, path) = head.split(" ")
                val shown = owned.copy(founderAccountHex = owner, adminAccounts = listOf(owner))
                when {
                    path == "/v1/spaces" -> socket.reply("200 OK", "[${Json.encodeToString(shown)}]".toByteArray())
                    method == "GET" && "/replicate" in path -> socket.reply("200 OK", normalCopy.toByteArray())
                    method == "POST" && "/replicate" in path -> {
                        val payload = parsed(body)
                        if ("origin" in payload && payload.getValue("channel_events").jsonObject.isEmpty()) {
                            proofs += path to payload
                            owner = "me"
                        } else {
                            copies += path
                        }
                        socket.reply("200 OK", Json.encodeToString(owned.copy(founderAccountHex = owner, adminAccounts = listOf(owner))).toByteArray())
                    }
                    else -> socket.reply("404 Not Found")
                }
            }.also { servers += it }.url
        }

        val backup = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET") && "/replicate" in head) socket.reply("200 OK", proofCopy.toByteArray())
            else if (head.startsWith("POST") && "/replicate" in head) socket.reply("200 OK", Json.encodeToString(owned).toByteArray())
            else socket.reply("200 OK", "[${Json.encodeToString(owned)}]".toByteArray())
        }.also { servers += it }

        fun clientFor(me: String, mainUrl: String) = HttpSpaceClient(
            me = me,
            proofSigner = { _, _, _, _ -> "proof" },
            tokensByHub = ConcurrentHashMap(listOf(mainUrl, backup.url).associate { "$it|$me" to ("token" to Long.MAX_VALUE) }),
        )

        // First server names the old owner until it gets the signed handover once.
        val staleMain = MainHub(initialOwner = "alice")
        val asNewOwner = BetaSpace(owned.copy(activeHubs = listOf(staleMain.url, backup.url)), activeHubUrl = backup.url, me = "me")
        assertEquals(1, clientFor("me", staleMain.url).copyBetween(asNewOwner, staleMain.url) {})
        assertEquals(1, staleMain.proofs.size)
        val (proofPath, proofBody) = staleMain.proofs.single()
        assertTrue("no_new_rights=true" in proofPath)
        assertEquals(Long.MAX_VALUE, proofBody.getValue("since_ms").jsonPrimitive.long)
        assertEquals(0, proofBody.getValue("channel_events").jsonObject.size)
        assertEquals(0, proofBody.getValue("changes").jsonObject.size)
        assertTrue("origin" in proofBody)
        assertTrue(staleMain.copies.any { "messages_only=false" in it })

        // First server already knows the owner: no proof is sent.
        val currentMain = MainHub(initialOwner = "me")
        val already = BetaSpace(owned.copy(activeHubs = listOf(currentMain.url, backup.url)), activeHubUrl = currentMain.url, me = "me")
        assertEquals(1, clientFor("me", currentMain.url).copyBetween(already, currentMain.url) {})
        assertTrue(currentMain.proofs.isEmpty())

        // Space isn't this account's: no proof is sent.
        val otherMain = MainHub(initialOwner = "alice")
        val asMember = BetaSpace(staleManifest.copy(activeHubs = listOf(otherMain.url, backup.url)), activeHubUrl = backup.url, me = "bob")
        clientFor("bob", otherMain.url).copyBetween(asMember, otherMain.url) {}
        assertTrue(otherMain.proofs.isEmpty())
    }

    @Test
    fun copyStopsWhenAHubRepeatsAPage() = runBlocking<Unit> {
        val looper = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET") && "/replicate" in head) {
                val body = buildJsonObject {
                    put("manifest", parsed(manifest))
                    put("next_page", "same")
                    putJsonObject("channel_events") {}
                }.toString()
                socket.reply("200 OK", body.toByteArray())
            } else {
                socket.reply("200 OK", Json.encodeToString(space).toByteArray())
            }
        }.also { servers += it }
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("${looper.url}|me" to ("token" to Long.MAX_VALUE))),
        )
        assertFailsWith<java.io.IOException> {
            client.copy(looper.url, looper.url, "s", 0L) { false }
        }
    }

    @Test
    fun putFileRefusesPartsThatDoNotExist() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val hub = localServer().onRequest { socket, _, _ ->
            calls.incrementAndGet()
            socket.reply("200 OK", """{"missing":[0,0,7000000]}""".toByteArray())
        }.also { servers += it }
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|me" to ("token" to Long.MAX_VALUE))),
        )
        assertFailsWith<java.io.IOException> {
            client.putFile(hub.url, "s", "general", "a".repeat(64), 100L) { ByteArray(100) }
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun userActionPreemptsHangingBackgroundCopy() = runBlocking {
        val page = java.util.concurrent.atomic.AtomicInteger()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val hub = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET") && "/replicate" in head) {
                val n = page.incrementAndGet()
                if (n == 3) {
                    started.complete(Unit)
                    Thread.sleep(10_000)
                }
                val body = buildJsonObject {
                    put("manifest", parsed(manifest))
                    put("next_page", "p$n")
                    putJsonObject("channel_events") {}
                }.toString()
                runCatching { socket.reply("200 OK", body.toByteArray()) }
            } else {
                runCatching { socket.reply("200 OK", Json.encodeToString(space).toByteArray()) }
            }
        }.also { servers += it }
        val upkeep = SpaceHubUpkeep()
        val calls = RunningCalls()
        upkeep.calls = calls
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|me" to ("token" to Long.MAX_VALUE))),
            runningCalls = calls,
        )
        val bg = launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                upkeep.lock.lock()
                try {
                    runCatching { client.copy(hub.url, hub.url, "s", 0L) { false } }
                } finally {
                    upkeep.lock.unlock()
                }
            } finally {
                upkeep.background = null
            }
        }
        upkeep.background = bg
        started.await()
        val gotTurn = kotlinx.coroutines.withTimeout(2_000) {
            upkeep.forUser { "done" }
        }
        assertEquals("done", gotTurn)
    }

    @Test
    fun cuttingCleanupCallStopsItWithoutRecordingOutage() = runBlocking<Unit> {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val hub = localServer().onRequest { socket, _, _ ->
            entered.complete(Unit)
            Thread.sleep(10_000)
            runCatching { socket.reply("200 OK", Json.encodeToString(space).toByteArray()) }
        }.also { servers += it }
        val calls = RunningCalls()
        val outages = ServerOutages()
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|me" to ("token" to Long.MAX_VALUE))),
            outages = outages,
            runningCalls = calls,
        )
        val job = launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { client.manifest(hub.url, "s") }
        }
        entered.await()
        calls.cut()
        kotlinx.coroutines.withTimeout(2_000) { job.join() }
        assertFalse(outages.isDown(hub.url), "intentionally cut call must not record an outage")
        assertFailsWith<java.io.IOException> {
            client.manifest(hub.url, "s")
        }
    }

    @Test
    fun copyStopsAtPageBudgetWhenHubNeverEnds() = runBlocking<Unit> {
        val page = java.util.concurrent.atomic.AtomicInteger()
        val hub = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET") && "/replicate" in head) {
                val n = page.incrementAndGet()
                val body = buildJsonObject {
                    put("manifest", parsed(manifest))
                    put("next_page", "fresh-$n")
                    putJsonObject("channel_events") {}
                }.toString()
                socket.reply("200 OK", body.toByteArray())
            } else {
                socket.reply("200 OK", Json.encodeToString(space).toByteArray())
            }
        }.also { servers += it }
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(mapOf("${hub.url}|me" to ("token" to Long.MAX_VALUE))),
        )
        val result = client.copy(hub.url, hub.url, "s", 0L, budget = CopyBudget(maxPages = 3)) { false }
        assertTrue(result.paused)
        // Fetches page 4 and pauses before applying it once the 3-page budget is exceeded.
        assertEquals(4, page.get())
    }

    @Test
    fun bringPostsToDeduplicatesRepeatedDigests() = runBlocking {
        val now = 1_000_000_000_000L
        val eventLookups = java.util.concurrent.atomic.AtomicInteger()
        val repeatedDigests = (1..1_000).map { SpaceDigestInfo("s", "general", 5, 5, latestAtMs = now) } +
            SpaceDigestInfo("s", "not-requested", 5, 5, latestAtMs = now)
        val backup = localServer().onRequest { socket, head, _ ->
            when {
                "/digests" in head -> socket.reply("200 OK", Json.encodeToString(repeatedDigests).toByteArray())
                head.startsWith("GET") -> {
                    eventLookups.incrementAndGet()
                    socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(emptyList(), emptyList(), 0, 0, latestSeq = 5)).toByteArray())
                }
                else -> socket.reply("404 Not Found")
            }
        }.also { servers += it }
        val main = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET")) socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(emptyList(), emptyList(), 0, 0, latestSeq = 5)).toByteArray())
            else socket.reply("404 Not Found")
        }.also { servers += it }
        val client = HttpSpaceClient(
            me = "me",
            tokensByHub = ConcurrentHashMap(listOf(backup, main).associate { "${it.url}|me" to ("token" to Long.MAX_VALUE) }),
        )
        val s = BetaSpace(
            space.copy(activeHubs = listOf(main.url, backup.url), channels = listOf(SpaceChannelInfo("general", "General", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY))),
            activeHubUrl = backup.url,
            leftMainAtMs = now - 60_000L,
        )
        client.bringPostsTo(main.url, s, now)
        assertEquals(1, eventLookups.get())
    }

    @Test
    fun copyBudgetEnforcesByteAndTimeLimits() {
        val byteBudget = CopyBudget(maxBytes = 100L)
        byteBudget.recordPage(60L)
        assertFailsWith<java.io.IOException> { byteBudget.recordPage(50L) }

        var fakeNow = 1_000L
        val timeBudget = CopyBudget(maxMs = 5_000L, nowMs = { fakeNow })
        timeBudget.recordPage(10L)
        fakeNow = 6_001L
        assertFailsWith<java.io.IOException> { timeBudget.recordPage(10L) }
    }

    @Test
    fun hostileBackupCannotForgeUserPostsOnMainHub() = runBlocking {
        val now = 1_000_000_000_000L
        fun post(id: String, by: String, seq: Long, body: String) =
            SpaceMessageInfo(seq, "s", "general", id, by, by, createdAtMs = now - 1_000 + seq, body = body, privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY)
        val mainPosts = java.util.concurrent.CopyOnWriteArrayList<SpaceMessageInfo>()
        val backupPosts = listOf(
            post("real", "bob", 1, "Honest post"),
            post("forged", "bob", 2, "I never wrote this"),
            post("tampered", "bob", 3, "Modified text"),
        )
        val main = localServer().onRequest { socket, head, body ->
            when {
                "/digests" in head -> socket.reply("200 OK", Json.encodeToString(listOf(SpaceDigestInfo("s", "general", 0, 0, latestAtMs = 0L))).toByteArray())
                head.startsWith("GET") -> socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(mainPosts.toList(), emptyList(), 0, 0, latestSeq = 0)).toByteArray())
                else -> {
                    val sent = parsed(body)
                    val new = post(sent.getValue("client_event_id").jsonPrimitive.content, "bob", 1, sent.getValue("body").jsonPrimitive.content)
                    mainPosts += new
                    socket.reply("200 OK", Json.encodeToString(new).toByteArray())
                }
            }
        }.also { servers += it }
        val backup = localServer().onRequest { socket, head, _ ->
            if ("/digests" in head) socket.reply("200 OK", Json.encodeToString(listOf(SpaceDigestInfo("s", "general", 3, 3, latestAtMs = now))).toByteArray())
            else socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(backupPosts, emptyList(), 0, 0, latestSeq = 3)).toByteArray())
        }.also { servers += it }
        val client = HttpSpaceClient("bob", tokensByHub = ConcurrentHashMap(listOf(main, backup).associate { "${it.url}|bob" to ("token" to Long.MAX_VALUE) }))
        val channels = listOf(SpaceChannelInfo("general", "General", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY))
        val away = BetaSpace(
            space.copy(channels = channels, activeHubs = listOf(main.url, backup.url)),
            activeHubUrl = backup.url,
            sentAwayHashes = mapOf(
                "real" to awayPostHash("general", "Honest post", null),
                "tampered" to awayPostHash("general", "Original text", null),
            ),
        )
        assertEquals(false, client.bringPostsTo(main.url, away, now))
        assertEquals(listOf("real" to "Honest post"), mainPosts.map { it.eventId to it.body })
    }

    @Test
    fun missingPostsRejectsOversizedPages() = runBlocking {
        val now = 1_000_000_000_000L
        fun post(id: String, seq: Long, body: String = "x") =
            SpaceMessageInfo(seq, "s", "general", id, "bob", "bob", createdAtMs = now - 1_000 + seq, body = body, privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY)
        val tooMany = List(201) { post("p$it", 1L + it) }
        val tooBig = listOf(post("huge", 1, "a".repeat(2_000_100)))
        val current = java.util.concurrent.atomic.AtomicReference(tooMany)
        val backup = localServer().onRequest { socket, head, _ ->
            if ("/digests" in head) socket.reply("200 OK", Json.encodeToString(listOf(SpaceDigestInfo("s", "general", 201, 201, latestAtMs = now))).toByteArray())
            else socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(current.get(), emptyList(), 0, 0, latestSeq = 201)).toByteArray())
        }.also { servers += it }
        val main = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET")) socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(emptyList(), emptyList(), 0, 0, latestSeq = 0)).toByteArray())
            else socket.reply("404 Not Found")
        }.also { servers += it }
        val client = HttpSpaceClient("bob", tokensByHub = ConcurrentHashMap(listOf(main, backup).associate { "${it.url}|bob" to ("token" to Long.MAX_VALUE) }))
        val channels = listOf(SpaceChannelInfo("general", "General", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY))
        val away = BetaSpace(space.copy(channels = channels, activeHubs = listOf(main.url, backup.url)), activeHubUrl = backup.url)
        assertEquals(null, client.bringPostsTo(main.url, away, now))
        current.set(tooBig)
        assertEquals(null, client.bringPostsTo(main.url, away, now))
    }

    @Test
    fun copyPausesAtBudgetAndResumesFromSavedCursor() = runBlocking {
        val (from, to) = Hub("p1" to 10L, "p2" to 20L, "p3" to 30L) to Hub()
        from.inParts = true
        val client = client(from, to)
        var saved: CopyCursor? = null
        val first = client.copy(
            from.url, to.url, "s", 0L,
            budget = CopyBudget(maxPages = 2),
            cursor = saved,
            onCursor = { saved = it },
        ) { true }
        assertTrue(first.paused)
        assertTrue(saved != null && saved!!.page.isNotEmpty())
        assertEquals(setOf("p3", "p2"), to.messages.keys.toSet())

        val second = client.copy(
            from.url, to.url, "s", 0L,
            budget = CopyBudget(maxPages = 5),
            cursor = saved,
            onCursor = { saved = it },
        ) { true }
        assertFalse(second.paused)
        assertTrue(second.hasAll(byOwner = true))
        assertEquals(null, saved)
        assertEquals(setOf("p3", "p2", "p1"), to.messages.keys.toSet())
    }

    @Test
    fun copyResumesIntoRestoredHubThatRejectsSinceGreaterThanZero() = runBlocking {
        val (from, to) = Hub("p1" to 10L, "p2" to 20L, "p3" to 30L) to Hub()
        from.inParts = true
        to.lacksMessages = true
        val client = client(from, to)
        var saved: CopyCursor? = null
        val first = client.copy(
            from.url, to.url, "s", 0L,
            budget = CopyBudget(maxPages = 2),
            cursor = saved,
            onCursor = { saved = it },
        ) { true }
        assertTrue(first.paused)
        assertTrue(saved != null && !saved!!.done)

        // Even while the destination still rejects since > 0, resuming finishes without deleting the cursor on 404.
        to.lacksMessages = true
        val second = client.copy(
            from.url, to.url, "s", 0L,
            budget = CopyBudget(maxPages = 5),
            cursor = saved,
            onCursor = { saved = it },
        ) { true }
        assertFalse(second.paused)
        assertTrue(second.hasAll(byOwner = true))
        assertEquals(null, saved)
        assertEquals(setOf("p3", "p2", "p1"), to.messages.keys.toSet())
    }

    @Test
    fun keepDoneCopiesIncrementallyWhileOtherDirectionResumes() = runBlocking {
        val base = SpaceCopy.OVERLAP_MS * 10
        var clock = base
        val (main, backup) = Hub("m1" to 10L, "m2" to 20L, "m3" to 30L) to Hub("b1" to 40L)
        main.inParts = true
        val client = client(main, backup)
        var bToMCursor: CopyCursor? = null
        var mToBCursor: CopyCursor? = null

        val bDone = client.copy(backup.url, main.url, "s", 0L, budget = CopyBudget(maxPages = 5), cursor = bToMCursor, onCursor = { bToMCursor = it }, keepDone = true, nowMs = { clock }) { true }
        assertFalse(bDone.paused)
        assertTrue(bToMCursor?.done == true)

        val mFirst = client.copy(main.url, backup.url, "s", 0L, budget = CopyBudget(maxPages = 2), cursor = mToBCursor, onCursor = { mToBCursor = it }, keepDone = true, nowMs = { clock }) { true }
        assertTrue(mFirst.paused)

        // A new post on backup arrives while main->backup is still resuming: it MUST still copy incrementally.
        clock = base + 100L
        backup.messages["b2"] = base + 50L
        val bIncremental = client.copy(backup.url, main.url, "s", 0L, budget = CopyBudget(maxPages = 5), cursor = bToMCursor, onCursor = { bToMCursor = it }, keepDone = true, nowMs = { clock }) { true }
        assertFalse(bIncremental.paused)
        assertTrue("b2" in main.messages.keys, "new post after done must still copy incrementally")

        // A damaged copy clears done so the next round retries instead of assuming completeness.
        backup.damaged = true
        val bDamaged = client.copy(backup.url, main.url, "s", 0L, budget = CopyBudget(maxPages = 5), cursor = bToMCursor, onCursor = { bToMCursor = it }, keepDone = true, nowMs = { clock }) { true }
        assertFalse(bDamaged.hasAll(byOwner = true))
        assertEquals(null, bToMCursor)
        backup.damaged = false

        val mDone = client.copy(main.url, backup.url, "s", 0L, budget = CopyBudget(maxPages = 5), cursor = mToBCursor, onCursor = { mToBCursor = it }, keepDone = true, nowMs = { clock }) { true }
        assertFalse(mDone.paused)
        assertTrue(mToBCursor?.done == true)
        assertEquals(setOf("m1", "m2", "m3", "b1", "b2"), backup.messages.keys.toSet())
    }

    @Test
    fun hasActiveAddCursorProtectsPausedAddUntilExpired() {
        val now = 10_000_000_000L
        val s = BetaSpace(
            space.copy(activeHubs = listOf("https://main.example")),
            copyCursors = mapOf("add|https://main.example|https://new.example" to CopyCursor(sinceMs = 0L, startedAtMs = now - 60_000L, page = "p1")),
        )
        assertTrue(s.hasActiveAddCursor("https://new.example", now))
        assertFalse(s.hasActiveAddCursor("https://other.example", now))
        assertFalse(s.hasActiveAddCursor("https://new.example", now + 8L * 24 * 60 * 60_000L))
    }

    @Test
    fun fourOhFourOnOneBackupDoesNotWipeOtherBackupsCursor() = runBlocking {
        val (main, healthy) = Hub("p1" to 10L, "p2" to 20L, "p3" to 30L) to Hub()
        val missing = Hub().also { it.lacksMessages = true }
        main.inParts = true
        val client = client(main, healthy, missing)
        val copiedAt = SpaceCopy.OVERLAP_MS + 10L
        val s = BetaSpace(space.copy(activeHubs = listOf(main.url, healthy.url, missing.url)), hubsCopiedAtMs = copiedAt, hubsCopiedByOwner = true, me = "me")
        val saved = ConcurrentHashMap<String, CopyCursor>()
        saved["${main.url}|${healthy.url}"] = CopyCursor(sinceMs = 10L, startedAtMs = System.currentTimeMillis(), page = "2", readable = true, tookAll = true, totalBytes = 10L, done = false, sameSettings = true, resumeSinceMs = 10L)
        var filledCalled = false
        client.copyBetween(
            space = s,
            main = main.url,
            getCursor = { from, to -> saved["$from|$to"] },
            saveCursor = { from, to, c -> if (c == null) saved.remove("$from|$to") else saved["$from|$to"] = c },
            beforeFilling = { filledCalled = true },
        )
        assertTrue(filledCalled)
        assertTrue(saved["${main.url}|${healthy.url}"]?.done == true, "healthy backup cursor must survive beforeFilling")
    }

    @Test
    fun threeHubsPushPicksUpLateArrivingOutagePostsFromOtherBackup() = runBlocking {
        val hour = SpaceCopy.OVERLAP_MS
        val now = System.currentTimeMillis()
        val copiedAt = now - 7 * hour
        val since = copiedAt - hour // == now - 8h
        val t1 = now - 2 * hour
        val oldTime = now - 6 * hour // older than t1 - OVERLAP_MS (now - 3h), so incremental alone would miss it.

        val (main, backupA, backupB) = Triple(Hub("m1" to now - 5 * hour), Hub("m1" to now - 5 * hour), Hub("m1" to now - 5 * hour))
        backupB.messages["oldB"] = oldTime
        val client = client(main, backupA, backupB)
        var s = BetaSpace(
            space.copy(activeHubs = listOf(main.url, backupA.url, backupB.url)),
            hubsCopiedAtMs = copiedAt,
            hubsCopiedByOwner = true,
            me = "me",
            copyCursors = mapOf(
                "${main.url}|${backupA.url}" to CopyCursor(
                    sinceMs = since,
                    startedAtMs = t1,
                    page = "",
                    readable = true,
                    tookAll = true,
                    totalBytes = 10L,
                    done = true,
                    sameSettings = true,
                    resumeSinceMs = since,
                ),
            ),
        )
        val saved = ConcurrentHashMap(s.copyCursors)

        // Round 2: backupB delivers oldB to main while backupA is offline (main->A does not run in this round).
        // onCollected must persist the lowered main|A cursor BEFORE backupB saves its done cursor.
        val bRes = client.copy(
            backupB.url, main.url, "s", since, noNewRights = true,
            budget = CopyBudget(),
            cursor = saved["${backupB.url}|${main.url}"],
            onCursor = { c ->
                val k = "${backupB.url}|${main.url}"
                if (c == null) saved.remove(k) else saved[k] = c
                s = s.copy(copyCursors = saved.toMap())
            },
            keepDone = true,
            byOwner = true,
            onDelivered = { usedSinceMs ->
                s = s.notingCollectedFrom(main.url, backupB.url, usedSinceMs)
                for ((k, v) in s.copyCursors) saved[k] = v
            },
        ) { true }
        assertFalse(bRes.paused)
        assertTrue("oldB" in main.messages.keys, "backupB should deliver oldB to main")
        assertTrue(saved["${main.url}|${backupA.url}"]!!.startedAtMs <= since + hour, "main|A startedAtMs must be lowered on disk")

        // Round 3: backupA returns. backupB's done cursor only queries recent messages, yet backupA still sweeps oldB from main.
        backupA.messages.remove("oldB")
        client.copyBetween(
            space = s,
            main = main.url,
            getCursor = { from, to -> saved["$from|$to"] },
            saveCursor = { from, to, c ->
                val k = "$from|$to"
                if (c == null) saved.remove(k) else saved[k] = c
                s = s.copy(copyCursors = saved.toMap())
            },
            onCollected = { fromHub, usedSinceMs ->
                s = s.notingCollectedFrom(main.url, fromHub, usedSinceMs)
                for ((k, v) in s.copyCursors) saved[k] = v
            },
            beforeFilling = {},
        )
        assertTrue("oldB" in backupA.messages.keys, "backupA push must sweep back across rounds to include late oldB")
    }

    @Test
    fun recopyBranchClearsCursorWhenResumedPushWasIncomplete() = runBlocking {
        val (fromP, toP) = Hub("p1" to 10L, "p2" to 20L, "p3" to 30L) to Hub()
        fromP.inParts = true
        val clientP = client(fromP, toP)
        var pausedCursor: CopyCursor? = null
        val first = clientP.copy(
            fromP.url, toP.url, "s", 0L,
            budget = CopyBudget(maxPages = 2),
            cursor = pausedCursor,
            onCursor = { pausedCursor = it },
            keepDone = true,
        ) { true }
        assertTrue(first.paused)

        // When resumed push is incomplete (tookAll = false for owner), recopy branch must clear cursor rather than marking done.
        toP.refusesUnsigned = true
        val second = clientP.copy(
            fromP.url, toP.url, "s", 0L,
            budget = CopyBudget(maxPages = 5),
            cursor = pausedCursor,
            onCursor = { pausedCursor = it },
            keepDone = true,
            needSinceMs = 10L,
            byOwner = true,
        ) { true }
        assertTrue(second.paused)
        assertEquals(null, pausedCursor)
    }

    @Test
    fun lostCopyDestinationDropsSavedCursorAndCopiesAllMessages() = runBlocking {
        val (main, lost) = Hub("p1" to 10L, "p2" to 20L, "p3" to 30L) to Hub()
        main.inParts = true
        lost.isNew = true
        val client = client(main, lost)
        var saved: CopyCursor? = CopyCursor(
            sinceMs = 0L,
            startedAtMs = System.currentTimeMillis(),
            page = "2",
            readable = true,
            tookAll = true,
            totalBytes = 10L,
            done = false,
            sameSettings = true,
            resumeSinceMs = 0L,
        )
        val result = client.copy(
            main.url, lost.url, "s", 0L,
            budget = CopyBudget(maxPages = 5),
            cursor = saved,
            onCursor = { saved = it },
        ) { true }
        assertFalse(result.paused)
        assertTrue(result.hasAll(byOwner = true))
        assertEquals(null, saved)
        assertEquals(setOf("p1", "p2", "p3"), lost.messages.keys.toSet())
    }

    @Test
    fun addResumeBoundsClampsFollowUpAndCopiedAtMs() {
        val hour = SpaceCopy.OVERLAP_MS
        val resumed = 10 * hour
        assertEquals(12 * hour to 15 * hour, addResumeBounds(12 * hour, 15 * hour, null))
        assertEquals(9 * hour to 10 * hour, addResumeBounds(12 * hour, 15 * hour, resumed))
        assertEquals(5 * hour to 8 * hour, addResumeBounds(5 * hour, 8 * hour, resumed))
        assertEquals(0L to 0L, addResumeBounds(12 * hour, 0L, hour / 2))
    }

    @Test
    fun bringPostsToStopsWhenOutageBudgetIsExhausted() = runBlocking {
        val now = 1_000_000_000_000L
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val channels = (1..10).map { SpaceChannelInfo("c$it", "C$it", privacyTier = SpaceChannelPrivacyTier.MEMBERS_ONLY) }
        val backup = localServer().onRequest { socket, head, _ ->
            calls.incrementAndGet()
            if ("/digests" in head) socket.reply("200 OK", Json.encodeToString(channels.map { SpaceDigestInfo("s", it.channelId, 5, 5, latestAtMs = now) }).toByteArray())
            else socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(emptyList(), emptyList(), 0, 0, latestSeq = 5)).toByteArray())
        }.also { servers += it }
        val main = localServer().onRequest { socket, _, _ ->
            calls.incrementAndGet()
            socket.reply("200 OK", Json.encodeToString(SpaceEventsPage(emptyList(), emptyList(), 0, 0, latestSeq = 0)).toByteArray())
        }.also { servers += it }
        val client = HttpSpaceClient("bob", tokensByHub = ConcurrentHashMap(listOf(main, backup).associate { "${it.url}|bob" to ("token" to Long.MAX_VALUE) }))
        val away = BetaSpace(space.copy(channels = channels, activeHubs = listOf(main.url, backup.url)), activeHubUrl = backup.url)
        assertEquals(null, client.bringPostsTo(main.url, away, now, budget = OutageBudget(maxRequests = 4)))
        assertTrue(calls.get() <= 5, "calls=${calls.get()}")
    }

    @Test
    fun copyToNewPausesWithNotDoneExceptionAndResumesOnRetry() = runBlocking {
        val (source, fresh) = Hub("a1" to 10L, "a2" to 20L, "a3" to 30L) to Hub()
        source.inParts = true
        fresh.isNew = true
        val client = client(source, fresh)
        var saved: CopyCursor? = null
        assertFailsWith<NotDoneException> {
            client.copyToNew(source.url, fresh.url, "s", budget = CopyBudget(maxPages = 2), cursor = saved, onCursor = { saved = it }) {}
        }
        assertTrue(saved != null && !saved!!.done)
        assertEquals(true, client.copyToNew(source.url, fresh.url, "s", budget = CopyBudget(maxPages = 5), cursor = saved, onCursor = { saved = it }) {})
        assertEquals(null, saved)
        assertEquals(setOf("a1", "a2", "a3"), fresh.messages.keys.toSet())
    }
}
