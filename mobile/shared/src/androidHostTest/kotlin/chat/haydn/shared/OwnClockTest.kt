package chat.haydn.shared

import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

class OwnClockTest {
    /** A phone with one server, and everything that the server hears of the real account: the time, and what it was. */
    private inner class Phone(private val scope: TestScope, seed: Int) {
        val heard = mutableListOf<Pair<Long, String>>()
        private val held = mutableListOf<Pair<CompletableDeferred<ChangeReply>, () -> Long>>()
        var newsMark = 1L
        var listMark = 7L
        var locked = false
        /** Something that a person waits for. */
        var urgent = false
        /** Looks at usernames now and then, whether there is news or not. */
        var isDue = { false }
        var inVain = 0
        private var looked = 0L
        private val random = Random(seed)
        private fun now() = scope.currentTime

        private suspend fun answer(question: ChangeQuestion): ChangeReply {
            val current = { if (question.list != null) listMark else newsMark }
            val mark = current()
            if (question.marks == listOf(mark)) return CompletableDeferred<ChangeReply>().also { held += it to current }.await()
            if (question.list != null || question.names == listOf("name")) heard += now() to if (question.list != null) "list" else "news"
            return ChangeReply("s", listOf(mark), waits = true)
        }

        val watch = RecordWatch(scope.backgroundScope, ::now, random, { random.nextLong(OwnClock.START_AFTER_MS, OwnClock.START_WITHIN_MS) }) { _, question -> answer(question) }
        val news = StandingQuestions(scope.backgroundScope, unusedMs = 180_000L) { _, question -> answer(question) }
        val clock: OwnClock = OwnClock(
            scope.backgroundScope, ::now, random,
            keepOpen = { mayAsk ->
                watch.watch("a", listOf("me"), 1, renews = mayAsk)
                if (watch.isOpen("a", "me")) news.marksOf("a", listOf(listOf("name")))
            },
            turn = {
                val mark = news.newest("a")["name"]?.number
                if (locked) inVain++
                else if (mark != null && mark != looked || isDue()) { heard += now() to "signed"; mark?.let { looked = it } }
            },
            isUrgent = { urgent }, isLocked = { locked },
            listen = { news.eachChange { if (news.newest("a")["name"]?.number.let { it != null && it != looked }) clockNews() } },
        )
        private fun clockNews() = clock.hasNews()

        /** All that the open app does for a message. */
        fun message() = clock.touch()

        fun breakOff() {
            held.toList().forEach { (it, _) -> it.completeExceptionally(IOException("another network")) }
            held.clear()
        }

        fun change(news: Long = newsMark, list: Long = listMark) {
            newsMark = news
            listMark = list
            held.toList().also { held.clear() }.forEach { (it, mark) -> it.complete(ChangeReply("s", listOf(mark()), waits = true)) }
        }
    }

    /** The open app syncs all the time, also without a message. */
    private fun TestScope.open(phone: Phone, forMs: Long) = backgroundScope.launch {
        val until = currentTime + forMs
        while (currentTime < until) { phone.clock.touch(); delay(30_000) }
    }

    @Test
    fun nothingIsHeardOfTheAccountWithinAMinuteOfAStartAnUnlockOrAnotherNetwork() {
        for (seed in 1..40) runTest {
            val phone = Phone(this, seed)
            open(phone, 20 * 60_000L)
            advanceTimeBy(20 * 60_000L)
            assertTrue(phone.heard.first().first >= 60_000L, "$seed: ${phone.heard}")
            assertTrue(phone.heard.map { it.second }.containsAll(listOf("list", "news", "signed")), "$seed: ${phone.heard}")
            // Long in the pocket, with nobody watching. Then it is unlocked.
            advanceTimeBy(30 * 60_000L)
            val unlockedAt = currentTime
            open(phone, 60 * 60_000L)
            advanceTimeBy(10 * 60_000L)
            assertTrue(phone.heard.none { it.first in unlockedAt until unlockedAt + 60_000L }, "$seed: $unlockedAt ${phone.heard}")
            assertTrue(phone.heard.any { it.first > unlockedAt }, "it comes back to it: ${phone.heard}")
            val switchedAt = currentTime
            phone.breakOff()
            advanceTimeBy(10 * 60_000L)
            // Only what was planned long ago can come then: the list said again.
            assertTrue(phone.heard.none { it.first in switchedAt until switchedAt + 60_000L && it.second != "list" }, "$seed: $switchedAt ${phone.heard}")
        }
    }

    /** Ten messages change nothing at all: with the same luck, everything happens at the same millisecond as without them. */
    @Test
    fun messagesStartNothing() {
        fun times(seed: Int, messages: Boolean): List<Pair<Long, String>> {
            lateinit var heard: List<Pair<Long, String>>
            runTest {
                val phone = Phone(this, seed)
                open(phone, 3 * 3_600_000L)
                if (messages) backgroundScope.launch { repeat(10) { delay(7 * 60_000L + 1_234L * it); phone.message() } }
                advanceTimeBy(3 * 3_600_000L)
                heard = phone.heard.toList()
            }
            return heard
        }
        for (seed in 1..20) assertEquals(times(seed, messages = false), times(seed, messages = true))
    }

    /** The closed app syncs once and then waits for news, sometimes for hours. The message that ends this starts nothing. */
    @Test
    fun theClosedAppKeepsItGoing() = runTest {
        val phone = Phone(this, 4)
        val messages = mutableListOf<Long>()
        backgroundScope.launch { while (true) { phone.message(); messages += currentTime; phone.clock.whileWaiting { delay(47 * 60_000L) } } }
        advanceTimeBy(10 * 60_000L)
        val signed = phone.heard.count { it.second == "signed" }
        assertEquals(1, signed)
        advanceTimeBy(5 * 3_600_000L)
        assertEquals(signed, phone.heard.count { it.second == "signed" })
        assertEquals(1, phone.heard.count { it.second == "news" }, "that question stayed open: ${phone.heard}")
        for (at in messages.drop(1)) assertTrue(phone.heard.none { it.first in at until at + 60_000L && it.second != "list" }, "$at ${phone.heard}")
        assertEquals(0, phone.clock.activeSinceMs)
        phone.change(news = 2)
        advanceTimeBy(1_000L)
        assertEquals(signed + 1, phone.heard.count { it.second == "signed" })
    }

    /** For only two minutes, so the clock goes on meanwhile. Something is due all the time, and news comes too. */
    @Test
    fun whatIsDueWhileThePhoneIsLockedWaitsSomeMinutesAfterTheUnlock() {
        for (seed in 1..40) runTest {
            val phone = Phone(this, seed)
            open(phone, 3_600_000L)
            advanceTimeBy(15 * 60_000L)
            phone.isDue = { true }
            for (round in 1..5) {
                phone.locked = true
                val lockedAt = currentTime
                advanceTimeBy(60_000L)
                phone.change(news = 10L + round)
                advanceTimeBy(60_000L)
                phone.locked = false
                val unlockedAt = currentTime
                assertTrue(phone.heard.none { it.first > lockedAt && it.second == "signed" }, "$seed: $lockedAt ${phone.heard}")
                advanceTimeBy(7 * 60_000L)
                val signed = phone.heard.filter { it.first >= unlockedAt && it.second == "signed" }
                assertTrue(signed.isNotEmpty() && signed.first().first >= unlockedAt + 60_000L, "$seed: $unlockedAt $signed")
            }
            assertEquals(0, phone.inVain, "nothing can be signed then")
        }
    }

    @Test
    fun whatAPersonWaitsForIsDoneRightAfterTheUnlock() = runTest {
        val phone = Phone(this, 5)
        open(phone, 3_600_000L)
        advanceTimeBy(15 * 60_000L)
        phone.locked = true
        phone.urgent = true
        phone.isDue = { phone.urgent }
        advanceTimeBy(2 * 60_000L)
        assertEquals(0, phone.inVain)
        phone.locked = false
        val unlockedAt = currentTime
        advanceTimeBy(51_000L)
        assertTrue(phone.heard.any { it.first >= unlockedAt && it.second == "signed" })
    }

    /** A server can refuse something for ever, for example to remove a username. It must not hear of the account all day. */
    @Test
    fun whatKeepsFailingIsTriedLessAndLessOften() {
        for (seed in 1..20) {
            var now = 5L
            val own = OwnMemory({ now }, Random(seed))
            fun mark(number: Long) = ChangeMark("a", "1", number)
            fun fails() = own.looked(finished = false, mapOf("a" to mark(1)))
            fun waited(): Long {
                val from = now
                while (!own.isTimeToTry("a", mark(1))) now += 1_000
                assertTrue(own.isTimeToLook() && own.isTimeToTry())
                return now - from
            }
            assertTrue(own.isTimeToTry())
            fails()
            assertFalse(own.isTimeToLook() || own.isTimeToLookBlind())
            assertTrue(own.isTimeToTry("a", mark(2)), "something new is looked at right away")
            assertTrue(own.isTimeToTry("b", mark(1)), "also from another server")
            assertTrue(waited() in 60_000L..121_000L)
            // 16 hours of use.
            val end = now + 16 * 3_600_000L
            var tried = 0
            while (now < end) { fails(); waited(); tried++ }
            assertTrue(tried in 10..25, "$tried")

            // Once it worked, whatever the user asks for next is tried at once.
            own.looked(finished = true, mapOf("a" to mark(1)))
            assertTrue(own.isTimeToTry())
            assertFalse(own.isTimeToLook())
            fails()
            assertTrue(waited() in 60_000L..121_000L, "and it starts again")
            fails()
            own.forget()
            assertTrue(own.isTimeToTry() && own.isTimeToLook())
        }
    }

    @Test
    fun requestsAreLookedForAfterNewsOrSomeHours() {
        val own = OwnMemory({ 0 }, Random(1))
        assertFalse(own.hasNewsOfRequests(), "after a start nothing is known, so only the time counts")
        own.marks["a"] = ChangeMark("a", "1", 1)
        assertTrue(own.hasNewsOfRequests())
        own.sawRequests(own.marks.toMap())
        assertFalse(own.hasNewsOfRequests())
        own.marks["a"] = ChangeMark("a", "1", 2)
        assertTrue(own.hasNewsOfRequests())

        val hour = 3_600_000L
        val now = 100 * hour
        assertTrue(PersistedBetaBundle().isTimeForRequests(now))
        for (seed in 1..50) {
            val looked = PersistedBetaBundle(requestsDueAtMs = nextRequestsAt(now, Random(seed)))
            assertFalse(looked.isTimeForRequests(now + hour - 1))
            assertTrue(looked.isTimeForRequests(now + 3 * hour))
            assertTrue(looked.isTimeForRequests(now - 5 * hour), "the clock was set back")
        }
    }

    @Test
    fun whatAServerReportsIsLookedAtAtOnce() = runTest {
        val phone = Phone(this, 3)
        open(phone, 3_600_000L)
        advanceTimeBy(15 * 60_000L)
        val signed = phone.heard.count { it.second == "signed" }
        phone.change(news = 2)
        advanceTimeBy(1_000L)
        assertEquals(signed + 1, phone.heard.count { it.second == "signed" })
    }

    /** The questions stay open, so nothing has to begin when it is unlocked. What came meanwhile waits for its own time. */
    @Test
    fun aLockedPhoneListensButSignsNothing() = runTest {
        val phone = Phone(this, 5)
        open(phone, 10 * 60_000L)
        advanceTimeBy(10 * 60_000L)
        val locked = backgroundScope.launch { phone.clock.whileLocked() }
        val before = phone.heard.size
        advanceTimeBy(2 * 3_600_000L)
        assertEquals(before, phone.heard.size)
        assertTrue(phone.watch.isOpen("a", "me"))
        phone.change(news = 2)
        advanceTimeBy(3_600_000L)
        assertTrue(phone.heard.none { it.second == "signed" && it.first > 10 * 60_000L })
        locked.cancel()
        val unlockedAt = currentTime
        open(phone, 3_600_000L)
        advanceTimeBy(60_000L)
        assertTrue(phone.heard.none { it.first >= unlockedAt }, "${phone.heard}")
        advanceTimeBy(5 * 60_000L)
        assertTrue(phone.heard.any { it.second == "signed" && it.first >= unlockedAt }, "${phone.heard}")
    }

    @Test
    fun itStopsWhenNobodyLooksForMessagesAnyMore() = runTest {
        val phone = Phone(this, 6)
        open(phone, 10 * 60_000L)
        advanceTimeBy(30 * 60_000L)
        val before = phone.heard.size
        assertFalse(phone.watch.isOpen("a", "me"))
        advanceTimeBy(5 * 3_600_000L)
        assertEquals(before, phone.heard.size)
    }

    @Test
    fun aWrongMarkOnlyCountsOnce() {
        var now = 0L
        val vain = VainMarks { now }
        assertFalse(vain.isVain("a", "me", mark = 9, has = 7))
        vain.note("a", "me", mark = 9, had = 7)
        assertTrue(vain.isVain("a", "me", mark = 9, has = 7))
        assertFalse(vain.isVain("a", "me", mark = 10, has = 7), "a phone was removed")
        assertFalse(vain.isVain("a", "me", mark = 9, has = 8), "this phone has another list by now")
        assertFalse(vain.isVain("b", "me", mark = 9, has = 7), "another server says so too")
        // That one says nothing about the list, so it is asked again, but not before each message.
        vain.note("a", "me", mark = 0, had = 7)
        assertTrue(vain.isVain("a", "me", mark = 0, has = 7))
        now = 5 * 60_000L
        assertFalse(vain.isVain("a", "me", mark = 0, has = 7))
    }

    @Test
    fun theListHasToBeConfirmedAgainAfterAWhile() {
        var now = 0L
        val own = OwnMemory({ now }, Random(1))
        assertFalse(own.isListConfirmed(activeSinceMs = null))
        assertTrue(own.isListConfirmed(activeSinceMs = 0), "the clock comes to it in some minutes")
        now = RecordWatch.OLDEST_MS + 1
        assertFalse(own.isListConfirmed(activeSinceMs = 0), "it didn't")
        own.confirmed()
        assertTrue(own.isListConfirmed(activeSinceMs = 0))
        own.confirmed(ageMs = RecordWatch.OLDEST_MS + 1)
        assertTrue(own.isListConfirmed(activeSinceMs = 0), "an older answer takes nothing away")
        now *= 2
        assertFalse(own.isListConfirmed(activeSinceMs = 0))
    }
}
