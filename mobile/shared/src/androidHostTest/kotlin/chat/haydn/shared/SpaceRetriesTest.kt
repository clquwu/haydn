package chat.haydn.shared

import android.content.ContextWrapper
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

@OptIn(ExperimentalCoroutinesApi::class)
class SpaceRetriesTest {
    @Test
    fun aPostWithoutAnAnswerKeepsItsIdAcrossARestart() {
        val first = emptyList<UnconfirmedPost>().forSending("s", "general", "Hi", null, nowMs = 1_000)
        val second = listOf(first).forSending("s", "general", "Hello", null, nowMs = 2_000)
        val json = Json { ignoreUnknownKeys = true }
        val saved = json.encodeToString(PersistedBetaBundle(unconfirmedPosts = listOf(first, second)))
        val posts = json.decodeFromString<PersistedBetaBundle>(saved).unconfirmedPosts
        assertEquals(first, posts.forSending("s", "general", "Hi", null, nowMs = 60_000))
        assertNotEquals(first.eventId, posts.forSending("s", "general", "Hi", "reply", 60_000).eventId)
        assertNotEquals(first.eventId, posts.forSending("s", "other", "Hi", null, 60_000).eventId)
        // Long after, the same words are a new message.
        assertNotEquals(first.eventId, posts.forSending("s", "general", "Hi", null, 4_000_000).eventId)
        assertEquals(emptyList(), json.decodeFromString<PersistedBetaBundle>("{}").unconfirmedPosts)
    }

    @Test
    fun aSpaceIsMadeOnlyOnceWhenTheAnswerGetsLost() {
        val made = mutableListOf<String>()
        fun find() = made.firstOrNull()
        fun lost(): String { made += "space"; throw IOException("no answer") }
        assertEquals("space", makeOnce(::find, ::lost))
        // Asked again, for example after a restart.
        assertEquals("space", makeOnce(::find, ::lost))
        assertEquals(1, made.size)
        // Nothing was made, so another hub may be asked.
        assertFailsWith<IOException> { makeOnce<String>({ null }, { throw IOException("refused") }) }
        // Nobody knows, so none may be.
        var asked = 0
        assertFailsWith<NotDoneException> { makeOnce<String>({ if (asked++ > 0) throw IOException("gone") else null }, { throw IOException("no answer") }) }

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
        // The first one fails, the second one gets lost.
        repeat(2) { offers.start("bob") { made++; if (made == 1) error("no network") } }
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
}
