package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

/** Whatever else a round does may fail or never end. Messages in other chats are shown all the same. */
@OptIn(ExperimentalCoroutinesApi::class)
class MessagesFirstTest {
    private val others = listOf("contact list", "backup", "vouchers", "removed phone", "usernames", "invites", "next account", "chat servers", "groups")

    /** One phone with a turn that only one can have, as in the app. */
    private class Phone(private val time: TestScope) {
        val turn = Mutex()
        val way = GivingWay()
        val waiting = mutableListOf<String>()
        val shown = mutableMapOf<String, Long>()
        val issues = mutableListOf<String>()
        val ran = mutableListOf<String>()

        suspend fun readWaiting() {
            if (waiting.isEmpty()) return
            val request = way.request()
            turn.withLock {
                request.end()
                waiting.forEach { shown[it] = time.currentTime }
                waiting.clear()
            }
        }

        /** Like a request to a server that never answers. It ends after [seconds], or when somebody needs the turn. */
        suspend fun hang(seconds: Int = 60) {
            repeat(seconds * 10) {
                delay(100)
                if (way.mustStop()) throw GaveWayException()
            }
            throw java.io.IOException("no answer")
        }

        suspend fun round(steps: List<suspend () -> Unit>, tries: Int = 3) = withLooksBeside(look = { readWaiting() }) {
            runSteps(steps, way, { step -> turn.withLock { step() } }, issues, tries) { true }
        }
    }

    @Test
    fun whateverFailsTheNextOnesStillRun() = runTest {
        for (bad in others) {
            val phone = Phone(this)
            assertTrue(phone.round(others.map { name -> suspend { if (name == bad) error("refused") else phone.ran += name } }))
            assertEquals(others - bad, phone.ran, "after $bad failed")
            assertEquals(1, phone.issues.size)
        }
    }

    @Test
    fun whateverHangsMessagesAreShown() = runTest {
        for (bad in others) {
            val phone = Phone(this)
            val began = currentTime
            launch { delay(4_000); phone.waiting += "hello" }
            phone.round(others.map { name -> suspend { if (name == bad) phone.hang() else phone.ran += name } })
            val tookMs = phone.shown.getValue("hello") - began - 4_000
            assertTrue(tookMs <= 1_000, "$tookMs ms while $bad hangs")
            assertEquals(others - bad, phone.ran, "the others still run")
        }
    }

    @Test
    fun evenIfAllOfThemHang() = runTest {
        val phone = Phone(this)
        val came = mutableMapOf<String, Long>()
        val chatting = launch { repeat(20) { delay(7_000); came["$it"] = currentTime; phone.waiting += "$it" } }
        phone.round(others.map { suspend { phone.hang() } })
        chatting.cancel()
        assertTrue(phone.shown.size >= 15, "${phone.shown.size}")
        for ((name, at) in phone.shown) assertTrue(at - came.getValue(name) <= 1_000, "$name came after ${at - came.getValue(name)} ms")
    }

    @Test
    fun aStepThatGaveWayRunsAgainAndIsNoFailure() = runTest {
        val phone = Phone(this)
        var runs = 0
        launch { delay(4_000); phone.waiting += "hello" }
        phone.round(listOf(suspend { if (++runs == 1) phone.hang() }))
        assertEquals(2, runs)
        assertEquals(emptyList(), phone.issues)
    }

    @Test
    fun anotherAccountEndsTheRound() = runTest {
        var there = true
        val ran = mutableListOf<Int>()
        val turn: suspend (suspend () -> Unit) -> Unit = { it() }
        assertFalse(runSteps(listOf(suspend { ran += 1; there = false }, suspend { ran += 2 }), GivingWay(), turn, mutableListOf(), 3) { there })
        assertEquals(listOf(1), ran)
    }

    @Test
    fun aQuickRoundReadsNothingBeside() = runTest {
        var looks = 0
        withLooksBeside(look = { looks++ }) { delay(SLOW_AFTER_MS - 1) }
        assertEquals(0, looks)
        assertEquals(SLOW_AFTER_MS - 1, currentTime, "and nobody waits for the next look")
        runCatching { withLooksBeside(look = { error("no connection") }) { delay(10_000); error("the round failed") } }
        assertEquals(SLOW_AFTER_MS + 9_999, currentTime)
    }

    @Test
    fun aSilentServerDoesNotHoldUpWhatTheOthersSaid() = runTest {
        val heard = mutableListOf<Pair<Long, Map<String, Int>>>()
        val all = askTogether(listOf("quick", "refuses", "silent"), { server ->
            when (server) { "quick" -> 7; "refuses" -> throw java.io.IOException("no"); else -> { delay(17_000); null } }
        }, soFar = { heard += currentTime to it })
        assertEquals(listOf(OTHERS_ANSWER_WITHIN_MS to mapOf("quick" to 7)), heard)
        assertEquals(mapOf("quick" to 7, "refuses" to null, "silent" to null), all)

        heard.clear()
        askTogether(listOf(1, 2), { it }, soFar = { heard += 0L to emptyMap() })
        assertEquals(0, heard.size, "all answered, so nobody has to begin early")
    }

    @Test
    fun aSlowChatComesLast() {
        assertEquals(listOf("a", "c", "b", "d"), slowOnesLast(listOf("a", "b", "c", "d")) { it == "b" || it == "d" })
    }

    @Test
    fun marksOnlyGrow() {
        fun mark(number: Long, since: String = "s") = ChangeMark("server", since, number)
        val now = mapOf("a" to mark(5), "b" to mark(5), "c" to mark(5), "d" to mark(5))
        val before = mapOf("a" to mark(7), "b" to mark(3), "c" to mark(9, since = "before it restarted"))
        assertEquals(listOf(7L, 5L, 5L, 5L), now.withNewer(before).values.map { it.number })
    }

    @Test
    fun computingStopsForAMessageAndGoesOnLater() = runTest {
        val works = AccountWorks()
        val account = "07".repeat(32)
        val stopped = runCatching { works.compute(account, 5, mustStop = { true }) }
        assertTrue(stopped.exceptionOrNull() is GaveWayException, "${stopped.exceptionOrNull()}")
        val parts = works.compute(account, 5)!!.chunked(8)
        assertEquals(4, parts.size)
        parts.forEachIndexed { place, number -> assertTrue(isGood(account, place, number), "part $place") }
    }

    @Test
    fun aRoundThatBreaksOffHasFailedAndNothingElseEnds() = runTest {
        val cutOff = IllegalStateException("reopen via load() required")
        assertSame(cutOff, orFailure<Unit> { throw cutOff }.exceptionOrNull())
        assertEquals(7, orFailure { Result.success(7) }.getOrThrow())
        assertFailsWith<CancellationException> { orFailure<Unit> { throw CancellationException("closed") } }
    }
}
