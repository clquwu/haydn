package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** When a phone asks again for the rest of a large file. */
class AskAgainTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private var now = 1_800_000_000_000L
    private fun file(id: String = "a", wanted: Boolean = true) = LargeFile(id, "chat", "message-$id", mine = false, 56L * 1024 * 1024, "00".repeat(32), wanted = wanted)

    /** One phone that looks every minute, for [ms]. Returns after how many minutes it asked. */
    private fun asksWithin(ms: Long, start: LargeFile, have: (Long) -> Int): Pair<LargeFile, List<Long>> {
        var file = start
        val began = now
        val asked = mutableListOf<Long>()
        while (now - began < ms) {
            now += minute
            if (AskAgain.isDue(file, have(now - began), now, isFirst = false)) {
                file = AskAgain.asked(file, have(now - began), now, isRound = true)
                asked += (now - began) / minute
            }
        }
        return file to asked
    }

    @Test
    fun afterTheAppWasClosedInTheMiddleItGoesOnAfterFifteenMinutes() {
        val tapped = AskAgain.asked(file(), have = 0, nowMs = now, isRound = false)
        // Some pieces came, then the app was closed. What it knows is on the disk.
        val again = Json.decodeFromString(LargeFile.serializer(), Json.encodeToString(LargeFile.serializer(), tapped))
        assertFalse(AskAgain.isDue(again, have = 6, nowMs = now + 15 * minute - 1, isFirst = true), "at most once in 15 minutes, also after a start")
        assertTrue(AskAgain.isDue(again, have = 6, nowMs = now + 15 * minute, isFirst = true))
    }

    @Test
    fun whatHasNotBegunIsAskedForOnceADayAndOnceAfterAStart() {
        val tapped = AskAgain.asked(file(), have = 0, nowMs = now, isRound = false)
        assertFalse(AskAgain.isDue(tapped, 0, now + day - 1, isFirst = false))
        assertTrue(AskAgain.isDue(tapped, 0, now + day, isFirst = false))
        assertTrue(AskAgain.isDue(tapped, 0, now + 15 * minute, isFirst = true))
        assertFalse(AskAgain.isDue(tapped, 0, now + 15 * minute - 1, isFirst = true))
        assertFalse(AskAgain.isDue(tapped.copy(wanted = false), 0, now + 15 * minute, isFirst = true), "nobody tapped it")
        val work = LargeFileWork()
        assertFalse(work.wasAsked("a"))
        work.asks("a", now, isRound = true)
        assertTrue(work.wasAsked("a"))
    }

    @Test
    fun aContactThatNeverSendsAPieceIsAskedLessAndLess() {
        val (last, asked) = asksWithin(10 * day, AskAgain.asked(file(), have = 3, nowMs = now, isRound = false)) { 3 }
        assertEquals(listOf(15L, 15 + 60L, 15 + 60 + 360L, 15 + 60 + 360 + 1440L), asked.take(4))
        assertEquals(12, asked.size, "then once a day")
        // One new piece sets the pauses back.
        assertTrue(AskAgain.isDue(last, have = 4, nowMs = last.askedAtMs + 15 * minute, isFirst = false))
        assertEquals(1, AskAgain.asked(last, have = 4, nowMs = now, isRound = true).quietAsks)
    }

    @Test
    fun afterFiveFailuresInARowItWaitsAndTakesNoMoreOffers() {
        val work = LargeFileWork()
        assertEquals(listOf(2_000L, 4_000L, 6_000L, 8_000L, 10_000L), List(5) { work.brokeOff("a") })
        assertFalse(work.hasGivenUp("a"))
        assertNull(work.brokeOff("a"))
        assertTrue(work.hasGivenUp("a"))
        assertFalse(work.mayBeReady("a"), "the other phone can't start it again")
        assertFalse(work.hasGivenUp("b"))
        // Those that came right after each other don't make the pause longer.
        var file = AskAgain.asked(file(), have = 3, nowMs = now, isRound = true)
        repeat(5) { file = AskAgain.asked(file, have = 3, nowMs = now, isRound = false) }
        assertTrue(AskAgain.isDue(file, 3, now + 15 * minute, isFirst = false))
        work.isBetter("a")
        assertNotNull(work.brokeOff("a"))
    }

    @Test
    fun sayingReadyCountsOnceForEachQuestion() {
        val work = LargeFileWork()
        assertTrue(work.mayBeReady("a"))
        assertFalse(work.mayBeReady("a"))
        work.asks("a", now, isRound = false)
        assertFalse(work.mayBeReady("a"), "this question came from the last answer")
        work.asks("a", now, isRound = true)
        assertTrue(work.mayBeReady("a"))
    }

    @Test
    fun ofManyFilesOnlyThreeAreUnderWayAndAllGetTheirTurn() {
        var files = List(20) { AskAgain.asked(file("f$it"), have = 2, nowMs = now - it * minute, isRound = false) }
        val work = LargeFileWork()
        now += hour
        val got = mutableListOf<String>()
        // The first three never answer.
        val silent = setOf("f19", "f18", "f17")
        var most = 0
        repeat(60) {
            val underWay = work.underWay(now)
            for (next in AskAgain.next(files.filter { it.id !in underWay && it.id !in got }, underWay.size, now, { false }) { 2 }) {
                work.asks(next.id, now, isRound = true)
                files = files.map { if (it.id == next.id) AskAgain.asked(it, 2, now, isRound = true) else it }
            }
            most = maxOf(most, work.underWay(now).size)
            for (id in work.underWay(now) - silent) { got += id; work.isOver(id) }
            now += minute / 2
        }
        assertEquals(3, most)
        assertEquals(17, got.toSet().size, "the silent ones don't hold up the others")
    }

    @Test
    fun whatTheServersPassOnTomorrowWaitsForTomorrow() {
        val file = AskAgain.asked(file(), have = 0, nowMs = now, isRound = false).copy(laterAtMs = now + 5 * hour)
        assertFalse(AskAgain.isDue(file, 0, now + 5 * hour - 1, isFirst = true))
        assertTrue(AskAgain.isDue(file, 0, now + 5 * hour, isFirst = false))
        // A contact that always says later isn't asked more often than one that says nothing.
        var asked = 0
        var one = AskAgain.asked(file(), have = 3, nowMs = now, isRound = false)
        val began = now
        while (now - began < 10 * day) {
            now += minute
            one = one.copy(laterAtMs = now)
            if (AskAgain.isDue(one, 3, now, isFirst = false)) { one = AskAgain.asked(one, 3, now, isRound = true); asked++ }
        }
        assertEquals(12, asked)
    }

    @Test
    fun onMobileDataNothingUnopenedIsAskedFor() {
        val begun = file(wanted = false).copy(begun = true)
        assertFalse(begun.isAwaited(isMetered = true))
        assertTrue(begun.isAwaited(isMetered = false))
    }
}
