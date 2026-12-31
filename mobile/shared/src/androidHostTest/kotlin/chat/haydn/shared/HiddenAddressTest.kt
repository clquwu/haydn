package chat.haydn.shared

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Hide my IP address from contacts" turned on while something goes straight from phone to phone. */
class HiddenAddressTest {
    private val server = TurnCredentials(username = "u", credential = "c", urls = listOf("turn:calls.example:3478"), ttlSeconds = 60)

    private fun CallStateMachine.call(hides: Boolean, group: Boolean = false, servers: List<TurnCredentials> = listOf(server)) =
        startOutgoingMultiTurn("aa", "chat", "Bob", video = false, hideIpFromContacts = hides, turnServers = servers, isGroupCall = group).getOrThrow()

    private fun CallStateMachine.rings(hides: Boolean = false, theyHide: Boolean = false) =
        assertNotNull(onIncomingOffer("aa", "chat", "Bob", video = true, peerRequestsRelayOnly = theyHide, localHideIp = hides, sdp = "v=0"))

    @Test fun aCallThatMayGoStraightHasToEnd() {
        for (group in listOf(false, true)) {
            val call = CallStateMachine().call(hides = false, group = group)
            assertTrue(call.isConnecting && call.showsAddress)
            assertFalse(CallStateMachine().call(hides = true, group = group).showsAddress)
        }
        val answered = CallStateMachine().apply { rings() }.acceptIncomingMultiTurn(withVideo = true, listOf(server)).getOrThrow()
        assertTrue(answered.isConnecting && answered.showsAddress)
    }

    /** The offer had this phone's address in it, whatever the other one then says. */
    @Test fun aCallStillShowsTheAddressWhenOnlyTheOtherPersonHidesTheirs() {
        val calls = CallStateMachine().apply { call(hides = false) }
        val answered = calls.onRemoteAnswerConnecting("aa", peerRequestsRelayOnly = true)
        assertEquals(IceTransportMode.RELAY_ONLY, answered.iceMode)
        assertTrue(answered.showsAddress)
        assertFalse(CallStateMachine().rings(theyHide = true).showsAddress)
    }

    @Test fun aCallThatOnlyRingsGoesOnAndIsAnsweredThroughAServer() {
        val calls = CallStateMachine().apply { rings() }
        assertFalse(calls.state.isConnecting)
        assertFalse(calls.hideAddress().showsAddress)
        assertEquals(CallPhase.INCOMING_RINGING, calls.state.phase)
        assertTrue(calls.acceptIncomingMultiTurn(withVideo = true, turnServers = emptyList()).isFailure, "no server to hide behind")
        val answered = calls.acceptIncomingMultiTurn(withVideo = true, listOf(server), addressServers = listOf("1.2.3.4:3478")).getOrThrow()
        assertEquals(IceTransportMode.RELAY_ONLY to emptyList<String>(), answered.iceMode to answered.addressServers)
        // Only while it rings: what already connects can't take its address back.
        val under = CallStateMachine().apply { call(hides = false) }
        assertTrue(under.hideAddress().showsAddress)
    }

    @Test fun whatHasAnAddressInIt() {
        val shown = listOf(
            EventKind.CallOffer("aa", video = false, relayOnly = false, sdp = "v=0"), EventKind.CallAnswer("aa", video = false, relayOnly = false, sdp = "v=0"),
            EventKind.CallIce("aa", "0", 0, "candidate:1 1 udp 1 192.168.1.5 5000 typ host"), EventKind.FileOffer("aa", "bb", 5, "cc", "v=0"),
            EventKind.FileAnswer("aa", "v=0"), EventKind.LargeFileOffer("aa", "bb", "v=0"),
        )
        val hidden = listOf(
            EventKind.CallOffer("aa", video = false, relayOnly = true, sdp = "v=0"), EventKind.CallAnswer("aa", video = false, relayOnly = true, sdp = "v=0"),
            EventKind.CallIce("aa", "0", 0, "candidate:1 1 udp 1 5.6.7.8 5000 typ relay raddr 0.0.0.0 rport 0"), EventKind.CallEnd("aa", "hangup"),
            EventKind.FileAnswer("aa", ""), EventKind.LargeFilePass("aa", "https://a.example"), EventKind.Text("192.168.1.5 typ host"),
        )
        for (kind in shown) assertTrue(kind.showsAddress, "$kind")
        for (kind in hidden) assertFalse(kind.showsAddress, "$kind")
    }

    @Test fun aFileThatGoesStraightEndsAtOnceAndNoneBegins() {
        var hidden = emptySet<String>()
        val ways = DirectWays { it in hidden }
        val ended = CountDownLatch(1)
        val others = AtomicInteger()
        assertNotNull(ways.begin("a") { ended.countDown() })
        assertNotNull(ways.begin("b") { others.incrementAndGet() })
        val done = assertNotNull(ways.begin("a") { others.incrementAndGet() })
        ways.over(done)
        ways.endHidden()
        assertEquals(1, ended.count)
        hidden = setOf("a")
        assertNull(ways.begin("a") { others.incrementAndGet() })
        ways.endHidden()
        assertTrue(ended.await(5, TimeUnit.SECONDS))
        ways.endHidden()
        assertEquals(0, others.get(), "only what is hidden, and only once")
    }

    /** Whichever comes first, one of the two notices. */
    @Test fun noFileSlipsThroughWhileTheSwitchIsTurned() {
        repeat(500) {
            val hides = java.util.concurrent.atomic.AtomicBoolean()
            val ways = DirectWays { hides.get() }
            val ended = CountDownLatch(1)
            var way: DirectWays.Open? = null
            val beginning = thread { way = ways.begin("a") { ended.countDown() } }
            hides.set(true)
            ways.endHidden()
            beginning.join()
            if (way != null) assertTrue(ended.await(5, TimeUnit.SECONDS))
        }
    }
}
