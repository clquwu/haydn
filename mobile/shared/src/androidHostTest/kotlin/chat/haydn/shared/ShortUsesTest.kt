package chat.haydn.shared

import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

class ShortUsesTest {
    private val second = 1_000L
    private val minute = 60 * second
    private val hour = 60 * minute
    private val day = 24 * hour

    /** Somebody who only ever opens the phone for 15 seconds, and what their server hears of the account. */
    private inner class Person(private val scope: TestScope, seed: Int, private val isEnded: Boolean = false, private val refuses: Boolean = false, private var dueChats: Int = 0) : ShortUses.Ways {
        val random = Random(seed)
        val uses = mutableListOf<Long>()
        val heard = mutableListOf<Pair<Long, String>>()
        val chatsAt = mutableListOf<Long>()
        private var locked = true
        private var process = newProcess()
        private var shortUses = newUses()
        private var due = emptyMap<String, Long>()

        var list = 0
        private var saved = 0
        private var nextSaveAtMs = 0L
        private var savedAtMs = 0L
        /** When it was fixed, and whether it went out. */
        val saves = linkedMapOf<Long, Boolean>()
        /** By number of the list. */
        val changedAt = mutableMapOf<Int, Long>()
        val savedAfter = mutableListOf<Long>()

        val arrivedAt = mutableListOf<Long>()
        private var seen = 0
        private var found: Pair<Int, Long>? = null
        private var requestsAtMs = 0L
        val seenAfter = mutableListOf<Long>()

        private fun now() = scope.currentTime
        private fun newProcess() = CoroutineScope(scope.backgroundScope.coroutineContext + Job(scope.backgroundScope.coroutineContext[Job]))
        private fun newUses() = ShortUses(process, ::now, random, { locked }, this)

        /** After a start, the servers are asked first. */
        private var knowsList = false
        private var savedList: Int? = null

        override suspend fun look(): List<OwnWork> {
            check(!locked)
            found?.let { (upTo, atMs) -> show(upTo, atMs) }
            found = null
            savedList?.let(::noteSaved)
            savedList = null
            nextSaveAtMs = SavePace.next(nextSaveAtMs, now(), random)
            saves.putIfAbsent(nextSaveAtMs, false)
            due = due.withDue(buildSet {
                if (now() >= requestsAtMs) add(OwnWork.REQUESTS)
                if (now() - savedAtMs >= SavePace.OVERDUE_MS) add(OwnWork.SAVE)
            }, now())
            return due.overdue(now())
        }

        override suspend fun nextSaveInMs() = nextSaveAtMs - now()

        override suspend fun signAhead(work: OwnWork, inMs: Long): ShortUses.Later? {
            check(!locked)
            if (work == OwnWork.SAVE) {
                val (upTo, atMs) = list to nextSaveAtMs
                if (!knowsList) return ShortUses.Later(inMs) { hear("asked for the list"); knowsList = true }
                return ShortUses.Later(atMs - now(), isRenewed = true) {
                    assertEquals(atMs, now(), "at the time that was fixed")
                    hear("sent")
                    saves[atMs] = true
                    arrive(upTo)
                    savedList = upTo
                }
            }
            if (work != OwnWork.REQUESTS || now() < requestsAtMs) return null
            return ShortUses.Later { hear("asked"); found = arrivedAt.size to now() }
        }

        override suspend fun work(on: OwnWork) {
            check(!locked)
            hear("$on")
            due = due.after(on, !refuses, now(), random)
            if (refuses) throw IOException("refused")
            when (on) {
                OwnWork.REQUESTS -> show(arrivedAt.size)
                OwnWork.SAVE -> { arrive(list); noteSaved(list) }
                OwnWork.USERNAME -> Unit
            }
        }

        override suspend fun oneChat() {
            check(!locked)
            if (dueChats > 0) {
                dueChats--
                chatsAt += now()
            }
        }

        /** The phone isn't used at night, so nobody could see anything then. */
        private fun awake(untilMs: Long) = untilMs / day * 16 * hour + (untilMs % day - 7 * hour - 30 * minute).coerceIn(0, 16 * hour)

        private fun arrive(upTo: Int) { for (n in changedAt.keys.filter { it <= upTo }) savedAfter += now() - changedAt.remove(n)!! }
        private fun noteSaved(upTo: Int) { saved = upTo; savedAtMs = now(); due = due - OwnWork.SAVE.name }

        private fun hear(what: String) { heard += now() to what }

        /** No server tells the phone that somebody asked, because the question for that never opens in so short a use. */
        private fun show(upTo: Int, askedAtMs: Long = now()) {
            requestsAtMs = nextRequestsAt(askedAtMs, random)
            due = due - OwnWork.REQUESTS.name
            // Nobody can see one before they use the phone.
            while (seen < upTo) { val at = arrivedAt[seen++]; seenAfter += awake(now()) - awake(uses.first { it + 12 * second >= at }) }
        }

        suspend fun use(onList: Boolean) {
            locked = false
            uses += now()
            shortUses.begins()
            if (onList) { list++; changedAt[list] = now() }
            delay(15 * second)
            locked = true
            if (isEnded) {
                process.cancel()
                process = newProcess()
                shortUses = newUses()
                knowsList = false
            }
        }

        /** Between half past seven and half past eleven. */
        suspend fun week(newContacts: Boolean = true) {
            repeat(7) { today ->
                val times = List(30) { today * day + 7 * hour + 30 * minute + random.nextLong(16 * hour / minute) * minute }.distinct().sorted()
                val contactIn = random.nextInt(times.size)
                val requests = List(3) { today * day + random.nextLong(day) }.sorted()
                scope.backgroundScope.launch { for (at in requests) { delay(at - now()); arrivedAt += now() } }
                for ((i, at) in times.withIndex()) { delay(at - now()); use(onList = newContacts && i == contactIn) }
                delay((today + 1) * day - now())
            }
        }
    }

    @Test
    fun whoOnlyUsesThePhoneForSecondsStillHasASavedListAndSeesRequests() {
        for (isEnded in listOf(false, true)) for (seed in 1..40) runTest {
            val person = Person(this, seed, isEnded)
            person.week()
            val what = "$seed, ended after each use: $isEnded"
            assertTrue(person.savedAfter.size >= 5, "$what: ${person.savedAfter.size}")
            // The first use of the next morning, and an hour. With an app that goes on, the next save has it.
            assertTrue(person.savedAfter.max() < if (isEnded) 26 * hour else 20 * hour, "$what: the list was saved after ${person.savedAfter.max() / minute} minutes")
            assertTrue(person.seenAfter.size >= 15, "$what: ${person.seenAfter.size}")
            assertTrue(person.seenAfter.max() < 9 * hour, "$what: a request was seen after ${person.seenAfter.max() / minute} minutes")

            val inUse = person.heard.filter { !it.second.startsWith("asked") && it.second != "sent" }
            for (at in person.uses) {
                val now = inUse.filter { it.first in at until at + 15 * second }
                assertTrue(now.size <= 1, "$what: only one thing in a use, $now")
                assertTrue(now.all { it.first - at >= 2 * second }, "$what: not at the unlock itself")
            }
            assertTrue(!isEnded || inUse.map { (at, _) -> at - person.uses.last { it <= at } }.distinct().size > inUse.size / 2, "$what: at random moments")
            // What was signed for later goes out on its own, so a use says nothing about it.
            if (!isEnded) {
                assertEquals(emptyList(), inUse, what)
                // Every time that was fixed, except when nobody used the phone since the last one.
                for ((atMs, isSent) in person.saves.entries.drop(1).filter { it.key < person.uses.last() }.map { it.toPair() }) {
                    val before = person.saves.keys.last { it < atMs }
                    // One that begins seconds before can still be in time for it, or not.
                    if (person.uses.any { it in before - 12 * second..before || it in atMs - 12 * second..atMs }) continue
                    assertEquals(person.uses.any { it in before until atMs }, isSent, "$what, ${atMs / minute}")
                }
                assertTrue(person.heard.count { it.second == "sent" } >= 7 * 2, what)
                assertTrue(person.heard.count { it.second == "asked" } >= 10)
            }
            assertTrue(inUse.size <= 7 * 6, "$what: ${inUse.size} times in a week")
        }
    }

    /** Otherwise it could count the uses, and compare them with the chats. */
    @Test
    fun aServerThatRefusesIsNotAskedInEachUse() = runTest {
        val person = Person(this, 3, isEnded = true, refuses = true)
        person.week()
        val times = person.heard.map { it.first }
        assertTrue(times.size in 7..7 * 20, "${times.size}")
        for ((work, all) in person.heard.groupBy { it.second }) all.zipWithNext { a, b -> assertTrue(b.first - a.first >= hour, "$work") }
    }

    /** Android can stop the app for hours. Then the time has passed, and somebody may just have unlocked the phone. */
    @Test
    fun whatWasSignedForAnotherTimeIsNotSentLate() = runTest {
        for (sleptMs in listOf(0L, 90 * second, 3 * minute, 5 * hour)) {
            var asked = 0
            var asleepMs = 0L
            val ways = object : ShortUses.Ways {
                override suspend fun look() = emptyList<OwnWork>()
                override suspend fun signAhead(work: OwnWork, inMs: Long) = if (work == OwnWork.REQUESTS) ShortUses.Later { asked++ } else null
                override suspend fun work(on: OwnWork) = Unit
            }
            val uses = ShortUses(backgroundScope, { currentTime + asleepMs }, Random(1), { false }, ways, pause = { delay(it); if (it < ShortUses.CHECK_MS) asleepMs = sleptMs })
            uses.begins()
            advanceTimeBy(2 * hour)
            assertEquals(if (sleptMs <= 2 * minute) 1 else 0, asked, "$sleptMs")
        }
    }

    @Test
    fun aNewUseHasItsOwnMoment() = runTest {
        for (seed in 1..50) {
            var lookedAtMs: Long? = null
            val ways = object : ShortUses.Ways {
                override suspend fun look(): List<OwnWork> { lookedAtMs = currentTime; return emptyList() }
                override suspend fun signAhead(work: OwnWork, inMs: Long): ShortUses.Later? = null
                override suspend fun work(on: OwnWork) = Unit
            }
            val uses = ShortUses(backgroundScope, { currentTime }, Random(seed), { false }, ways)
            uses.begins()
            advanceTimeBy(1_900L)
            uses.begins()
            val at = currentTime
            advanceTimeBy(minute)
            assertTrue(assertNotNull(lookedAtMs) - at in 2 * second..12 * second, "$seed")
        }
    }

    @Test
    fun onlyTheLongestOverdueIsDone() {
        val now = 100 * day
        fun due(vararg hours: Pair<OwnWork, Long>) = hours.associate { (work, ago) -> work.name to now - ago * hour }
        assertNull(due(OwnWork.REQUESTS to 1, OwnWork.SAVE to 0).overdue(now).firstOrNull())
        assertEquals(OwnWork.REQUESTS, due(OwnWork.REQUESTS to 4, OwnWork.SAVE to 2).overdue(now).firstOrNull())
        assertEquals(OwnWork.SAVE, due(OwnWork.REQUESTS to 3, OwnWork.SAVE to 12, OwnWork.USERNAME to 25).overdue(now).firstOrNull())
        // What isn't due any more is forgotten, and the rest keeps its time. After the clock was set back, that is now.
        val before = due(OwnWork.REQUESTS to 3, OwnWork.SAVE to -5)
        assertEquals(mapOf("SAVE" to now), before.withDue(setOf(OwnWork.SAVE), now))
        assertEquals(before.getValue("REQUESTS"), before.withDue(setOf(OwnWork.REQUESTS), now)["REQUESTS"])
        assertFalse(OwnWork.REQUESTS.name in before.after(OwnWork.REQUESTS, isDone = true, now))
        val failed = before.after(OwnWork.REQUESTS, isDone = false, now)
        assertNull(failed.overdue(now + hour - 1).firstOrNull())
        assertEquals(OwnWork.REQUESTS, failed.overdue(now + 3 * hour).firstOrNull())
    }

    @Test
    fun leavingResignsAWaitingSaveAtTheSameFixedTimeAndDeletionDropsTheOldOne() = runTest {
        val fixedAt = 2 * hour
        var list = 1
        var locked = false
        var failSign = false
        var signedCount = 0
        val sent = mutableListOf<Pair<Long, Int>>()
        val ways = object : ShortUses.Ways {
            override suspend fun look(): List<OwnWork> = emptyList()
            override suspend fun nextSaveInMs(): Long = fixedAt - currentTime
            override suspend fun signAhead(work: OwnWork, inMs: Long): ShortUses.Later? {
                if (work != OwnWork.SAVE) return null
                signedCount++
                if (failSign) throw IOException("cannot sign")
                val version = list
                return ShortUses.Later(fixedAt - currentTime, isRenewed = true) { sent += currentTime to version }
            }
            override suspend fun work(on: OwnWork) = Unit
        }
        val uses = ShortUses(backgroundScope, { currentTime }, Random(1), { locked }, ways)
        uses.begins()
        advanceTimeBy(15 * second)
        assertEquals(1, signedCount)

        // Leaving after 15 seconds signs nothing.
        list = 2
        uses.signsSaveAgain()
        advanceTimeBy(15 * second)
        assertEquals(1, signedCount)

        // Leaving after 5 minutes re-signs with the newer list and sends only once at the fixed time.
        advanceTimeBy(5 * minute)
        uses.signsSaveAgain()
        advanceTimeBy(fixedAt - currentTime + minute)
        assertEquals(2, signedCount)
        assertEquals(listOf(fixedAt to 2), sent)

        // After a deletion, the old save never goes out even if the phone is locked or signing fails.
        for (mode in listOf("locked", "failSign")) {
            val nextFixed = currentTime + 2 * hour
            var v = 1
            var isLocked = false
            var fails = false
            val out = mutableListOf<Pair<Long, Int>>()
            val w = object : ShortUses.Ways {
                override suspend fun look(): List<OwnWork> = emptyList()
                override suspend fun nextSaveInMs(): Long = nextFixed - currentTime
                override suspend fun signAhead(work: OwnWork, inMs: Long): ShortUses.Later? {
                    if (work != OwnWork.SAVE) return null
                    if (fails) throw IOException("boom")
                    val snap = v
                    return ShortUses.Later(nextFixed - currentTime, isRenewed = true) { out += currentTime to snap }
                }
                override suspend fun work(on: OwnWork) = Unit
            }
            val u = ShortUses(backgroundScope, { currentTime }, Random(1), { isLocked }, w)
            u.begins()
            advanceTimeBy(15 * second)
            v = 2
            if (mode == "locked") isLocked = true else fails = true
            u.signsSaveAgain(hasDeleted = true)
            advanceTimeBy(3 * hour)
            assertTrue(out.isEmpty(), mode)
        }
    }

    @Test
    fun aRestoredChatGoesOnInEachFreeUse() {
        for (isEnded in listOf(false, true)) for (seed in 1..40) runTest {
            val person = Person(this, seed, isEnded, dueChats = 30)
            person.week(newContacts = false)
            val what = "$seed, ended after each use: $isEnded"
            assertEquals(30, person.chatsAt.size, what)
            assertTrue(person.chatsAt.max() - person.uses.first() < 3 * day, "$what: took ${(person.chatsAt.max() - person.uses.first()) / hour}h")
            val inUse = person.heard.filter { !it.second.startsWith("asked") && it.second != "sent" }
            for (at in person.uses) {
                val c = person.chatsAt.count { it in at until at + 15 * second }
                val w = inUse.count { it.first in at until at + 15 * second }
                assertTrue(c <= 1, "$what: $c chats in one use")
                assertTrue(c == 0 || w == 0, "$what: chat and real account work in same use")
            }
        }
    }
}
