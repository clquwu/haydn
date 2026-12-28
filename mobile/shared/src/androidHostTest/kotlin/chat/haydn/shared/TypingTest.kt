package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TypingTest {
    @Test
    fun itTravelsLikeAMessageAndAlertsNobody() {
        val sent = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = 1, expiresAtMs = 9, kind = EventKind.Typing)
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        assertNull(WakeUps.kindOf(sent, 1, onCall = null))
    }

    @Test
    fun onlySomebodyWhoIsHereHearsIt() {
        val typing = Typing()
        assertFalse(typing.mayTell("a", overNodes = false, nowMs = 0), "nothing ever came from them")
        typing.heard("a", 1_000)
        assertTrue(typing.mayTell("a", overNodes = false, nowMs = 2_000))
        assertFalse(typing.mayTell("b", overNodes = false, nowMs = 2_000), "that was another chat")
        assertFalse(typing.mayTell("a", overNodes = false, nowMs = 1_000 + 5 * 60_000 + 1), "they left")
    }

    @Test
    fun itIsSaidAgainShortlyBeforeItEnds() {
        val typing = Typing().apply { heard("a", 0) }
        assertEquals(listOf(0L, 9_000L, 18_000L), (0L..20_000L step 500).filter { typing.mayTell("a", overNodes = false, nowMs = it) })
        typing.sent("a")
        assertTrue(typing.mayTell("a", overNodes = false, nowMs = 21_000), "the next message")
    }

    @Test
    fun nodesOnlyGetAFewInAnHour() {
        val typing = Typing()
        val told = (0L until 60 * 60_000L step 1_000).count {
            typing.heard("a", it)
            typing.sent("a")
            typing.mayTell("a", overNodes = true, nowMs = it)
        }
        assertEquals(Typing.MOST_OVER_NODES, told)
        typing.heard("a", 60 * 60_000L + 30_000)
        assertTrue(typing.mayTell("a", overNodes = true, nowMs = 60 * 60_000L + 30_000), "an hour later there is room again")
    }

    @Test
    fun aMessageOrALaterWordDecidesWhenItEnds() {
        val typing = Typing()
        val first = typing.begin("a")
        val second = typing.begin("a")
        typing.end("a", first)
        assertEquals(setOf("a"), typing.chats.value, "they went on writing")
        typing.end("a", second)
        assertTrue(typing.chats.value.isEmpty())
        typing.begin("a")
        typing.end("a")
        assertTrue(typing.chats.value.isEmpty(), "the message is here")
    }
}
