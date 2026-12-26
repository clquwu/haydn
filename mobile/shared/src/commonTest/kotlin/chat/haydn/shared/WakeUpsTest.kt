package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WakeUpsTest {
    private fun event(kind: EventKind) = HaydnEvent(eventIdHex = "ab".repeat(16), createdAtMs = 1L, kind = kind)
    private val call = "cd".repeat(16)
    private val end = EventKind.CallEnd(callIdHex = call, reason = "x")
    private val offer = EventKind.CallOffer(callIdHex = call, video = false, relayOnly = true, sdp = "v=0")
    private fun inGroup(kind: EventKind) =
        event(EventKind.GroupSync(groupId = "ef".repeat(32), action = "message", payloadJson = event(kind).encode().toHexLower()))

    @Test
    fun onlyMessagesAndCallsWakeAPhone() {
        assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(event(EventKind.Text("hi")), nowMs = 5, onCall = call))
        assertEquals(WakeKind.CALL, WakeUps.kindOf(event(offer), nowMs = 5, onCall = call))
        assertEquals(WakeKind.CALL, WakeUps.kindOf(inGroup(offer), nowMs = 5, onCall = call))
        assertEquals(WakeKind.CALL_END, WakeUps.kindOf(event(end), nowMs = 5, onCall = call))
        assertEquals(null, WakeUps.kindOf(event(EventKind.DisappearingTimer(60)), nowMs = 5, onCall = call))
        assertEquals(null, WakeUps.kindOf(event(EventKind.GroupSync(groupId = "ef".repeat(32), action = "leave")), nowMs = 5, onCall = call))
        // Never followed deeper than one level.
        assertEquals(null, WakeUps.kindOf(inGroup(inGroup(offer).kind), nowMs = 5, onCall = call))
    }

    @Test
    fun whatHasDisappearedMeanwhileDoesNotWakeAPhone() {
        val late = event(EventKind.Text("hi")).copy(expiresAtMs = 10)
        assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(late, nowMs = 9, onCall = null))
        assertEquals(null, WakeUps.kindOf(late, nowMs = 10, onCall = null))
    }

    @Test
    fun aCallThatWasSentLateIsAMissedCall() {
        assertEquals(WakeKind.CALL, WakeUps.kindOf(event(offer), nowMs = 60_001, onCall = call))
        for (late in listOf(event(offer), inGroup(offer))) assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(late, nowMs = 61_001, onCall = call))
        assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(event(offer), nowMs = 5, onCall = null), "hung up before it was sent")
    }

    @Test
    fun theEndOfAnEarlierCallIsNotAnnouncedDuringTheNext() {
        assertEquals(WakeKind.CALL_END, WakeUps.kindOf(event(end), nowMs = 5, onCall = null))
        for (late in listOf(event(end), inGroup(end))) assertEquals(null, WakeUps.kindOf(late, nowMs = 5, onCall = "ef".repeat(16)))
        assertEquals(null, WakeUps.kindOf(event(end), nowMs = 61_001, onCall = null))
    }

    private val watch = WakeWatch(ringMs = 45_000)
    private fun answer(server: String, channel: String, now: Long, times: WakeTimes? = null) =
        WakeAnswer(server, listOf(channel), WakeReport(now, if (times == null) emptyMap() else mapOf(channel to times)))
    /** The phone's clock starts at 0 here, when everything was read. */
    private fun take(atMs: Long, vararg answers: WakeAnswer) = watch.take(answers.toList(), readUpTo = { 0 }, nowMs = atMs)
    private val nothing = WakeSignal(message = false, ringing = false)
    private val ringing = WakeSignal(message = false, ringing = true)

    @Test
    fun aServerWhoseClockWasSetBackStillWakesAPhone() {
        assertEquals(nothing, take(1_000, answer("s", "a", 500_000)))
        assertEquals(nothing, take(2_000, answer("s", "a", 101_000, WakeTimes(message = 99_000))), "from before the last question")
        assertEquals(WakeSignal(message = true, ringing = true), take(3_000, answer("s", "a", 90_000, WakeTimes(message = 89_500, call = 89_500))))
    }

    @Test
    fun aCallRingsUntilItEndsOrGetsOld() {
        assertEquals(ringing, take(1_000, answer("s", "a", 101_000, WakeTimes(call = 100_500))))
        assertEquals(ringing, take(2_000, answer("s", "a", 102_000, WakeTimes(call = 100_500))))
        assertEquals(nothing, take(3_000, answer("s", "a", 103_000, WakeTimes(call = 100_500, callEnd = 102_500))))
        assertEquals(ringing, take(4_000, answer("s", "a", 104_000, WakeTimes(call = 103_500, callEnd = 102_500))), "a second call")
        assertEquals(nothing, take(49_000, answer("s", "a", 149_000, WakeTimes(call = 103_500, callEnd = 102_500))))
    }

    @Test
    fun onlyTheDeclinedCallIsTurnedAway() {
        val alice = WakeTimes(call = 100_500)
        assertEquals(ringing, take(1_000, answer("s", "alice", 101_000, alice)))
        watch.decline(nowMs = 1_500)
        assertEquals(nothing, take(2_000, answer("s", "alice", 102_000, alice)))
        assertEquals(ringing, take(3_000, answer("s", "alice", 103_000, alice), answer("s", "bob", 103_000, WakeTimes(call = 102_500))), "someone else")
        watch.clear()
        assertFalse(watch.takeDeclined(setOf("bob"), nowMs = 4_000))
        assertTrue(watch.takeDeclined(setOf("alice"), nowMs = 4_000))
        assertFalse(watch.takeDeclined(setOf("alice"), nowMs = 5_000), "the next call")
    }

    @Test
    fun aDeclinedCallIsNotAMissedOneHoweverLateThePhoneIsUnlocked() {
        take(1_000, answer("s", "a", 101_000, WakeTimes(call = 100_500)))
        watch.decline(nowMs = 9_000)
        // The caller gives up and calls once more, which is declined too.
        take(70_000, answer("s", "a", 170_000, WakeTimes(call = 100_500, callEnd = 160_000)))
        assertEquals(ringing, take(90_000, answer("s", "a", 190_000, WakeTimes(call = 189_000, callEnd = 160_000))))
        watch.decline(nowMs = 95_000)
        take(100_000, answer("s", "a", 200_000, WakeTimes(call = 189_000, callEnd = 199_000)))
        watch.clear()
        val unlockedAt = 600_000L
        fun wasDeclined(channel: String, beganAt: Long) = watch.wasDeclined(channel, beganAt, unlockedAt - beganAt, unlockedAt)
        assertTrue(wasDeclined("a", 400))
        assertTrue(wasDeclined("a", 400), "it can be read again")
        assertTrue(wasDeclined("a", 89_000), "the second call")
        assertFalse(wasDeclined("a", 30_000), "one in between")
        assertFalse(wasDeclined("a", 120_000), "a later one")
        assertFalse(wasDeclined("b", 400))
    }

    @Test
    fun aDeclinedCallIsFoundWhenTheClocksDifferAndOnlyOnce() {
        take(1_000, answer("s", "a", 101_000, WakeTimes(call = 100_500)))
        watch.decline(nowMs = 3_000)
        watch.clear()
        fun wasDeclined(beganAt: Long) = watch.wasDeclined("a", beganAt, 600_000L - beganAt, 600_000L)
        assertTrue(wasDeclined(5_800), "the caller's clock is ahead, so the call seems to begin after it was declined")
        assertFalse(wasDeclined(12_000), "called again right away, and nobody was there")
        assertTrue(wasDeclined(5_800))
    }

    @Test
    fun aSecondCallAfterADeclinedOneRings() {
        take(1_000, answer("s", "a", 101_000, WakeTimes(call = 100_500)))
        watch.decline(nowMs = 1_500)
        assertEquals(ringing, take(9_000, answer("s", "a", 109_000, WakeTimes(call = 108_500, callEnd = 105_000))))
        assertFalse(watch.takeDeclined(setOf("a"), nowMs = 9_500))
    }

    @Test
    fun aDeclinedCallDoesNotRingAgainThroughAnotherServer() {
        // The clock of the second server is far behind. It was asked before, and knows the end of an earlier call.
        take(1_000, answer("t", "a", 6_000))
        assertEquals(ringing, take(60_000, answer("s", "a", 160_000, WakeTimes(call = 159_500))))
        watch.decline(nowMs = 61_000)
        // The first server is down now. The second one heard of the call two seconds later than the first.
        val same = WakeTimes(call = 66_500, callEnd = 40_000)
        assertEquals(nothing, take(63_000, answer("t", "a", 68_000, same)))
        assertEquals(nothing, take(64_000, answer("t", "a", 69_000, same)))
        // The same person hangs up and calls again at once.
        assertEquals(ringing, take(65_000, answer("t", "a", 70_000, WakeTimes(call = 69_500, callEnd = 68_500))), "a new call")
        assertFalse(watch.takeDeclined(setOf("a"), nowMs = 65_000))
    }

    @Test
    fun theCallerHearsOfADeclineAlsoAfterAnotherServerAnswered() {
        take(1_000, answer("t", "a", 6_000))
        take(60_000, answer("s", "a", 160_000, WakeTimes(call = 159_500)))
        watch.decline(nowMs = 61_000)
        take(63_000, answer("t", "a", 68_000, WakeTimes(call = 64_600, callEnd = 40_000)))
        assertTrue(watch.takeDeclined(setOf("a"), nowMs = 64_000))
    }

    @Test
    fun aMessageAlertsOnceAlsoWhileACallRings() {
        val both = WakeTimes(message = 100_800, call = 100_500)
        assertEquals(WakeSignal(message = true, ringing = true), take(1_000, answer("s", "a", 101_000, both)))
        assertEquals(ringing, take(2_000, answer("s", "a", 102_000, both)))
        assertEquals(nothing, WakeWatch(45_000).take(listOf(answer("s", "a", 101_000, WakeTimes(message = 99_000, call = 99_500))), { 0 }, 1_000))
    }

    @Test
    fun whatTheLockedPhoneAlertedIsKnownWhenItIsUnlocked() {
        val first = WakeTimes(message = 100_800)
        take(1_000, answer("s", "a", 101_000, first), answer("s", "b", 101_000))
        fun known(nowMs: Long, vararg answers: WakeAnswer) = watch.nothingSince(answers.toList(), { 0 }, nowMs)
        assertTrue(known(2_000, answer("s", "a", 102_000, first), answer("s", "b", 102_000)))
        assertTrue(known(3_000, answer("s", "a", 103_000, first)), "the server of b is down, so nothing came from there")
        assertFalse(known(3_500), "nobody answers")
        assertFalse(known(4_000, answer("s", "a", 104_000, first), answer("s", "b", 104_000, WakeTimes(message = 103_500))))
    }

    @Test
    fun anAnswerThatTookLongerIsNoNews() {
        assertEquals(nothing, take(1_000, answer("s", "a", 101_000)))
        val both = WakeTimes(message = 104_000, call = 104_000)
        assertEquals(WakeSignal(message = true, ringing = true), take(5_000, answer("s", "a", 105_000, both)))
        // Unlocked. The same server now seems to be 40 ms further behind, and later 40 ms further ahead.
        watch.clear()
        assertEquals(nothing, take(60_040, answer("s", "a", 160_000, both)))
        watch.clear()
        assertEquals(nothing, take(61_000, answer("s", "a", 161_040, both)))
        assertEquals(WakeSignal(message = true, ringing = false), take(62_000, answer("s", "a", 162_000, both.copy(message = 161_500))))
    }

    @Test
    fun whatOnlyTheSecondServerKnowsIsStillAlerted() {
        assertEquals(nothing, take(1_000, answer("s", "a", 101_000)))
        val both = WakeTimes(message = 7_900, call = 7_950)
        assertEquals(WakeSignal(message = true, ringing = true), take(2_000, answer("t", "a", 9_000, both)), "from before the first question")
        // Both know this one, but the second server heard of it a moment later.
        assertEquals(WakeSignal(message = true, ringing = false), take(60_000, answer("s", "b", 160_000, WakeTimes(message = 159_000))))
        assertEquals(nothing, take(63_000, answer("t", "b", 70_000, WakeTimes(message = 67_000))))
        // One server missed that a call was over.
        take(100_000, answer("s", "c", 200_000, WakeTimes(call = 190_000, callEnd = 198_000)))
        assertEquals(nothing, take(101_000, answer("t", "c", 108_000, WakeTimes(call = 97_100))))
    }

    @Test
    fun nothingIsMissedBetweenTwoQuestions() {
        // More channels than fit into one question. The message on the first arrives while the second is asked.
        assertEquals(nothing, take(1_000, answer("s", "a", 101_000), answer("s", "b", 101_400)))
        val arrived = answer("s", "a", 102_000, WakeTimes(message = 101_200))
        assertEquals(WakeSignal(message = true, ringing = false), take(2_000, arrived, answer("s", "b", 102_400)))
        assertEquals(nothing, take(3_000, arrived, answer("s", "b", 103_400)))
    }

    @Test
    fun eachServerCountsByItsOwnClock() {
        take(1_000, answer("s", "a", 101_000))
        // The first server is down, and the clock of the second is far behind.
        assertEquals(WakeSignal(message = true, ringing = false), take(2_000, answer("t", "a", 7_000, WakeTimes(message = 6_500))))
        assertEquals(nothing, take(3_000, answer("s", "a", 103_000)))
    }

    @Test
    fun anotherServersAnswerDoesNotEndTheCall() {
        val call = answer("s", "a", 101_000, WakeTimes(call = 100_500))
        assertEquals(ringing, take(1_000, call, answer("t", "b", 1)))
        assertEquals(ringing, take(2_000, answer("t", "b", 1_001)), "its own server doesn't answer for a moment")
        assertEquals(nothing, take(46_000, answer("t", "b", 45_001)))
    }

    @Test
    fun aSecondServerThatMissedTheCallDoesNotEndIt() {
        assertEquals(ringing, take(1_000, answer("s", "a", 101_000, WakeTimes(call = 100_500))))
        assertEquals(ringing, take(2_000, answer("t", "a", 7_000)), "it never heard of the call")
        assertEquals(ringing, take(3_000, answer("t", "a", 8_000, WakeTimes(callEnd = 2_000))), "the end of an earlier call")
        assertEquals(nothing, take(4_000, answer("t", "a", 9_000, WakeTimes(callEnd = 8_500))))
        assertEquals(ringing, take(5_000, answer("t", "a", 10_000, WakeTimes(call = 9_500, callEnd = 8_500))), "another call")
        assertEquals(nothing, take(50_000, answer("s", "a", 150_000)), "nobody answered")
    }

    @Test
    fun onlyWhatWasReadStaysQuiet() {
        val before = ReadUpTo().after(startedAtMs = 1_000, unread = emptyList())
        // The next sync only got through one chat.
        val partly = before.after(startedAtMs = 9_000, unread = listOf("b"))
        assertEquals(listOf(9_000L, 1_000L), listOf("a", "b").map(partly::of))
        fun answers(now: Long) = listOf("a", "b").map { answer("s", it, now, WakeTimes(call = 105_000)) }
        fun rings(channel: String, readUpTo: ReadUpTo) =
            WakeWatch(45_000).take(answers(110_000).filter { channel in it.channels }, readUpTo::of, 10_000).ringing
        assertFalse(rings("a", partly))
        assertTrue(rings("b", partly), "nobody has read that call")
        assertFalse(rings("b", partly.after(10_000, emptyList())))
    }

    @Test
    fun whatWasAlreadyAlertedOrRangInTheAppStaysQuiet() {
        val both = WakeTimes(message = 100_600, call = 100_500)
        assertEquals(WakeSignal(message = true, ringing = true), take(1_000, answer("s", "a", 101_000, both)))
        // Unlocked and locked again, before anything could be read.
        watch.clear()
        assertEquals(nothing, take(3_000, answer("s", "a", 103_000, both)))
        // The next call came while the app was open. It rang there and was declined, and the phone locks right after.
        watch.clear()
        watch.rangInApp(setOf("a"), nowMs = 5_000)
        assertEquals(nothing, take(6_000, answer("s", "a", 106_000, WakeTimes(call = 104_800))))
        assertEquals(ringing, take(8_000, answer("s", "a", 108_000, WakeTimes(call = 107_000))), "another call")
    }

    @Test
    fun theCallThisPhoneIsOnDoesNotRingAgain() {
        val calls = arrayOf(answer("s", "alice", 101_000, WakeTimes(call = 100_500)), answer("s", "bob", 101_000, WakeTimes(call = 100_600)))
        fun during(atMs: Long, vararg answers: WakeAnswer) = watch.take(answers.toList(), { 0 }, atMs, onCall = setOf("alice"))
        assertEquals(nothing, during(1_000, calls[0]))
        assertEquals(ringing, during(1_100, *calls), "someone else")
        assertEquals(nothing, take(2_000, answer("s", "alice", 102_000, WakeTimes(call = 100_500)), answer("s", "bob", 102_000, WakeTimes(call = 100_600, callEnd = 101_500))))
    }
}
