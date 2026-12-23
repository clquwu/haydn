package chat.haydn.shared

import android.content.ContextWrapper
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

@OptIn(ExperimentalCoroutinesApi::class)
class SpaceRetriesTest {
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
    fun aSpaceIsMadeOnlyOnceWhenTheAnswerGetsLost() {
        fun club(id: String) = SpaceManifestInfo(id, "Club", founderAccountHex = "me")
        // Made on another phone, with the same name.
        val hub = mutableListOf(club("old"))
        val unsure = mutableMapOf<String, Set<String>>()
        var silent = false
        fun create(make: () -> SpaceManifestInfo) = makeOnce(
            unsure, "hub Club", list = { if (silent) throw IOException("gone") else hub.toList() },
            isNew = { it.isNewSpace("me", "Club", emptySet()) }, make = make,
        ).spaceId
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

        val space = SpaceManifestInfo("s", "Club", founderAccountHex = "me")
        assertTrue(space.isNewSpace("me", "Club", emptySet()))
        assertFalse(space.isNewSpace("me", "Club", setOf("s")))
        assertFalse(space.isNewSpace("other", "Club", emptySet()))
        assertFalse(space.copy(manifestRevision = 2).isNewSpace("me", "Club", emptySet()))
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
    fun aNewConnectionInARoomGetsCredentialsThatAreStillGood() = runTest {
        var now = 0L
        var asked = 0
        var reachable = true
        val servers = RoomTurnServers({ now }) {
            if (!reachable) throw IOException("no network")
            listOf(TurnCredentials(listOf("turn:a.example"), "user${++asked}", "secret", ttlSeconds = 600))
        }
        suspend fun user() = servers.current().single().username
        assertEquals("user1", user())
        now = 100_000
        assertEquals("user1", user())
        now = 600_000
        reachable = false
        assertEquals("user1", user(), "better than none")
        reachable = true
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
        // What is loaded is newer.
        assertEquals(false, space.copy(messagesByChannel = mapOf("general" to listOf(mine))).wantsReaction("general", "old", "👍", "me", found))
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
        suspend fun answers(vararg pages: List<SpaceMessageInfo>?): Int {
            val left = ArrayDeque(pages.toList())
            loads = 0
            return loadOlder(ask = { left.removeFirst() }, reload = { loads++ }, add = { it.size })
        }
        assertEquals(listOf(1, 0), listOf(answers(old), loads))
        assertEquals(listOf(0, 0), listOf(answers(emptyList()), loads))
        // Only what was added counts, not everything that was loaded again.
        assertEquals(listOf(1, 1), listOf(answers(null, old), loads))
        assertEquals(listOf(0, 1), listOf(answers(null, emptyList()), loads))
        assertFailsWith<IOException> { answers(null, null) }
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
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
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
