package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SpaceRetriesTest {
    @Test
    fun aPostWithoutAnAnswerKeepsItsId() {
        val first = null.forSending("s", "general", "Hi", null, nowMs = 1_000)
        assertEquals(first, first.forSending("s", "general", "Hi", null, nowMs = 60_000))
        assertNotEquals(first.eventId, first.forSending("s", "general", "Hi", "reply", 60_000).eventId)
        assertNotEquals(first.eventId, first.forSending("s", "other", "Hi", null, 60_000).eventId)
        // Long after, the same words are a new message.
        assertNotEquals(first.eventId, first.forSending("s", "general", "Hi", null, 4_000_000).eventId)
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
}
