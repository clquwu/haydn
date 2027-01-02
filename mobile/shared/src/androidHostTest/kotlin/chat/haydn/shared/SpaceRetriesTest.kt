package chat.haydn.shared

import android.content.ContextWrapper
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

@OptIn(ExperimentalCoroutinesApi::class)
class SpaceRetriesTest {
    @Test
    fun nobodyHearsAPhoneThatLostTheRoom() {
        val speaking = ActiveSpaceVoiceState("s", "voice", "Voice", muted = false, transportLive = true)
        assertTrue(speaking.isHeard)
        assertFalse(speaking.copy(transportLive = false).isHeard)
        assertFalse(speaking.copy(muted = true).isHeard)
    }

    @Test
    fun slowModeIsNamedAlsoWhenItWasTurnedOnAMomentAgo() = runTest {
        fun space(secs: Int) = BetaSpace(SpaceManifestInfo("s", "Club", channels = listOf(SpaceChannelInfo("general", "General", slowModeSecs = secs))))
        var here = space(0)
        assertEquals(HaydnErrorCopy.SLOW_MODE, whyTooFast("general", { here }) { here = space(60) })
        assertEquals(HaydnErrorCopy.SLOW_MODE, whyTooFast("general", { here }) { error("known already") })
        here = space(0)
        assertEquals(HaydnErrorCopy.TOO_FAST, whyTooFast("general", { here }) {})
        assertEquals(HaydnErrorCopy.TOO_FAST, whyTooFast("general", { here }) { throw IOException("no answer") })
    }

    @Test
    fun oneTapIsOnePostAndTwoTapsAreTwo() = runTest {
        var space = BetaSpace(SpaceManifestInfo("s", "Club", channels = listOf(SpaceChannelInfo("general", "General"))))
        /** Keeps one post per ID, as the hub does. */
        val hub = linkedMapOf<String, SpaceMessageInfo>()
        var problem: IOException? = null
        var hasIt = true
        fun tap() { space = space.withPost("general", "OK", null, nowMs = 1, eventId = PlatformCrypto.randomBytes(16).toHexLower()) }
        fun restart() {
            val json = Json { ignoreUnknownKeys = true }
            val saved = json.encodeToString(PersistedBetaBundle(appState = HaydnAppState(spaces = listOf(space))))
            space = json.decodeFromString<PersistedBetaBundle>(saved).appState.spaces.single()
        }
        fun change(post: WaitingPost, why: String?) {
            space = space.copy(waitingPosts = space.waitingPosts.map { if (it == post) it.copy(problem = why) else it })
        }
        suspend fun send() = quietly {
            sendInOrder(
                next = { space.waitingPosts.firstOrNull { it.problem == null } },
                send = { post ->
                    if (hasIt) hub.getOrPut(post.eventId) { SpaceMessageInfo(hub.size + 1L, "s", "general", post.eventId, "me", "Me", body = post.body) }
                    problem?.let { throw it }
                    space = space.withEvent(hub.getValue(post.eventId))
                },
                refuse = { post, why -> change(post, why) },
                tooFast = { space.tooFast(it.channelId) },
            )
        }

        // The answer gets lost, and the message comes with the channel instead.
        tap()
        problem = IOException("no answer")
        send()
        restart()
        assertEquals(1, space.waitingPosts.size)
        space = space.withEvent(hub.values.single())
        assertEquals(emptyList(), space.waitingPosts)
        tap()
        assertEquals("OK", space.waitingPosts.single().body)
        send()
        assertEquals(2, hub.size)

        // Closed before the answer: the same post goes out again.
        restart()
        problem = SpaceHttpStatusException(500, "")
        send()
        problem = null
        send()
        assertEquals(2, hub.size)
        assertEquals(emptyList(), space.waitingPosts)

        // Turned down, so only the user sends it again. Others don't wait for that.
        hasIt = false
        problem = SpaceHttpStatusException(429, "")
        tap()
        send()
        val refused = space.waitingPosts.single()
        assertEquals(HaydnErrorCopy.TOO_FAST, refused.problem, "nobody turned on slow mode here")
        val slow = space.copy(manifest = space.manifest.copy(channels = listOf(SpaceChannelInfo("general", "general", slowModeSecs = 5))))
        assertEquals(HaydnErrorCopy.SLOW_MODE, slow.tooFast("general"))
        hasIt = true
        problem = null
        tap()
        send()
        assertEquals(3, hub.size)
        assertEquals(refused, space.waitingPosts.single())
        change(refused, null)
        send()
        assertEquals(listOf(4, 4), listOf(hub.size, space.messagesByChannel.getValue("general").size))
        assertTrue(refused.eventId in hub)
    }

    @Test
    fun aPostToAFullSpaceSaysSoAndDoesNotHoldUpTheNext() = runTest {
        val waiting = mutableListOf(
            WaitingPost("general", "first", eventId = "e1", atMs = 1),
            WaitingPost("general", "second", eventId = "e2", atMs = 2),
        )
        val refused = mutableListOf<Pair<String, String>>()
        val sent = mutableListOf<String>()
        assertTrue(
            sendInOrder(
                next = { waiting.firstOrNull { it.problem == null } },
                send = { post ->
                    waiting.remove(post)
                    if (post.eventId == "e1") throw SpaceHttpStatusException(507, "")
                    sent += post.eventId
                },
                refuse = { post, why ->
                    refused += post.eventId to why
                    waiting += post.copy(problem = why)
                },
                tooFast = { HaydnErrorCopy.TOO_FAST },
            ),
        )
        assertEquals(listOf("e1" to HaydnErrorCopy.SPACE_FULL), refused)
        assertEquals(listOf("e2"), sent)
    }

    @Test
    fun aFullServerAnswerIsNotHiddenByADeadBackup() = runBlocking {
        val mine = "aa".repeat(16)
        val full = localServer().onRequest { socket, _, _ -> socket.reply("507 Insufficient Storage") }
        val ok = localServer().onRequest { socket, _, _ ->
            val event = SpaceMessageInfo(seq = 1, spaceId = "s", channelId = "general", eventId = mine, authorAccountHex = "me", authorName = "Me", body = "hi", createdAtMs = 1)
            socket.reply("200 OK", Json.encodeToString(event).toByteArray())
        }
        val down = localServer()
        val downClient = hubs(full, down)
        val downUrl = down.url
        down.close()
        full.use { ok.use {
            assertEquals(
                507,
                assertFailsWith<SpaceHttpStatusException> {
                    downClient.postMessage(listOf(full.url, downUrl), "s", "general", mine, "hi", SpaceChannelPrivacyTier.MEMBERS_ONLY)
                }.statusCode,
            )
            assertEquals(
                ok.url,
                hubs(full, ok).postMessage(listOf(full.url, ok.url), "s", "general", mine, "hi", SpaceChannelPrivacyTier.MEMBERS_ONLY).first,
            )
        } }
    }

    @Test
    fun postsWrittenWhileAHubFailsDoNotAllTryAtOnce() = runTest {
        val waiting = ArrayDeque<Int>()
        val arrived = mutableListOf<Int>()
        val sender = PostSender()
        var tries = 0
        var works = false
        suspend fun send() = sender.send {
            tries++
            delay(1_000)
            if (works) { arrived += waiting; waiting.clear() }
            works
        }
        repeat(20) { waiting += it; launch { send() } }
        advanceTimeBy(60_000)
        assertEquals(1, tries)
        works = true
        send()
        assertEquals(2, tries)
        assertEquals(List(20) { it }, arrived)

        // While it works, everybody who comes gets their turn, because their post may be too late for the one before.
        repeat(3) { launch { send() } }
        advanceTimeBy(60_000)
        assertEquals(5, tries)
    }

    @Test
    fun aSpaceIsMadeOnlyOnceWhenTheAnswerGetsLost() = runTest {
        fun club(id: String) = SpaceManifestInfo(id, "Club", founderAccountHex = "me")
        // What the account for this Space has there. The next Space has another account.
        val hub = mutableListOf<SpaceManifestInfo>()
        var saved = Json.encodeToString(PersistedBetaBundle())
        fun unsure() = "hub" in Json.decodeFromString<PersistedBetaBundle>(saved).newSpaces["Club"]?.unsureHubs.orEmpty()
        fun note(unsure: Boolean) { saved = Json.encodeToString(PersistedBetaBundle(newSpaces = mapOf("Club" to NewSpace(SpaceAccount("secret"), if (unsure) setOf("hub") else emptySet())))) }
        var silent = false
        var closed = false
        suspend fun create(make: () -> SpaceManifestInfo) = makeOnce(
            unsure(), note = { if (!closed) note(it) }, made = { if (silent) throw IOException("gone") else hub.firstOrNull() }, make = make,
        ).spaceId.also { note(false); hub.clear() }
        fun made(id: String) = club(id).also { hub += it }
        assertEquals("one", create { made("one") })
        assertEquals("two", create { made("two"); throw IOException("no answer") })
        // Nothing was made, so another hub may be asked.
        assertFailsWith<IOException> { create { throw IOException("refused") } }
        // Nobody knows, so none may be. The next try finds the one from before, and the one after that makes another.
        assertFailsWith<NotDoneException> { create { made("three"); silent = true; throw IOException("no answer") } }
        assertFailsWith<NotDoneException> { create { error("asked again without knowing") } }
        silent = false
        assertEquals("three", create { error("a second one") })
        assertEquals("four", create { made("four") })
        // The app is closed as soon as the hub has it.
        assertFailsWith<IOException> { create { made("five"); hub.removeLast(); closed = true; throw IOException("closed") } }
        hub += club("five")
        closed = false
        assertEquals("five", create { error("a second one") })
        // One that was refused before and is down now didn't make it, so another hub may be asked.
        silent = true
        assertFalse(assertFailsWith<IOException> { create { error("asked although it is down") } } is NotDoneException)
    }

    private fun hubs(vararg servers: ServerSocket) = HttpSpaceClient(
        me = "me", tokensByHub = ConcurrentHashMap(servers.associate { "${it.url}|me" to ("token" to Long.MAX_VALUE) }),
    )

    @Test
    fun aSpaceIsNotMadeOnASecondHubAfterTheAppWasClosed() = runBlocking {
        class Hub {
            val spaces = java.util.concurrent.CopyOnWriteArrayList<SpaceManifestInfo>()
            @Volatile var down = false
            val server = localServer().onRequest { socket, head, _ ->
                if (down) return@onRequest socket.reply("503 Service Unavailable")
                val new = SpaceManifestInfo("made${spaces.size}", "Club", founderAccountHex = "me", manifestRevision = 1)
                if (head.startsWith("POST")) spaces += new
                socket.reply("200 OK", (if (head.startsWith("POST")) Json.encodeToString(new) else Json.encodeToString(spaces.toList())).toByteArray())
            }
        }
        val (first, second) = Hub() to Hub()
        val noted = mutableSetOf<String>()
        val told = mutableSetOf<String>()
        suspend fun create() = hubs(first.server, second.server).createSpace(
            listOf(first.server.url, second.server.url), "Club", "", "Me", unsure = noted.toSet(),
            beforeAsking = { told += it }, note = { hub, unsure -> if (unsure) noted += hub else noted -= hub },
        )
        first.server.use { second.server.use {
            first.down = true
            // The app is closed before it saves the answer, so the note stays.
            val made = create()
            first.down = false
            assertEquals(made, create())
            assertEquals(second.server.url, made.first)
            assertEquals(listOf(0, 1), listOf(first.spaces.size, second.spaces.size))
            assertEquals(setOf(first.server.url, second.server.url), told, "deleting the account has to reach both")
            // Saved now, so the next one is made on the first hub again.
            noted.clear()
            assertEquals(first.server.url, create().first)
        } }
    }

    @Test
    fun aSpaceThatWasHandedOverAlreadyIsNoFailure() = runBlocking {
        val (me, new) = "a".repeat(64) to "b".repeat(64)
        var owner = me
        // The first one does it, but its answer gets lost. The other one has heard of the new owner.
        val first = localServer().onRequest { socket, _, _ -> owner = new; socket.reply("503 Service Unavailable") }
        val second = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("POST")) socket.reply("403 Forbidden")
            else socket.reply("200 OK", Json.encodeToString(SpaceManifestInfo("s", "Club", founderAccountHex = owner)).toByteArray())
        }
        val client = HttpSpaceClient(
            me = me,
            proofSigner = { _, _, _, _ -> "proof" },
            tokensByHub = ConcurrentHashMap(listOf(first, second).associate { "${it.url}|$me" to ("token" to Long.MAX_VALUE) }),
        )
        first.use { second.use {
            assertEquals(403, assertFailsWith<SpaceHttpStatusException> { client.transferOwner(listOf(second.url), "s", new, 0) }.statusCode)
            assertEquals(second.url to new, client.transferOwner(listOf(first.url, second.url), "s", new, 0).let { it.first to it.second.founderAccountHex })
            var signed = false
            val noSignClient = HttpSpaceClient(
                me = me,
                proofSigner = { _, _, _, _ -> signed = true; "proof" },
                tokensByHub = ConcurrentHashMap(listOf(second).associate { "${it.url}|$me" to ("token" to Long.MAX_VALUE) }),
            )
            owner = new
            assertEquals(second.url to new, noSignClient.transferOwner(listOf(second.url), "s", new, null).let { it.first to it.second.founderAccountHex })
            assertFalse(signed)
        } }
    }

    @Test
    fun aSpaceThatThisAppCannotReadIsNotTakenForGone() = runBlocking {
        val club = SpaceManifestInfo("s", "Club", founderAccountHex = "me")
        val unreadable = """{"space_id":"new","name":["not","text"]}"""
        var isThere = true
        localServer().onRequest { socket, head, _ ->
            when {
                "/manifest" !in head -> socket.reply("200 OK", "[${Json.encodeToString(club)},$unreadable]".toByteArray())
                isThere -> socket.reply("200 OK", unreadable.toByteArray())
                else -> socket.reply("404 Not Found")
            }
        }.use { hub ->
            val client = hubs(hub)
            val listed = client.listSpaces(listOf(hub.url)).second
            assertEquals("Club", client.findIn(listed, hub.url, "s")?.name)
            assertTrue(runCatching { client.findIn(listed, hub.url, "new") }.isFailure)
            isThere = false
            assertNull(client.findIn(listed, hub.url, "new"))
        }
    }

    @Test
    fun aSpaceThatIsOnlyMissingInTheListIsKept() = runBlocking {
        val club = SpaceManifestInfo("s", "Club", founderAccountHex = "me", inviteCode = "code", adminAccounts = listOf("me"))
        var there = club
        localServer().onRequest { socket, head, _ ->
            socket.reply("200 OK", (if ("/manifest" in head) Json.encodeToString(there) else "[]").toByteArray())
        }.use { hub ->
            val client = hubs(hub)
            assertEquals(club, client.findIn(emptyList(), hub.url, "s"))
            // What a hub tells everybody.
            there = club.copy(inviteCode = "", adminAccounts = emptyList())
            assertNull(client.findIn(emptyList(), hub.url, "s"))
        }
    }

    @Test
    fun aHubDoesNotSilentlyLetEverybodyPost() {
        fun space(needs: Long) = SpaceManifestInfo("s", "Club", channels = listOf(SpaceChannelInfo("news", "News", minSendPerm = needs)))
        val (everyone, admins) = 2L to 128L
        assertTrue(space(admins or everyone).lets(admins, "news") && space(everyone).lets(everyone, "news"))
        assertFalse(space(everyone).lets(admins, "news"))
        assertFalse(space(admins or everyone).lets(everyone, "news"))
    }

    @Test
    fun anEditAlsoSignsWhenThePostWasWrittenAndWhatItAnswers() = runBlocking {
        val post = SpaceMessageInfo(1, "s", "general", "event", "me", "Me", createdAtMs = 5, body = "a", replyToEventId = "first")
        val bodies = ConcurrentLinkedQueue<String>()
        localServer().onRequest { socket, _, body ->
            bodies += body
            socket.reply("200 OK", Json.encodeToString(post).toByteArray())
        }.use { hub ->
            hubs(hub).editMessage(listOf(hub.url), "s", "general", "event", "b", SpaceChannelPrivacyTier.MEMBERS_ONLY, post)
        }
        assertEquals(listOf("""{"body":"b","created_at_ms":5,"reply_to_event_id":"first"}"""), bodies.toList())
    }

    /** Whoever runs a changed hub could say anything that hubs said before the first release, to get around what came since. */
    @Test
    fun aHubThatActsOldIsNotBelieved() = runBlocking {
        val post = """{"space_id":"s","channel_id":"general","event_id":"e","author_account_hex":"a","author_name":"Ana","seq":1,"body":"Hi"}"""
        val member = """{"account_id_hex":"me","display_name":"Me"}"""
        val good = mapOf(
            "/events" to """{"events":[$post],"changes":[],"changes_until":0,"latest_change":0,"latest_seq":1}""",
            "/members" to """{"members":[$member],"me":$member,"banned":[]}""", "/news/name" to """{"name":"n"}""", "/files/missing" to """{"files":[],"no_room":0}""",
        )
        val old = mapOf("/events" to listOf("[$post]", """{"events":[$post]}"""), "/members" to listOf("""{"members":[$member]}"""), "/news/name" to listOf(null), "/files/missing" to listOf(null, "[]"))
        var said = good.mapValues { listOf<String?>(it.value) }
        localServer().onRequest { socket, head, _ ->
            val answer = said.entries.first { it.key in head.substringBefore('?') }.value.first()
            if (answer == null) socket.reply("404 Not Found") else socket.reply("200 OK", answer.toByteArray())
        }.use { hub ->
            val client = hubs(hub)
            val asks = mapOf<String, suspend () -> Any?>(
                "/events" to { client.fetchEventsBefore(listOf(hub.url), "s", "general", Long.MAX_VALUE) }, "/members" to { client.members(listOf(hub.url), "s", 0) },
                "/news/name" to { client.newsName(hub.url) }, "/files/missing" to { client.bringFiles(hub.url, hub.url, "s", 1) },
            )
            for ((what, ask) in asks) {
                said = good.mapValues { listOf(it.value) }
                assertTrue(ask() != null)
                for (answer in old.getValue(what)) {
                    said = said + (what to listOf(answer))
                    assertFailsWith<Exception>("$what $answer") { ask() }
                }
            }
        }
        val unsigned = Json.decodeFromString<SpaceMessageInfo>(post)
        assertTrue(unsigned.copy(privacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED).lacksSignature, "silence isn't a signature")
    }

    @Test
    fun aLongListOfSpacesIsReadWhole() = runBlocking {
        val channels = List(20) { SpaceChannelInfo("channel$it", "Channel $it", "t".repeat(160)) }
        val list = Json.encodeToString(List(500) { SpaceManifestInfo("s$it", "Club", channels = channels) }).toByteArray()
        assertTrue(list.size > 2 * 1024 * 1024)
        localServer().onRequest { socket, _, _ -> socket.reply("200 OK", list) }.use { hub ->
            assertEquals(500, hubs(hub).listSpaces(listOf(hub.url)).second.size)
        }
    }

    @Test
    fun requestsThatStartTogetherSignInOnce() = runBlocking {
        val signIns = AtomicInteger()
        val answer = java.util.concurrent.CountDownLatch(1)
        localServer().onRequest { socket, head, _ ->
            when {
                "/v1/session" !in head -> socket.reply("200 OK", "[]".toByteArray())
                signIns.incrementAndGet() == 1 -> { answer.await(); socket.reply("503 Service Unavailable") }
                else -> socket.reply("200 OK", """{"token":"t","expires_at_ms":${Long.MAX_VALUE}}""".toByteArray())
            }
        }.use { hub ->
            // Each request has a client of its own, as in the app.
            val tokens = ConcurrentHashMap<String, Pair<String, Long>>()
            val asking = AtomicInteger()
            suspend fun ask() = HttpSpaceClient(
                "me", tokensByHub = tokens, statementJsonProvider = { "{}" }, proofSigner = { _, _, _, _ -> "proof" },
            ).also { asking.incrementAndGet() }.listSpaces(listOf(hub.url))
            val together = List(3) { async(Dispatchers.IO) { runCatching { ask() } } }
            withTimeout(5_000) { while (signIns.get() == 0 || asking.get() < 3) delay(10) }
            delay(200)
            answer.countDown()
            assertTrue(together.all { it.await().isFailure })
            assertEquals(1, signIns.get())
            ask()
            ask()
            assertEquals(2, signIns.get())
        }
    }

    /** A backup can have missed a phone, or say that it did. Whoever goes on from its list isn't let in anywhere else. */
    @Test
    fun aRestoredPhoneGoesOnFromTheNewestListOfItsDevices() = runBlocking<Unit> {
        val signedIn = AtomicInteger()
        fun hub(known: Boolean, list: String?) = localServer().onRequest { socket, head, _ ->
            when {
                "/statement" in head -> socket.reply(if (known) "401 Unauthorized" else "404 Not Found")
                "/v1/session" !in head -> socket.reply("500 X")
                list != null -> socket.reply("409 Conflict", """{"statement":$list}""".toByteArray())
                else -> { signedIn.incrementAndGet(); socket.reply("200 OK", """{"token":"t","expires_at_ms":${Long.MAX_VALUE}}""".toByteArray()) }
            }
        }
        val old = hub(true, """{"revision":1}""")
        val new = hub(true, """{"revision":3}""")
        val bad = hub(true, """{"revision":"many"}""")
        val unknown = hub(false, null)
        val empty = hub(true, null)
        try {
            val me = "07".repeat(32)
            suspend fun on(vararg urls: String) = HttpSpaceClient(me, statementJsonProvider = { "{}" }, proofSigner = { _, _, _, _ -> "proof" })
                .deviceListsOn(urls.toList()).map { it.substringAfter(':').trim('}', '"') }
            assertEquals(listOf("3", "1", "many"), on(bad.url, old.url, unknown.url, new.url, empty.url))
            assertEquals(1, signedIn.get(), "never to one that doesn't know the account")
            assertEquals(listOf("1"), on("http://127.0.0.1:1", old.url))
            assertEquals(emptyList(), on(unknown.url))
            assertFailsWith<IOException>("it may have a list") { on(unknown.url, "http://127.0.0.1:1") }
        } finally {
            listOf(old, new, bad, unknown, empty).forEach { it.close() }
        }
    }

    @Test
    fun anInviteCodeIsNotReplacedTwiceWhenTheAnswerGetsLost() = runBlocking {
        val changedOn = ConcurrentLinkedQueue<String>()
        val codes = ConcurrentHashMap<String, String>()
        fun hub(name: String, hasIt: Boolean = true, saves: Boolean = false) = localServer().onRequest { socket, head, _ ->
            val space = Json.encodeToString(SpaceManifestInfo(spaceId = "s", name = "S", inviteCode = codes[name] ?: "old"))
            when {
                "/manifest" in head -> socket.reply("200 OK", space.toByteArray())
                head.startsWith("GET") -> socket.reply("200 OK", (if (hasIt) "[$space]" else "[]").toByteArray())
                else -> { changedOn += name; if (saves) codes[name] = "new"; socket.close() }
            }
        }
        hub("empty", hasIt = false).use { empty -> hub("saves", saves = true).use { saves ->
            val (on, space) = hubs(empty, saves).rotateInviteCode(listOf(empty.url, saves.url), "s")
            assertEquals(saves.url to "new", on to space.inviteCode)
            assertEquals(listOf("saves"), changedOn.toList())
        } }
        changedOn.clear()
        hub("first").use { first -> hub("second").use { second ->
            assertFailsWith<IOException> { hubs(first, second).rotateInviteCode(listOf(first.url, second.url), "s") }
            assertEquals(listOf("first"), changedOn.toList())
            first.close()
            assertFailsWith<IOException> { hubs(first, second).rotateInviteCode(listOf(first.url, second.url), "s") }
            assertEquals(listOf("first", "second"), changedOn.toList(), "one that is down doesn't get in the way")
        } }
    }

    @Test
    fun anAnswerAboutAnotherPostDoesNotCount() = runBlocking {
        val mine = "aa".repeat(16)
        fun hub(eventId: String) = localServer().onRequest { socket, _, _ ->
            val event = SpaceMessageInfo(seq = 1, spaceId = "s", channelId = "general", eventId = eventId, authorAccountHex = "me", authorName = "Me", body = "hi", createdAtMs = 1)
            socket.reply("200 OK", Json.encodeToString(event).toByteArray())
        }
        suspend fun post(vararg on: ServerSocket) =
            hubs(*on).postMessage(on.map { it.url }, "s", "general", mine, "hi", SpaceChannelPrivacyTier.MEMBERS_ONLY).first
        hub("bb".repeat(16)).use { wrong -> hub(mine).use { right ->
            assertFailsWith<IOException> { post(wrong) }
            assertEquals(right.url, post(wrong, right))
        } }
    }

    @Test
    fun whoeverGivesUpIsNotSentToTheNextHub() = runBlocking {
        val asked = CompletableDeferred<Socket>()
        val second = AtomicInteger()
        localServer().onRequest { socket, _, _ -> asked.complete(socket) }.use { slow ->
            localServer().onRequest { socket, _, _ -> second.incrementAndGet(); socket.reply("200 OK", "[]".toByteArray()) }.use { other ->
                val asking = launch(Dispatchers.Default) { hubs(slow, other).listSpaces(listOf(slow.url, other.url)) }
                val connection = asked.await()
                asking.cancel()
                connection.close()
                asking.join()
                assertEquals(0, second.get())
            }
        }
    }

    @Test
    fun aRefreshAsksEachHubOnceForEachSpace() = runTest {
        var asked = 0
        val listings = SpaceListings { hub, _ -> asked++; if (hub == "down") throw IOException("no answer") else emptyList() }
        repeat(10) {
            assertTrue(listings.of("up", "a").isSuccess)
            assertTrue(listings.of("down", "a").isFailure)
        }
        assertEquals(2, asked)
        listings.of("up", "b")
        assertEquals(3, asked, "with the account of another Space it is another question")
    }

    @Test
    fun hubsThatDoNotAnswerDoNotAddUp() = runTest {
        val listings = SpaceListings { hub, _ -> if (hub != "up") { delay(20_000); throw IOException("no answer") } else emptyList() }
        listings.askAll(listOf("a", "b", "c", "up").map { it to "s" })
        assertEquals(20_000, currentTime)
        assertTrue(listings.of("up", "s").isSuccess && listings.of("c", "s").isFailure)
        assertEquals(20_000, currentTime)
    }

    @Test
    fun aHubMayCutItsRepliesIntoFrames() = runBlocking {
        fun frame(first: Int, text: String) = byteArrayOf(first.toByte(), text.length.toByte()) + text.toByteArray()
        localServer().onRequest { socket, head, _ ->
            val key = Regex("(?i)sec-websocket-key: (\\S+)").find(head)!!.groupValues[1]
            val digest = java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            val accept = java.util.Base64.getEncoder().encodeToString(digest)
            socket.use {
                val out = it.getOutputStream()
                out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                // A text that goes on, a ping, and the rest. Twice.
                repeat(2) { _ -> out.write(frame(0x01, "{\"ok\"") + frame(0x89, "") + frame(0x80, ":true}")) }
                out.write(frame(0x88, ""))
                out.flush()
                Thread.sleep(300)
            }
        }.use { hub ->
            var connected = false
            val end = runCatching { SpaceWebSocketClient().streamSession(hub.url, "token", "s", "general", onConnected = { connected = true }) }
            assertTrue(connected, end.toString())
        }
    }

    @Test
    fun aHubThatNeverLetsAnyoneInIsNotWaitedForForever() = runTest {
        val refused = assertFailsWith<VoiceRefused> {
            whileLetIn(isIn = { false }) { asked -> asked(); awaitCancellation() }
        }
        assertEquals(VOICE_NOT_LET_IN, refused.why)
        assertEquals(20_000, currentTime)
        var ended = false
        whileLetIn(isIn = { true }) { asked -> asked(); delay(60_000); ended = true }
        assertTrue(ended)
        // A connection that ends sooner doesn't wait.
        val before = currentTime
        whileLetIn(isIn = { false }) { asked -> asked() }
        assertEquals(before, currentTime)
    }

    @Test
    fun aHubThatTakesNothingAnyMoreIsLeft() = runBlocking {
        localServer().use { hub ->
            Socket(hub.inetAddress, hub.localPort).use { phone ->
                val writes = WatchedWrites(stuckAfterMs = 400)
                val output = writes.to(phone.getOutputStream())
                output.write(ByteArray(10))
                assertNull(withTimeoutOrNull(1_000) { writes.awaitStuck() }, "nothing is being written")
                val writing = async(Dispatchers.IO) { runCatching { while (true) output.write(ByteArray(100_000)) } }
                withTimeout(10_000) {
                    writes.awaitStuck()
                    phone.close()
                    assertTrue(writing.await().exceptionOrNull() is IOException)
                }
            }
        }
    }

    @Test
    fun aRaisedHandIsRaisedAgainOnANewConnection() {
        val me = SpaceVoiceParticipant("me", "Me", role = VoiceStageRole.LISTENER)
        val hand = RaisedHand()
        assertFalse(hand.wasLost(me), "never raised")
        hand.connected(raised = true)
        assertFalse(hand.wasLost(null), "not in the room yet")
        assertFalse(hand.wasLost(me.copy(handRaised = true)), "still the connection before")
        assertTrue(hand.wasLost(me))
        assertFalse(hand.wasLost(me), "a moderator lowered it")
        hand.connected(raised = true)
        hand.lowered()
        assertFalse(hand.wasLost(me))
        hand.connected(raised = true)
        assertFalse(hand.wasLost(me.copy(role = VoiceStageRole.SPEAKER)), "may speak now")
    }

    @Test
    fun whoeverIsKickedFromAVoiceChannelDoesNotTryAgain() {
        assertTrue(VoiceRefused(VOICE_NOT_LET_IN, fromHub = true).isFinal(wasIn = true))
        assertFalse(VoiceRefused(VOICE_NOT_LET_IN).isFinal(wasIn = true), "perhaps only the network")
        assertTrue(VoiceRefused(VOICE_NOT_LET_IN).isFinal(wasIn = false))
    }

    @Test
    fun leavingTheScreenStopsAVoiceChannelThatIsStillOpening() = runTest {
        val fetching = CompletableDeferred<Unit>()
        val voice = SpaceVoiceController(
            appContext = ContextWrapper(null), meAccountProvider = { "me" }, hideIpProvider = { false }, socks5Provider = { "" },
            turnCredsProvider = { fetching.complete(Unit); awaitCancellation() },
            tokenProvider = { _, _ -> awaitCancellation() }, onVoiceSnapshot = {}, sinceStartMs = { 0 },
        )
        val joining = launch { voice.join("https://hub.example", "s", "stage", "Stage") }
        fetching.await()
        joining.cancelAndJoin()
        assertNull(voice.activeVoice.value)
    }

    @Test
    fun aLostVoiceOfferIsMadeAgain() = runTest {
        val connected = mutableSetOf<String>()
        var made = 0
        val offers = VoiceOffers(backgroundScope, everyMs = 1_000) { it in connected }
        // The first one fails, the second one takes too long and the third one gets lost.
        repeat(2) {
            offers.start("bob") {
                made++
                if (made == 1) error("no network")
                if (made == 2) withTimeout(100) { awaitCancellation() }
            }
        }
        runCurrent()
        assertEquals(1, made)
        advanceTimeBy(2_500)
        assertEquals(3, made)
        connected += "bob"
        advanceTimeBy(5_000)
        assertEquals(3, made)
        connected -= "bob"
        advanceTimeBy(1_000)
        assertEquals(4, made)
        offers.stop("bob")
        assertEquals(emptySet(), offers.peers)
        advanceTimeBy(5_000)
        assertEquals(4, made)
    }

    @Test
    fun anOfferThatTookTooLongIsNotMadeForSomebodyWhoLeft() = runTest {
        val offers = VoiceOffers(backgroundScope) { false }
        val servers = CompletableDeferred<Unit>()
        val made = mutableListOf<String>()
        fun start(which: String) = offers.start("bob") { isWanted -> servers.await(); if (isWanted()) made += which }
        start("before")
        runCurrent()
        offers.stop("bob")
        start("after")
        runCurrent()
        servers.complete(Unit)
        runCurrent()
        assertEquals(listOf("after"), made)
        offers.clear()
    }

    @Test
    fun aNewConnectionInARoomGetsCredentialsThatAreStillGood() = runTest {
        var now = 0L
        var asked = 0
        var tried = 0
        var reachable = true
        val servers = RoomTurnServers({ now }) {
            tried++
            if (!reachable) throw IOException("no network")
            // The first ones were given out for a call before.
            listOf(TurnCredentials(listOf("turn:a.example"), "user${++asked}", "secret", ttlSeconds = 600, goodUntilMs = if (asked == 1) 310_000 else now + 600_000))
        }
        suspend fun user() = servers.current().single().username
        assertEquals("user1", user())
        now = 100_000
        assertEquals("user1", user())
        now = 309_000
        reachable = false
        assertEquals("user1", user(), "better than none")
        now = 310_000
        repeat(8) { assertEquals(emptyList(), servers.current(), "nothing takes them any more") }
        assertEquals(2, tried, "not everybody in the room asks")
        reachable = true
        now = 319_000
        assertEquals("user2", user())
    }

    @Test
    fun aMessageThatWasSavedAfterAllIsNotSentAgain() = runTest {
        val unsure = Result.failure<Unit>(UncertainAdmissionException("e", "?"))
        assertTrue(unsure.orSaved { Result.success(it == "e") }.isSuccess)
        assertEquals(unsure, unsure.orSaved { Result.success(false) })
        val unknown = unsure.orSaved { Result.failure(IOException("locked")) }
        assertEquals(HaydnErrorCopy.SAVE_UNKNOWN, (unknown.exceptionOrNull() as NotDoneException).userMessage)
        val refused = Result.failure<Unit>(IOException("too long"))
        assertEquals(refused, refused.orSaved { error("nothing to check") })
    }

    @Test
    fun aReactionToAnOldSearchResultSaysWhatItWants() {
        val found = SpaceMessageInfo(1, "s", "general", "old", "a", "Ana", body = "Hi", reactions = mapOf("👍" to listOf("a")))
        val space = BetaSpace(SpaceManifestInfo("s", "Club"), me = "me")
        assertEquals(true, space.wantsReaction("general", "old", "👍", found))
        val mine = found.copy(reactions = mapOf("👍" to listOf("a", "me")))
        assertEquals(false, space.wantsReaction("general", "old", "👍", mine))
        // A search can show more than what is loaded.
        val loaded = space.copy(messagesByChannel = mapOf("general" to listOf(mine)))
        assertEquals(true, loaded.wantsReaction("general", "old", "👍", found))
        assertEquals(false, loaded.wantsReaction("general", "old", "👍", null))
        assertFailsWith<NotDoneException>("nobody knows what the opposite would be") { space.wantsReaction("general", "old", "👍", null) }
    }

    @Test
    fun anOpenChannelNoticesThatItsHubHangs() = runTest {
        val unanswered = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val hub = MutableStateFlow("first")
        var hangs = false
        var loads = 0
        val streaming = launch {
            streamWhileOnHub(
                awaitMove = { hub.first { it != "first" } },
                unanswered = unanswered,
                load = {
                    loads++
                    if (hangs) hub.value = "second"
                },
                stream = { awaitCancellation() },
            )
        }
        runCurrent()
        assertEquals(0, loads)
        // It only lost one request, so the channel stays with it.
        unanswered.emit("s")
        runCurrent()
        assertEquals(1, loads)
        assertTrue(streaming.isActive)
        hangs = true
        unanswered.emit("s")
        runCurrent()
        assertEquals(2, loads)
        assertTrue(streaming.isCompleted)
    }

    @Test
    fun anotherHubsAnswerIsNeverTheEndOfTheHistory() = runTest {
        val old = listOf(SpaceMessageInfo(1, "s", "general", "e", "a", "Ana", body = "Hi"))
        var loads = 0
        /** Null is an answer from another hub than the messages here are from. */
        var changes = 0
        suspend fun answers(vararg pages: List<SpaceMessageInfo>?): Int {
            val left = ArrayDeque(pages.toList())
            loads = 0
            return loadOlder(ask = { left.removeFirst() }, reload = { loads++ }, add = { if (changes-- > 0) null else it.size })
        }
        assertEquals(listOf(1, 0), listOf(answers(old), loads))
        assertEquals(listOf(0, 0), listOf(answers(emptyList()), loads))
        // Only what was added counts, not everything that was loaded again.
        assertEquals(listOf(1, 1), listOf(answers(null, old), loads))
        assertEquals(listOf(0, 1), listOf(answers(null, emptyList()), loads))
        assertFailsWith<IOException> { answers(null, null) }
        // Others became the oldest ones here in between, so nothing was added.
        changes = 1
        assertEquals(1, answers(old, old))
        changes = 2
        assertFailsWith<IOException> { answers(old, old) }
    }

    @Test
    fun aBusyChannelIsAskedForAgainWithoutHoldingUpAnything() = runTest {
        val lock = Mutex()
        var asked = 0
        suspend fun load(changes: Int) {
            asked = 0
            askUntilTaken(ask = { assertFalse(lock.isLocked, "a slow hub would hold up every message"); ++asked }) { lock.withLock { it > changes } }
        }
        load(changes = 5)
        assertEquals(6, asked)
        assertFailsWith<IOException> { load(changes = 1_000) }
    }

    @Test
    fun onlyTheOpenChannelIsOnTheScreen() = runTest {
        val upkeep = SpaceHubUpkeep()
        assertNull(upkeep.channelOnScreen("s"))
        val closing = CompletableDeferred<Unit>()
        val first = launch { upkeep.whileOnScreen("s", "a") { closing.await() } }
        runCurrent()
        assertEquals("a", upkeep.channelOnScreen("s"))
        val second = launch { upkeep.whileOnScreen("s", "b") { awaitCancellation() } }
        runCurrent()
        closing.complete(Unit)
        first.join()
        assertEquals("b", upkeep.channelOnScreen("s"), "the first one closed late")
        assertNull(upkeep.channelOnScreen("other"))
        second.cancelAndJoin()
        assertNull(upkeep.channelOnScreen("s"))
    }

    @Test
    fun leavingASilentHubEndsTheConnectionAtOnce() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val url = "http://127.0.0.1:${server.localPort}"
            val accepted = async(Dispatchers.IO) { server.accept() }
            val hub = MutableStateFlow("first")
            // Goes on normally when the Space moves, so the channel connects to the next hub.
            val streaming = async(Dispatchers.Default) {
                streamWhileOnHub(
                    awaitMove = { hub.first { it != "first" } }, unanswered = MutableSharedFlow<String>(), load = {},
                    stream = { SpaceWebSocketClient().streamSession(url, "token", "s", "general") },
                )
            }
            accepted.await().use { connection ->
                connection.soTimeout = 10_000
                val input = connection.getInputStream()
                input.readHead()
                // Now it waits for the answer.
                val startedAt = System.nanoTime()
                hub.value = "second"
                streaming.await()
                val tookMs = (System.nanoTime() - startedAt) / 1_000_000
                assertTrue(tookMs < 2_000, "It took $tookMs ms")
                assertEquals(-1, input.read(), "the hub hears of it too")
            }
        }
    }

    @Test
    fun aHubTakesEveryPostThatWasLetThrough() {
        fun size(text: String) = postRequest(text, "a".repeat(32), "b".repeat(64)).size
        for (longest in listOf("a".repeat(8192), "é".repeat(4096), "\"".repeat(8059), "a\n".repeat(4096), "\u0001".repeat(2687))) {
            assertTrue(longest.fitsIntoPost())
            assertTrue(size(longest) <= MAX_POST_REQUEST_BYTES)
        }
        for (tooLong in listOf("", "a".repeat(8193), "\"".repeat(8192), "\n\\".repeat(4096), "\u0001".repeat(8192))) {
            assertFalse(tooLong.fitsIntoPost())
        }
    }

    @Test
    fun aLongSearchIsSentWholeOrNotAtAll() {
        val long = "word ".repeat(24) + "last 👍"
        assertEquals(long, spaceSearchTerm(" $long "))
        assertEquals(400, spaceSearchTerm("é".repeat(200)).encodeToByteArray().size)
        assertFailsWith<NotDoneException> { spaceSearchTerm("é".repeat(200) + "a") }
    }

    @Test
    fun aNewAccountStopsAskingForItsSpaceOnlyAfterAClearAnswer() {
        for (code in listOf(400, 403, 404, 507)) assertTrue(isFinalAnswer(SpaceHttpStatusException(code, "no")), "$code")
        for (code in listOf(429, 500, 503)) assertFalse(isFinalAnswer(SpaceHttpStatusException(code, "later")), "$code")
        assertTrue(isFinalAnswer(NotDoneException(HaydnErrorCopy.SPACE_DELETED)))
        assertFalse(isFinalAnswer(java.io.IOException("offline")))
        // Any server could say this of any Space.
        for (why in listOf(SpaceHttpStatusException(404, "no"), NotDoneException(HaydnErrorCopy.SPACE_DELETED))) assertTrue(isNotHere(why))
        for (why in listOf(SpaceHttpStatusException(403, "no"), NotDoneException(HaydnErrorCopy.SPACE_MOVED), java.io.IOException("offline"))) assertFalse(isNotHere(why))
    }

    @Test
    fun aNewConnectionIsTriedAtOnceAndADeadServerLessAndLessOften() {
        val tries = PostTries()
        assertTrue(tries.isDue(0, network = 1))
        assertFalse(tries.isDue(2_000, network = 1))
        // Mobile data came first, and Wi-Fi took over two seconds later.
        assertTrue(tries.isDue(2_000, network = 2))
        assertEquals(10_000, tries.waitMs(2_000))
        assertTrue(tries.isDue(12_000, network = 2))
        assertEquals(20_000, tries.waitMs(12_000))
        var now = 12_000L
        repeat(10) { now += tries.waitMs(now); assertTrue(tries.isDue(now, network = 2)) }
        assertEquals(60_000, tries.waitMs(now))
        tries.nothingWaits()
        now += 60_000
        assertTrue(tries.isDue(now, network = 2))
        assertEquals(10_000, tries.waitMs(now))
    }

    @Test
    fun space429WhyReasonsProduceClearMessagesWithoutEmDashes() {
        val reasons = listOf("files_today", "text_today", "read_today", "slow_mode", "too_fast")
        val messages = reasons.map { requireNotNull(HaydnErrorCopy.spaceRateLimitMessage(it)) { "Missing message for $it" } }
        assertEquals(reasons.size, messages.toSet().size)
        for (msg in messages) assertFalse('—' in msg, msg)
        assertEquals(HaydnErrorCopy.SPACE_FILES_TODAY, whyIn("""{"why":"files_today"}""".toByteArray()).let(HaydnErrorCopy::spaceRateLimitMessage))
        assertEquals(null, HaydnErrorCopy.spaceRateLimitMessage("unknown_reason"))
    }
}
