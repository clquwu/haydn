package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectFilesTest {
    private val file = ByteArray(40_000) { (it * 7).toByte() }
    private val hash = PlatformCrypto.sha256(file).toHexLower()

    @Test
    fun onlyTheWholeOfferedFileCounts() {
        val whole = IncomingFile(file.size, hash)
        for (part in file.toList().chunked(16 * 1024)) {
            assertNull(whole.checked())
            assertTrue(whole.add(part.toByteArray()))
        }
        assertTrue(whole.isFull)
        assertContentEquals(file, whole.checked())

        val other = IncomingFile(file.size, hash).apply { add(file.copyOf().also { it[5] = 0 }) }
        assertTrue(other.isFull)
        assertNull(other.checked(), "another file")

        val more = IncomingFile(10, hash)
        assertTrue(more.add(ByteArray(9)))
        assertFalse(more.add(ByteArray(2)), "more than was offered")
        assertFalse(more.add(ByteArray(0)), "nothing, which would never end")
    }

    @Test
    fun aPhoneThatDoesNotAnswerIsLeftAloneForAWhile() {
        var now = 1_000_000L
        val tries = DirectTries { now }
        assertTrue(tries.worthTrying("a"))
        tries.failed("a")
        assertFalse(tries.worthTrying("a"))
        assertTrue(tries.worthTrying("b"))
        now += DirectTries.SHORT_PAUSE_MS + 1
        assertFalse(tries.worthTrying("a"), "still nothing from it")
        tries.heard("a")
        assertTrue(tries.worthTrying("a"), "it is there again")
        tries.failed("a")
        now += DirectTries.PAUSE_MS + 1
        assertTrue(tries.worthTrying("a"))
        tries.failed("a")
        tries.worked("a")
        assertTrue(tries.worthTrying("a"))
    }

    @Test
    fun oneContactCannotFillThisPhone() {
        var now = 5L
        val tries = DirectTries { now }
        val most = EventKind.FileOffer.MAX_BYTES
        val fits = (DirectTries.BYTES_PER_DAY / most).toInt()
        repeat(fits) { assertTrue(tries.mayTake("a", most)) }
        assertFalse(tries.mayTake("a", most))
        assertTrue(tries.mayTake("b", most), "others still can")
        now += DirectTries.DAY_MS
        assertTrue(tries.mayTake("a", most))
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
