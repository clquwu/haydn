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
        assertEquals(WakeKind.MESSAGE, WakeUps.kindOf(event(EventKind.Text("hi"))))
        assertEquals(WakeKind.CALL, WakeUps.kindOf(event(offer)))
        assertEquals(WakeKind.CALL, WakeUps.kindOf(inGroup(offer)))
        assertEquals(WakeKind.CALL_END, WakeUps.kindOf(event(EventKind.CallEnd(callIdHex = "cd".repeat(16), reason = "x"))))
        assertEquals(null, WakeUps.kindOf(event(EventKind.DisappearingTimer(60))))
        assertEquals(null, WakeUps.kindOf(event(EventKind.GroupSync(groupId = "ef".repeat(32), action = "leave"))))
        // Never followed deeper than one level.
        assertEquals(null, WakeUps.kindOf(inGroup(inGroup(offer).kind)))
    }

    private fun signal(times: WakeTimes, now: Long = 100_000, since: Long = 50_000) =
        WakeUps.signal(WakeReport(now, mapOf("a" to times)), since, ringMs = 45_000)

    @Test
    fun aCallRingsUntilItEndsOrGetsOld() {
        assertEquals(WakeSignal(message = false, ringing = true), signal(WakeTimes(call = 60_000)))
        assertEquals(WakeSignal(message = false, ringing = false), signal(WakeTimes(call = 60_000, callEnd = 61_000)))
        assertEquals(WakeSignal(message = false, ringing = false), signal(WakeTimes(call = 60_000), now = 110_000))
        // A second call after an ended one.
        assertEquals(WakeSignal(message = false, ringing = true), signal(WakeTimes(call = 70_000, callEnd = 61_000)))
    }

    @Test
    fun whatThePhoneAlreadySawDoesNotAlertAgain() {
        assertEquals(WakeSignal(message = true, ringing = false), signal(WakeTimes(message = 60_000)))
        assertEquals(WakeSignal(message = false, ringing = false), signal(WakeTimes(message = 40_000, call = 49_000)))
        assertEquals(WakeSignal(message = false, ringing = false), WakeUps.signal(WakeReport(1), 0, 45_000))
    }
}
