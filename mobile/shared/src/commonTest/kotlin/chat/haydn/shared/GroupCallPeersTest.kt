package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        assertEquals(mapOf("bob" to offer), carol.answerCall("call"))
    }

    @Test
    fun someoneWhoLeftWhileThisPhoneRangIsNotAnswered() {
        val carol = GroupCallPeers()
        carol.onOffer("call", me = "carol", from = "bob", offer)
        carol.left("call", "bob")
        assertEquals(emptyMap(), carol.answerCall("call"))
    }

    @Test
    fun someoneWhoLeavesBeforeTheyAreConnectedIsNotAnswered() {
        val carol = GroupCallPeers().apply { answerCall("call") }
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
        val bob = GroupCallPeers().apply { answerCall("call"); offered("carol") }
        val carol = GroupCallPeers().apply { answerCall("call"); offered("bob") }
        assertFalse(bob.onOffer("call", me = "bob", from = "carol", offer))
        assertTrue(carol.onOffer("call", me = "carol", from = "bob", offer))
        assertTrue(bob.answered("call", "carol"))
    }

    @Test
    fun remembersOffersForAFewCallsOnly() {
        val bob = GroupCallPeers(maxCalls = 2)
        for (call in listOf("a", "b", "c")) bob.onOffer(call, me = "bob", from = "carol", offer)
        assertEquals(emptyMap(), bob.answerCall("a"))
    }

    @Test
    fun whoeverAnswersACallForEverybodyIsOfferedConnections() {
        val bob = GroupCallPeers()
        assertFalse(bob.onOffer("call", me = "bob", from = "alice", offer))
        assertEquals(mapOf("alice" to offer), bob.answerCall("call"))
        assertFalse(bob.hasJoined(), "nobody is there until they offer")
        assertTrue(bob.onOffer("call", me = "bob", from = "alice", offer))
        assertTrue(bob.hasJoined())
    }

    /** Bob hangs up while Alice's phone still connects to Carol. It used to end the call for all three. */
    @Test
    fun somebodyWhoLeavesDoesNotEndACallThatOthersAreStillJoining() {
        val alice = GroupCallPeers().apply { startCall("call", listOf("bob", "carol")) }
        alice.offered("bob")
        alice.answered("call", "bob")
        alice.offered("carol")
        alice.left("call", "bob")
        assertFalse(alice.hasJoined())
        assertEquals(Long.MAX_VALUE, alice.waitsMs(1_000))
        assertTrue(alice.waitsFor("call", "carol"))
        // She never answers.
        alice.left("call", "carol")
        assertNull(alice.waitsMs(1_000))

        // Carol just came, and only Bob had offered a connection yet.
        val carol = GroupCallPeers().apply { answerCall("call") }
        carol.came(10_000)
        carol.onOffer("call", me = "carol", from = "bob", GroupCallPeers.Offer("b", relayOnly = false))
        carol.left("call", "bob")
        assertEquals(6_000, carol.waitsMs(12_000))
        assertNull(carol.waitsMs(18_000))
        carol.onOffer("call", me = "carol", from = "alice", GroupCallPeers.Offer("a", relayOnly = false))
        assertEquals(Long.MAX_VALUE, carol.waitsMs(18_000))
        carol.endCall()
        assertNull(carol.waitsMs(12_000))
    }

    @Test
    fun aCallHasRoomForEight() {
        val alice = GroupCallPeers().apply { startCall("call", (1..20).map { "p$it" }) }
        for (n in 1..7) {
            assertTrue(alice.hasRoom())
            alice.offered("p$n")
            if (n % 2 == 0) alice.answered("call", "p$n")
        }
        assertFalse(alice.hasRoom())
        alice.left("call", "p3")
        assertTrue(alice.hasRoom())
    }

    @Test
    fun whoever_is_no_longer_in_the_group_is_a_stranger_in_its_call() {
        val alice = GroupCallPeers().apply { startCall("call", listOf("bob", "carol", "dave")) }
        alice.answered("call", "carol")
        alice.offered("erin")
        assertEquals(setOf("carol", "erin"), alice.strangers(listOf("alice", "bob", "dave")))
        assertTrue(alice.strangers(listOf("bob", "carol", "dave", "erin")).isEmpty())
    }
}
