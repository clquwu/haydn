package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DirectFilesTest {
    private fun offerOf(sealed: SealedFile) = sealed.file.run { EventKind.FileOffer("b".repeat(32), id, sizeBytes.toInt(), listHash, "v=0") }

    @Test
    fun onlyTheOfferedFileCountsAndItGoesOnAfterABreak() = runBlocking {
        val mine = sealFile("chat", Random(1).nextBytes(3_000_000))
        val other = sealFile("chat", Random(2).nextBytes(3_000_000))
        val fresh = IncomingFile(offerOf(mine)) { null }
        assertEquals(listOf(0, 1, 2, 3, 4), fresh.had.missing)
        assertFalse(fresh.isRight(1, mine.parts[1]), "without the list nothing is known to be right")
        assertFalse(fresh.isRight(0, other.parts[0]))
        assertTrue(fresh.isRight(0, mine.parts[0]))
        assertTrue(fresh.isRight(1, mine.parts[1]))
        assertFalse(fresh.isRight(2, mine.parts[1]), "the same part twice")
        assertFalse(fresh.isRight(1, other.parts[1]))
        assertFalse(fresh.isRight(5, mine.parts[4]))

        val had = mapOf(0 to mine.parts[0], 2 to mine.parts[2], 3 to other.parts[3])
        val again = IncomingFile(offerOf(mine), had::get)
        assertEquals(listOf(1, 3, 4), again.had.missing, "one of them was another file's")
        assertTrue(again.isRight(4, mine.parts[4]))
        // Without its list, the others are worth nothing.
        assertEquals(5, IncomingFile(offerOf(mine), (had - 0)::get).had.missing.size)
    }

    @Test
    fun aPhoneThatDoesNotAnswerIsLeftAloneForAWhile() {
        var now = 1_000_000L
        val tries = DirectTries { now }
        assertTrue(tries.worthTrying("a", 1000))
        tries.failed("a")
        assertFalse(tries.worthTrying("a", 1000))
        assertTrue(tries.worthTrying("b", 1000))
        now += DirectTries.SHORT_PAUSE_MS + 1
        assertFalse(tries.worthTrying("a", 1000), "still nothing from it")
        tries.heard("a")
        assertTrue(tries.worthTrying("a", 1000), "it is there again")
        tries.failed("a")
        now += DirectTries.PAUSE_MS + 1
        assertTrue(tries.worthTrying("a", 1000))
        tries.failed("a")
        tries.worked("a")
        assertTrue(tries.worthTrying("a", 1000))
    }

    @Test
    fun offersAndAnswersAreCheckedAndNeverAlert() {
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = 1, kind = kind)
        val offer = EventKind.FileOffer("b".repeat(32), "c".repeat(64), 1000, "d".repeat(64), "v=0")
        for (kind in listOf(offer, EventKind.FileAnswer("b".repeat(32), "v=0"))) {
            assertEquals(event(kind), HaydnEvent.decode(event(kind).encode()))
            assertNull(WakeUps.kindOf(event(kind), nowMs = 1, onCall = null))
            assertTrue(event(kind).isForConnecting, "it doesn't wait behind older messages")
        }
        for (wrong in listOf(
            offer.copy(sizeBytes = 0), offer.copy(sizeBytes = EventKind.FileOffer.MAX_BYTES + 1), offer.copy(objectId = "../x"),
            offer.copy(ciphertextSha256Hex = "D".repeat(64)), offer.copy(transferIdHex = "0".repeat(32)), offer.copy(sdp = ""),
        )) assertFailsWith<IllegalArgumentException> { event(wrong).validate() }
    }
}
