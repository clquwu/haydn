package chat.haydn.shared

import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class RecordWatchTest {
    /** Answers like changes.rs: at once, unless the mark is the one that the phone knows. */
    private class Relay(var marks: Map<String, Long>) {
        val asked = mutableListOf<ChangeQuestion>()
        val times = mutableListOf<Long>()
        val held = HashMap<String, CompletableDeferred<ChangeReply>>()
        var isDown = false
        /** It answers, but not to the question. */
        var hasNoMarks = false

        suspend fun answer(question: ChangeQuestion, now: Long): ChangeReply {
            asked += question
            times += now
            if (isDown) throw IOException("down")
            val account = question.list ?: return ChangeReply("s", question.names.map { 0L })
            if (hasNoMarks) return ChangeReply("s", emptyList())
            val mark = marks[account] ?: 1L
            if (question.marks != listOf(mark)) return ChangeReply("s", listOf(mark), waits = true)
            return CompletableDeferred<ChangeReply>().also { held[account] = it }.await()
        }

        fun change(account: String, mark: Long) {
            marks = marks + (account to mark)
            held.remove(account)?.complete(ChangeReply("s", listOf(mark), waits = true))
        }

        fun breakOff() {
            isDown = true
            held.values.toList().forEach { it.completeExceptionally(IOException("broken")) }
            held.clear()
        }
    }

    private fun TestScope.watchOf(relay: Relay) = RecordWatch(backgroundScope, { currentTime }, Random(5)) { _, question -> relay.answer(question, currentTime) }

    private val people = listOf("me", "bob", "eve")
    private fun relay() = Relay(mapOf("me" to 10L, "bob" to 20L, "eve" to 30L))

    @Test
    fun aSendAsksNothingWhileTheMarksAreFresh() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        watch.heard("a")
        val before = relay.asked.size
        repeat(20) {
            assertEquals(listOf<Long?>(10, 20), listOf(watch.markNow("a", "me"), watch.markNow("a", "bob")))
            advanceTimeBy(500)
        }
        assertEquals(before, relay.asked.size)
        // Nothing came for a while: one question about nothing for all of them, and none about a person.
        advanceTimeBy(20_000)
        val both = listOf(async { watch.markNow("a", "me") }, async { watch.markNow("a", "bob") }).map { it.await() }
        assertEquals(listOf<Long?>(10, 20), both)
        assertEquals(before + 1, relay.asked.size)
        assertTrue(relay.asked.last().let { it.list == null && it.names.single() !in people && it.waitSeconds == null })
    }

    @Test
    fun noQuestionIsAboutTwoPeopleAndTheyDontBeginTogether() = runTest {
        val relay = Relay((1..30).associate { "p$it" to it + 100L })
        val watch = watchOf(relay)
        watch.watch("a", relay.marks.keys.toList(), 60)
        advanceTimeBy(61_000)
        val about = relay.asked.filter { it.list != null }
        assertEquals(30, about.map { it.list }.distinct().size)
        assertTrue(about.all { it.names.isEmpty() && it.marks.size <= 1 })
        val began = relay.asked.zip(relay.times).groupBy({ it.first.list }, { it.second }).values.map { it.min() }
        assertTrue(began.max() - began.min() > 30_000, "$began")
        assertTrue(began.groupBy { it / 1_000 }.values.all { it.size <= 5 }, "$began")
    }

    /** Bob is new, and his time comes while the phone is locked: nothing calls [RecordWatch.watch], and the others' questions have ended. */
    @Test
    fun aNewContactIsAskedAboutAtThePlannedTimeAndNotAtTheNextUnlock() = runTest {
        for (sleepsAt in listOf(null, 100_000L)) {
            val relay = relay()
            var slept = 0L
            val start = currentTime
            fun now() = currentTime - start + slept
            var planned: Long? = 300_000L
            val watch = RecordWatch(backgroundScope, ::now, Random(5), awaitTurn = { delay(4_000) },
                plannedAtMs = { _, account -> planned.takeIf { account == "bob" } }) { _, question -> relay.answer(question, now()) }
            fun times(who: String) = relay.asked.zip(relay.times).filter { (question, _) -> question.list == who && question.waitSeconds != null && question.marks.isEmpty() }.map { it.second }
            watch.watch("a", people, 60)
            advanceTimeBy(sleepsAt ?: 100_000L)
            assertTrue(times("bob").isEmpty())
            assertEquals(1, times("eve").size)
            // In deep sleep the clock goes on, and what waits doesn't. The phone only wakes up for moments.
            if (sleepsAt != null) repeat(20) { slept += 95_000; advanceTimeBy(5_000) }
            advanceTimeBy(300_000)
            val first = times("bob").single()
            assertTrue(first in 300_000L..if (sleepsAt == null) 300_000L else 400_000L, "$first")
            assertFalse(watch.isOpen("a", "eve"), "the others end as before")
            assertTrue(watch.isOpen("a", "bob"))
            runCurrent()
            assertTrue(watch.provenAgeMs("a", "bob") < RecordWatch.OLDEST_MS, "said again while the phone was locked")
            val before = relay.asked.count { it.list == "bob" }
            // The unlock, which may plan another time, and a message to him.
            planned = now() + 60_000
            watch.heard("a")
            watch.watch("a", people, 60)
            assertEquals(20L, watch.markNow("a", "bob"))
            runCurrent()
            assertEquals(before, relay.asked.count { it.list == "bob" }, "neither the unlock nor a message asks about him")
            advanceTimeBy(61_000)
            assertEquals(1, times("bob").size, "nothing begins then")
            assertEquals(2, times("eve").size)
            // Once he isn't new any more, his question ends with the others.
            planned = null
            watch.watch("a", people, 60)
            advanceTimeBy(181_000)
            assertFalse(watch.isOpen("a", "bob"))
        }
    }

    @Test
    fun aPlannedQuestionOutlivesAConnectionThatItHasNotUsedYet() = runTest {
        val relay = relay()
        val watch = RecordWatch(backgroundScope, { currentTime }, Random(5), plannedAtMs = { _, account -> 300_000L.takeIf { account == "bob" } }) { _, question -> relay.answer(question, currentTime) }
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        relay.breakOff()
        runCurrent()
        assertFalse(watch.isOpen("a", "eve"))
        relay.isDown = false
        advanceTimeBy(300_000)
        assertEquals(300_000L, relay.times[relay.asked.indexOfFirst { it.list == "bob" }])
        assertTrue(watch.isOpen("a", "bob"))
        // It failed while the phone was locked: the unlock plans another time, and it waits for that.
        relay.breakOff()
        runCurrent()
        relay.isDown = false
        val before = relay.asked.count { it.list == "bob" }
        assertFalse(watch.isOpen("a", "bob"))
        advanceTimeBy(300_000)
        assertEquals(before, relay.asked.count { it.list == "bob" })
        watch.stop()
    }

    @Test
    fun aTimeThatWasPlannedAnewIsWaitedFor() = runTest {
        val relay = relay()
        var planned = -100_000L
        val watch = RecordWatch(backgroundScope, { currentTime }, Random(5), plannedAtMs = { _, account -> planned.takeIf { account == "bob" && currentTime !in planned..planned + 60_000 } }) { _, question -> relay.answer(question, currentTime) }
        watch.watch("a", people, 60)
        runCurrent()
        planned = 150_000
        advanceTimeBy(149_000)
        assertEquals(setOf("me", "eve"), relay.asked.mapNotNull { it.list }.toSet())
        advanceTimeBy(2_000)
        assertEquals(150_000L, relay.times[relay.asked.indexOfFirst { it.list == "bob" }])
    }

    @Test
    fun aChangedListIsKnownAtOnce() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        val heard = async { watch.awaitMark("a") { account, mark -> account == "bob" && mark != 20L } }
        runCurrent()
        assertFalse(heard.isCompleted)
        relay.change("bob", 21)
        runCurrent()
        assertTrue(heard.isCompleted)
        assertEquals(21, watch.markNow("a", "bob"))
        assertFalse(saySame(listOf(21L), 20L), "it has to be fetched")
        assertEquals(10, watch.markNow("a", "me"), "and nobody else's")
    }

    /** What happens before each message, with the lists that [fetched] says were asked for. */
    private suspend fun RecordWatch.beforeSending(have: Map<String, Long>, fetched: MutableList<String>, fetch: suspend (String) -> Unit) {
        suspend fun get(who: String) { assertTrue(fetched.lastOrNull() != "$who begins"); fetched += "$who begins"; fetch(who); fetched += who }
        for (who in listOf("me", "bob")) if (!saySame(listOf(markNow("a", who)), have.getValue(who))) get(who)
    }

    @Test
    fun aRemovedPhoneStopsTheChatBeforeTheNextMessage() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        val have = mutableMapOf("me" to 10L, "bob" to 20L)
        fun chat(id: String, who: String, phone: String) = id to ConversationCryptoMeta(id, true, "", "", who, me = ChatAccount("cc", "dd", "{}", "n", 0), peerDeviceIdHex = phone, peerSide = "side")
        val chats = PersistedBetaBundle(conversationMeta = mapOf(chat("1", "bob", "old phone"), chat("2", "bob", "new phone"), chat("3", "eve", "old phone")))
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        val fetched = mutableListOf<String>()
        var stopped = emptySet<String>()
        suspend fun send() = watch.beforeSending(have, fetched) { who ->
            stopped = chats.chatsStoppedBy(who, setOf("new phone"))
            have[who] = relay.marks.getValue(who)
        }
        send()
        assertEquals(emptyList<String>(), fetched, "nobody hears that a message goes out")
        relay.change("bob", 21)
        runCurrent()
        send()
        assertEquals(listOf("bob begins", "bob"), fetched, "and not the user's own")
        assertEquals(setOf("1"), stopped)
        send()
        assertEquals(2, fetched.size)
    }

    @Test
    fun withoutAnAnswerBothAreFetchedOneAfterTheOther() = runTest {
        val relay = relay().also { it.isDown = true }
        val fetched = mutableListOf<String>()
        watchOf(relay).beforeSending(mapOf("me" to 10L, "bob" to 20L), fetched) { kotlinx.coroutines.delay(200) }
        assertEquals(listOf("me begins", "me", "bob begins", "bob"), fetched)
    }

    @Test
    fun aBrokenConnectionSaysNothing() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        relay.breakOff()
        runCurrent()
        assertNull(watch.markNow("a", "bob"))
        assertEquals(20, watch.markLately("a", "bob"), "enough where nothing is sent")
        advanceTimeBy(RecordWatch.OLDEST_MS + 1)
        assertNull(watch.markLately("a", "bob"))
        // It was removed meanwhile. The first question after that is answered at once.
        relay.isDown = false
        relay.marks = relay.marks + ("bob" to 22L)
        assertEquals(22, watch.markNow("a", "bob"))
    }

    @Test
    fun silenceIsNoAnswer() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        // The questions still look open, but nothing gets through any more.
        relay.isDown = true
        advanceTimeBy(20_000)
        assertNull(watch.markNow("a", "bob"))
    }

    @Test
    fun nobodyInBetweenCanHoldANewListBackForLong() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        watch.watch("a", people, 60)
        advanceTimeBy(61_000)
        // The answer to the open question never arrives.
        relay.marks = relay.marks + ("bob" to 23L)
        var waited = 0
        while (watch.markNow("a", "bob") == 20L) {
            advanceTimeBy(60_000)
            waited++
            watch.watch("a", people, 60)
            runCurrent()
        }
        assertEquals(23, watch.markNow("a", "bob"))
        assertTrue(waited in 5..20, "$waited minutes")
    }

    @Test
    fun renewingKeepsEverybodyFreshWithoutManyQuestionsAtOnce() = runTest {
        val relay = Relay((1..40).associate { "p$it" to it + 100L })
        var now = 0
        var most = 0
        val watch = RecordWatch(backgroundScope, { currentTime }, Random(5)) { _, question ->
            if (question.waitSeconds != null) relay.answer(question, currentTime)
            else try { most = maxOf(most, ++now); kotlinx.coroutines.delay(200); relay.answer(question, currentTime) } finally { now-- }
        }
        repeat(60) {
            watch.watch("a", relay.marks.keys.toList(), 60)
            advanceTimeBy(120_000)
            if (it > 0) assertTrue(relay.marks.all { (account, mark) -> watch.markLately("a", account) == mark }, "after ${it * 2} minutes")
        }
        assertEquals(1, most)
    }

    /** Then the list is fetched before each message, as from a server that doesn't answer. */
    @Test
    fun aServerWithoutAMarkIsNotBelieved() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        assertEquals(20, watch.markNow("a", "bob"))
        relay.hasNoMarks = true
        relay.breakOff()
        relay.isDown = false
        runCurrent()
        assertNull(watch.markNow("a", "bob"))
        watch.watch("a", people, 60)
        advanceTimeBy(21 * 60_000)
        assertNull(watch.markNow("a", "bob"))
        assertNull(watch.markLately("a", "bob"))
        relay.hasNoMarks = false
        assertEquals(20, watch.markNow("a", "bob"), "asked again as soon as it is needed")
    }

    @Test
    fun whoeverHasNoPlaceIsFetched() = runTest {
        val relay = relay()
        val watch = watchOf(relay)
        watch.watch("a", people, 2)
        assertNull(watch.markNow("a", "eve"))
        assertEquals(20, watch.markNow("a", "bob"), "without waiting for its random start")
        assertTrue(relay.asked.none { it.list == "eve" })
    }

    @Test
    fun everyServerHasToSayIt() {
        assertTrue(saySame(listOf(5, 5), 5))
        assertFalse(saySame(listOf(5, 6), 5))
        assertFalse(saySame(listOf(5, null), 5))
        assertFalse(saySame(listOf(5, 0), 5), "deleted, or an old backup")
        assertTrue(saySame(listOf(5, RecordWatch.NOT_HERE), 5))
        assertFalse(saySame(listOf(RecordWatch.NOT_HERE), 5))
        assertFalse(saySame(emptyList(), 5))
    }

    @Test
    fun theMarkFollowsFromTheList() {
        assertEquals(0x7fffffffffffffff, RecordWatch.markOf("ff".repeat(32)))
        assertEquals(2, RecordWatch.markOf("80" + "00".repeat(31)))
        assertEquals(0x0123456789abcdef, RecordWatch.markOf("0123456789abcdef" + "ff".repeat(24)))
    }
}
