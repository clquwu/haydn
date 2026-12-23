package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GroupCallPeersTest {
    private val offer = GroupCallPeers.Offer("v=0", relayOnly = false)

    @Test
    fun theCallGoesOnUntilTheLastPersonLeaves() {
        val alice = GroupCallPeers().apply { startCall("call", listOf("bob", "carol")) }
        assertTrue(alice.answered("call", "bob"))
        assertTrue(alice.answered("call", "carol"))
        alice.left("call", "bob")
        assertTrue(alice.hasJoined())
        alice.left("call", "carol")
        assertTrue(alice.isEmpty())
    }

    @Test
    fun oneDeclineDoesNotEndTheCall() {
        val alice = GroupCallPeers().apply { startCall("call", listOf("bob", "carol")) }
        alice.left("call", "bob")
        assertFalse(alice.isEmpty())
        assertFalse(alice.answered("call", "bob"))
        alice.left("other call", "carol")
        assertFalse(alice.isEmpty())
        alice.left("call", "carol")
        assertTrue(alice.isEmpty())
    }

    @Test
    fun anOfferThatArrivesWhileRingingIsAnsweredLater() {
        val carol = GroupCallPeers()
        assertFalse(carol.onOffer("call", me = "carol", from = "bob", offer))
        assertEquals(mapOf("bob" to offer), carol.answerCall("call", "alice"))
    }

    @Test
    fun someoneWhoLeftWhileThisPhoneRangIsNotAnswered() {
        val carol = GroupCallPeers()
        carol.onOffer("call", me = "carol", from = "bob", offer)
        carol.left("call", "bob")
        assertEquals(emptyMap(), carol.answerCall("call", "alice"))
    }

    @Test
    fun someoneWhoLeavesBeforeTheyAreConnectedIsNotAnswered() {
        val carol = GroupCallPeers().apply { answerCall("call", "alice") }
        assertTrue(carol.onOffer("call", me = "carol", from = "bob", offer))
        assertTrue(carol.stillWants("call", "bob", offer))
        carol.left("call", "bob")
        carol.left("call", "alice")
        assertFalse(carol.stillWants("call", "bob", offer))
        assertFalse(carol.hasJoined())
        val again = offer.copy()
        assertTrue(carol.onOffer("call", me = "carol", from = "bob", again))
        assertFalse(carol.stillWants("call", "bob", offer), "only the newer one counts")
        assertTrue(carol.stillWants("call", "bob", again))
    }

    @Test
    fun whenBothOfferAtOnceExactlyOneOfThemAnswers() {
        val bob = GroupCallPeers().apply { answerCall("call", "alice"); offered("carol") }
        val carol = GroupCallPeers().apply { answerCall("call", "alice"); offered("bob") }
        assertFalse(bob.onOffer("call", me = "bob", from = "carol", offer))
        assertTrue(carol.onOffer("call", me = "carol", from = "bob", offer))
        assertTrue(bob.answered("call", "carol"))
    }

    @Test
    fun remembersOffersForAFewCallsOnly() {
        val bob = GroupCallPeers(maxCalls = 2)
        for (call in listOf("a", "b", "c")) bob.onOffer(call, me = "bob", from = "carol", offer)
        assertEquals(emptyMap(), bob.answerCall("a", "alice"))
    }
}
