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
        assertEquals(HaydnErrorCopy.SLOW_MODE, refused.problem)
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
        // Made on another phone, with the same name.
        val hub = mutableListOf(club("old"))
        var saved = Json.encodeToString(PersistedBetaBundle())
        fun unsure() = Json.decodeFromString<PersistedBetaBundle>(saved).unsureSpaces["hub Club"]
        fun note(had: Set<String>?) { saved = Json.encodeToString(PersistedBetaBundle(unsureSpaces = if (had == null) emptyMap() else mapOf("hub Club" to had))) }
        var silent = false
        var closed = false
        suspend fun create(make: () -> SpaceManifestInfo) = makeOnce(
            unsure(), note = { if (!closed) note(it) }, list = { if (silent) throw IOException("gone") else hub.toList() },
            isNew = { it.isNewSpace("me", "Club", emptySet()) }, make = make,
        ).spaceId.also { note(null) }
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

        val space = SpaceManifestInfo("s", "Club", founderAccountHex = "me")
        assertTrue(space.isNewSpace("me", "Club", emptySet()))
        assertFalse(space.isNewSpace("me", "Club", setOf("s")))
        assertFalse(space.isNewSpace("other", "Club", emptySet()))
        assertFalse(space.copy(manifestRevision = 2).isNewSpace("me", "Club", emptySet()))
    }

    private fun hubs(vararg servers: ServerSocket) = HttpSpaceClient(
        tokensByHub = ConcurrentHashMap(servers.associate { "${it.url}|me" to ("token" to Long.MAX_VALUE) }),
    )

    @Test
    fun anInviteCodeIsNotReplacedTwiceWhenTheAnswerGetsLost() = runBlocking {
        val changedOn = ConcurrentLinkedQueue<String>()
        fun hub(name: String) = localServer().onRequest { socket, head, _ ->
            if (head.startsWith("GET")) socket.reply("200 OK", "[]".toByteArray()) else { changedOn += name; socket.close() }
        }
        hub("first").use { first -> hub("second").use { second ->
            assertFailsWith<IOException> { hubs(first, second).rotateInviteCode(listOf(first.url, second.url), "me", "s") }
            assertEquals(listOf("first"), changedOn.toList())
            first.close()
            assertFailsWith<IOException> { hubs(first, second).rotateInviteCode(listOf(first.url, second.url), "me", "s") }
            assertEquals(listOf("first", "second"), changedOn.toList(), "one that is down doesn't get in the way")
        } }
    }

    @Test
    fun whoeverGivesUpIsNotSentToTheNextHub() = runBlocking {
        val asked = CompletableDeferred<Socket>()
        val second = AtomicInteger()
        localServer().onRequest { socket, _, _ -> asked.complete(socket) }.use { slow ->
            localServer().onRequest { socket, _, _ -> second.incrementAndGet(); socket.reply("200 OK", "[]".toByteArray()) }.use { other ->
                val asking = launch(Dispatchers.Default) { hubs(slow, other).listSpaces(listOf(slow.url, other.url), "me") }
                val connection = asked.await()
                asking.cancel()
                connection.close()
                asking.join()
                assertEquals(0, second.get())
            }
        }
    }

    @Test
    fun aRefreshAsksEachHubOnce() = runTest {
        var asked = 0
        val listings = SpaceListings { hub -> asked++; if (hub == "down") throw IOException("no answer") else emptyList() }
        repeat(10) {
            assertTrue(listings.of("up").isSuccess)
            assertTrue(listings.of("down").isFailure)
        }
        assertEquals(2, asked)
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
            tokenProvider = { _, _ -> awaitCancellation() }, onVoiceSnapshot = {},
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
        val space = BetaSpace(SpaceManifestInfo("s", "Club"))
        assertEquals(true, space.wantsReaction("general", "old", "👍", "me", found))
        val mine = found.copy(reactions = mapOf("👍" to listOf("a", "me")))
        assertEquals(false, space.wantsReaction("general", "old", "👍", "me", mine))
        // A search can show more than what is loaded.
        val loaded = space.copy(messagesByChannel = mapOf("general" to listOf(mine)))
        assertEquals(true, loaded.wantsReaction("general", "old", "👍", "me", found))
        assertEquals(false, loaded.wantsReaction("general", "old", "👍", "me", null))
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
    fun aLongSearchIsSentWholeOrNotAtAll() {
        val long = "word ".repeat(24) + "last 👍"
        assertEquals(long, spaceSearchTerm(" $long "))
        assertEquals(400, spaceSearchTerm("é".repeat(200)).encodeToByteArray().size)
        assertFailsWith<NotDoneException> { spaceSearchTerm("é".repeat(200) + "a") }
    }
}
