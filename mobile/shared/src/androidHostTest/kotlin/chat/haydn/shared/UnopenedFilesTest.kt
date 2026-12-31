package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** What a contact can send straight to this phone while it uses mobile data. */
class UnopenedFilesTest {
    private var isMetered = true
    private var now = 1_000_000_000L
    private var today = emptyMap<String, CameToday>()

    private fun comes(sizeBytes: Long, chat: String = "a") = ComesUnopened(chat, sizeBytes, { isMetered }, { now }) { change -> change(today)?.also { today = it } }

    private fun shape(sizeBytes: Long): FilePieces = checkNotNull(FilePieces.of(sizeBytes))
    private fun allOf(sizeBytes: Long): Long = shape(sizeBytes).let { PieceParts.bytesFor(it, (0 until it.count).toList()) }

    /** Receives [sealed] like a phone does, with everything that the connection counts. Returns the kept parts. */
    private suspend fun receive(sealed: SealedFile, unopened: ComesUnopened, announced: FilePieces, alsoSent: List<ByteArray> = emptyList(), after: (Int) -> Unit = {}): Pair<Boolean, Int> {
        val missing = (0 until announced.count).toList()
        val counted = ArrivingBytes(Long.MAX_VALUE).apply { expect(PieceParts.bytesFor(announced, missing)) }
        val sent = (sealed.parts.flatMapIndexed { index, part -> PieceParts.split(index, part).toList() } + alsoSent).iterator()
        var kept = 0
        val whole = takeAll(
            announced, missing,
            next = { if (sent.hasNext()) sent.next().takeIf { counted.came(it.size) } else null },
            keep = { _, _ -> kept++; after(kept); true },
            moved = {}, goesOn = { left -> unopened.may(PieceParts.bytesFor(announced, left)) },
        )
        return whole to kept
    }

    @Test
    fun onMobileDataLargerFilesWaitAndOnWifiNothingDoes() = runBlocking {
        assertTrue(comes(300_000).may(allOf(300_000)))
        assertTrue(comes(UnopenedFiles.MOST_ON_MOBILE).may(allOf(UnopenedFiles.MOST_ON_MOBILE)))
        val before = today
        assertFalse(comes(UnopenedFiles.MOST_ON_MOBILE + 1).may(allOf(UnopenedFiles.MOST_ON_MOBILE + 1)))
        assertFalse(comes(LargeFileFormat.MOST_ON_SERVERS).may(allOf(LargeFileFormat.MOST_ON_SERVERS)))
        assertEquals(before, today, "what didn't come doesn't count")
        isMetered = false
        assertTrue(comes(LargeFileFormat.MOST_ON_SERVERS).may(allOf(LargeFileFormat.MOST_ON_SERVERS)))
        assertEquals(before.getValue("a").onMobile, today.getValue("a").onMobile, "Wi-Fi doesn't count as mobile data")
    }

    @Test
    fun manySmallFilesAreStoppedToo() = runBlocking {
        var came = 0
        while (comes(1).may(allOf(1))) came++
        assertEquals((UnopenedFiles.MOBILE_BYTES_PER_DAY / allOf(1)).toInt(), came, "a file of one byte counts as what really travels")
        assertFalse(comes(1_000).may(0), "also offers of files that are already here")
        assertTrue(comes(1, chat = "b").may(allOf(1)), "other contacts still can")
        now += UnopenedFiles.DAY_MS - 1
        assertFalse(comes(1).may(allOf(1)))
        now++
        assertTrue(comes(1).may(allOf(1)))
        assertEquals(1, today.size, "nothing old stays")
    }

    @Test
    fun offersCountEvenIfNothingComes() = runBlocking {
        var offers = 0
        while (comes(1_000).may(0)) offers++
        assertEquals((UnopenedFiles.MOBILE_BYTES_PER_DAY / UnopenedFiles.LEAST_BYTES).toInt(), offers)
    }

    @Test
    fun whatCameTodayIsStillKnownAfterARestart() = runBlocking {
        while (comes(1).may(allOf(1))) Unit
        val bundle = PersistedBetaBundle(cameToday = today)
        val again = Json.decodeFromString(PersistedBetaBundle.serializer(), Json.encodeToString(PersistedBetaBundle.serializer(), bundle))
        today = again.cameToday
        assertFalse(comes(1).may(allOf(1)))
    }

    @Test
    fun aSenderThatLiesAboutTheSizeIsCutOff() = runBlocking {
        val large = sealFile("chat", Random(1).nextBytes(6_000_000))
        // It says 100 KB and sends 6 MB.
        val small = shape(100_000)
        val counted = ArrivingBytes(Long.MAX_VALUE).apply { expect(PieceParts.bytesFor(small, listOf(0))) }
        var came = 0L
        for (part in large.parts.flatMapIndexed { index, part -> PieceParts.split(index, part).toList() }) {
            came += part.size
            if (!counted.came(part.size)) break
        }
        assertTrue(came <= allOf(100_000) + 16 * 1024, "cut off with the first part that is too much, after $came bytes")

        // The honest beginning, and then more.
        val honest = sealFile("chat", Random(2).nextBytes(100_000))
        assertEquals(true to 1, receive(honest, comes(100_000), small))
        val exact = ArrivingBytes(Long.MAX_VALUE).apply { expect(PieceParts.bytesFor(small, listOf(0))) }
        assertTrue(honest.parts.flatMapIndexed { index, part -> PieceParts.split(index, part).toList() }.all { exact.came(it.size) })
        assertFalse(exact.came(1), "not a single byte more")
    }

    @Test
    fun nothingMayComeBeforeItIsKnownHowMuch() {
        assertFalse(ArrivingBytes(1_000).came(1))
        val waits = ArrivingBytes(mostWaiting = 100).apply { expect(1_000) }
        assertTrue(waits.came(100))
        waits.looked(50)
        assertTrue(waits.came(50))
        assertFalse(waits.came(1), "more than this phone can look at")
    }

    @Test
    fun aLargeFileStopsAfterThePartWhenWifiEnds() = runBlocking {
        isMetered = false
        val file = sealFile("chat", Random(3).nextBytes(5_000_000))
        val shape = shape(5_000_000)
        val (whole, kept) = receive(file, comes(5_000_000), shape, after = { if (it == 3) isMetered = true })
        assertFalse(whole)
        assertEquals(3, kept, "the parts that came stay")
        assertEquals(0, today.getValue("a").onMobile)
        // Back on Wi-Fi in time, it doesn't stop.
        isMetered = false
        assertEquals(true to shape.count, receive(file, comes(5_000_000), shape, after = { isMetered = it == 0 }))
    }

    @Test
    fun aSmallFileGoesOnWhenWifiEndsAndOnlyTheRestCounts() = runBlocking {
        isMetered = false
        val file = sealFile("chat", Random(4).nextBytes(1_500_000))
        val shape = shape(1_500_000)
        assertEquals(true to shape.count, receive(file, comes(1_500_000), shape, after = { if (it == 2) isMetered = true }))
        assertEquals(PieceParts.bytesFor(shape, (2 until shape.count).toList()), today.getValue("a").onMobile)
    }

    @Test
    fun aStoppedFileGoesOnWithWifiOrATap() {
        val file = LargeFile("f".repeat(64), "a", "m", mine = false, sizeBytes = 20_000_000, keyHex = "", listHash = "")
        assertFalse(file.isAwaited(isMetered = false), "one that never began waits for a tap")
        assertTrue(file.copy(begun = true).isAwaited(isMetered = false))
        assertFalse(file.copy(begun = true).isAwaited(isMetered = true))
        assertTrue(file.copy(wanted = true).isAwaited(isMetered = true))
        assertFalse(file.copy(begun = true, wanted = true, done = true).isAwaited(isMetered = false))
        assertFalse(file.copy(mine = true, begun = true).isAwaited(isMetered = false))
    }

    @Test
    fun onWifiOneContactCannotFillThisPhone() = runBlocking {
        isMetered = false
        val size = 20_000_000L
        val fits = (UnopenedFiles.BYTES_PER_DAY / allOf(size)).toInt()
        // All at the same time: none of them has ended yet.
        repeat(fits) { assertTrue(comes(size).may(allOf(size))) }
        assertFalse(comes(size).may(allOf(size)))
        assertTrue(comes(size, chat = "b").may(allOf(size)), "other chats still can")
        today = Json.decodeFromString(PersistedBetaBundle.serializer(), Json.encodeToString(PersistedBetaBundle.serializer(), PersistedBetaBundle(cameToday = today))).cameToday
        assertFalse(comes(size).may(allOf(size)), "also after a restart")
        now += UnopenedFiles.DAY_MS
        assertTrue(comes(size).may(allOf(size)))
    }

    @Test
    fun onlyWhatReallyCameCounts() = runBlocking {
        for (mobile in listOf(false, true)) {
            isMetered = mobile
            today = emptyMap()
            fun counted() = today.getValue("a").run { if (mobile) onMobile else bytes }
            val size = 1_900_000L
            comes(size).let { assertTrue(it.may(allOf(size))); assertEquals(allOf(size), counted()); it.ended(0) }
            assertEquals(UnopenedFiles.LEAST_BYTES, counted(), "an offer that brought nothing")
            comes(size).let { it.may(allOf(size)); it.ended(1_000_000) }
            assertEquals(UnopenedFiles.LEAST_BYTES + 1_000_000, counted(), "one that broke off")
            comes(size).let { it.may(allOf(size)); it.ended(allOf(size)) }
            assertEquals(UnopenedFiles.LEAST_BYTES + 1_000_000 + allOf(size), counted())
            // Endless offers that bring nothing.
            var offers = 0
            while (true) {
                val next = comes(1_000)
                if (!next.may(allOf(1_000))) break
                next.ended(0)
                offers++
            }
            assertTrue(offers in 1..(if (mobile) UnopenedFiles.MOBILE_BYTES_PER_DAY else UnopenedFiles.BYTES_PER_DAY).div(UnopenedFiles.LEAST_BYTES).toInt(), "$offers offers")
        }
    }

    @Test
    fun whatCameOnWifiFirstIsNotCountedAsMobileData() = runBlocking {
        isMetered = false
        val file = comes(1_500_000)
        assertTrue(file.may(4_000_000))
        isMetered = true
        assertTrue(file.may(3_000_000))
        file.ended(2_500_000)
        assertEquals(CameToday(now, bytes = 2_500_000, onMobile = 1_500_000), today["a"])
        // Refused and opened files change nothing.
        comes(5_000_000).let { assertFalse(it.may(5_000_000)); it.ended(0) }
        comes(5_000_000).ended(5_000_000)
        assertEquals(2_500_000, today.getValue("a").bytes)
    }

    @Test
    fun theNextDayIsNotCorrected() = runBlocking {
        isMetered = false
        val late = comes(20_000_000)
        assertTrue(late.may(20_000_000))
        now += UnopenedFiles.DAY_MS
        assertTrue(comes(1).may(allOf(1)))
        val new = today
        late.ended(0)
        assertEquals(new, today)
    }

    @Test
    fun aPhoneThatSaidNoIsOnlyAskedForSmallerFiles() {
        val tries = DirectTries { now }
        tries.refused("a", 3_000_000)
        assertFalse(tries.worthTrying("a", 3_000_000))
        assertFalse(tries.worthTrying("a", 5_000_000))
        assertTrue(tries.worthTrying("a", 200_000))
        tries.refused("a", 200_000)
        tries.refused("a", 4_000_000)
        assertFalse(tries.worthTrying("a", 200_000))
        assertTrue(tries.worthTrying("b", 5_000_000))
        now += DirectTries.PAUSE_MS + 1
        assertTrue(tries.worthTrying("a", 5_000_000))
    }

    @Test
    fun aNoIsAnAnswerWithoutAnAddress() {
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = 1, kind = kind)
        val no = event(EventKind.FileAnswer("b".repeat(32), ""))
        no.validate()
        assertEquals(no, HaydnEvent.decode(no.encode()))
        assertNull(WakeUps.kindOf(no, nowMs = 1, onCall = null))
        assertNotNull(UnopenedFiles.take(emptyMap(), "a", 1, 1, now))
    }
}
