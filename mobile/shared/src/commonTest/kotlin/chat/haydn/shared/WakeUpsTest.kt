package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class WakeUpsTest {
    private fun event(kind: EventKind) = HaydnEvent(eventIdHex = "ab".repeat(16), createdAtMs = 1L, kind = kind)
    private val offer = EventKind.CallOffer(callIdHex = "cd".repeat(16), video = false, relayOnly = true, sdp = "v=0")
    private fun inGroup(kind: EventKind) =
        event(EventKind.GroupSync(groupId = "ef".repeat(32), action = "message", payloadJson = event(kind).encode().toHexLower()))

    @Test
    fun onlyMessagesAndCallsWakeAPhone() {
        assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(event(EventKind.Text("hi")), nowMs = 5))
        assertEquals(WakeKind.CALL, WakeUps.kindOf(event(offer), nowMs = 5))
        assertEquals(WakeKind.CALL, WakeUps.kindOf(inGroup(offer), nowMs = 5))
        assertEquals(WakeKind.CALL_END, WakeUps.kindOf(event(EventKind.CallEnd(callIdHex = "cd".repeat(16), reason = "x")), nowMs = 5))
        assertEquals(null, WakeUps.kindOf(event(EventKind.DisappearingTimer(60)), nowMs = 5))
        assertEquals(null, WakeUps.kindOf(event(EventKind.GroupSync(groupId = "ef".repeat(32), action = "leave")), nowMs = 5))
        // Never followed deeper than one level.
        assertEquals(null, WakeUps.kindOf(inGroup(inGroup(offer).kind), nowMs = 5))
    }

    @Test
    fun whatHasDisappearedMeanwhileDoesNotWakeAPhone() {
        val late = event(EventKind.Text("hi")).copy(expiresAtMs = 10)
        assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(late, nowMs = 9))
        assertEquals(null, WakeUps.kindOf(late, nowMs = 10))
    }

    private val watch = WakeWatch(ringMs = 45_000)
    private fun answer(server: String, channel: String, now: Long, times: WakeTimes? = null) =
        WakeAnswer(server, listOf(channel), WakeReport(now, if (times == null) emptyMap() else mapOf(channel to times)))
    /** The phone's clock starts at 0 here, when everything was read. */
    private fun take(atMs: Long, vararg answers: WakeAnswer) = watch.take(answers.toList(), upToDateAtMs = 0, askedAtMs = atMs, nowMs = atMs)
    private val nothing = WakeSignal(message = false, ringing = false)
    private val ringing = WakeSignal(message = false, ringing = true)

    @Test
    fun aCallRingsUntilItEndsOrGetsOld() {
        assertEquals(ringing, take(1_000, answer("s", "a", 101_000, WakeTimes(call = 100_500))))
        assertEquals(ringing, take(2_000, answer("s", "a", 102_000, WakeTimes(call = 100_500))))
        assertEquals(nothing, take(3_000, answer("s", "a", 103_000, WakeTimes(call = 100_500, callEnd = 102_500))))
        assertEquals(ringing, take(4_000, answer("s", "a", 104_000, WakeTimes(call = 103_500, callEnd = 102_500))), "a second call")
        assertEquals(nothing, take(49_000, answer("s", "a", 149_000, WakeTimes(call = 103_500, callEnd = 102_500))))
    }

    @Test
    fun aMessageAlertsOnceAlsoWhileACallRings() {
        val both = WakeTimes(message = 100_800, call = 100_500)
        assertEquals(WakeSignal(message = true, ringing = true), take(1_000, answer("s", "a", 101_000, both)))
        assertEquals(ringing, take(2_000, answer("s", "a", 102_000, both)))
        assertEquals(nothing, WakeWatch(45_000).take(listOf(answer("s", "a", 101_000, WakeTimes(message = 99_000, call = 99_500))), 0, 1_000, 1_000))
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
}
