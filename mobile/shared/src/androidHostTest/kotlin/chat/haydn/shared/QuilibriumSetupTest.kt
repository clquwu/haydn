package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class QuilibriumSetupTest {
    private val known = listOf("Haydn", "Anna", "Ben").mapIndexed { i, operator -> KnownNode(QuilibriumNode("192.0.2.$i:8340", "QmNodeNumber$i"), operator) }
    private val nodes = known.map { it.node }
    private val secret = "ab".repeat(32)
    private val group = "cd".repeat(32)
    private val offered = OfferedSetup(secret, nodes)

    private fun route(offer: SetupOffer? = offered.offer, known: List<KnownNode> = this.known) =
        routeFromStart(offer, known, "00ff", 2) { it.node.address }

    @Test fun bothGetTheSameRoute() {
        val route = route()!!
        assertEquals(route, offered.openRoute(route.sealedFor(offered.offer, group), group))
        assertEquals(2, route.copies)
        // The secret of the request isn't the one of the inboxes.
        assertNotEquals(secret, route.secret)
        assertEquals(route.secret, route(known = known.reversed())!!.secret)
    }

    @Test fun beginsOnServersWithoutTheSameNodes() {
        assertNull(route(offer = null))
        assertNull(route(known = known.drop(1)))
        assertNull(route(known = emptyList()))
        assertNull(route(offer = SetupOffer("short", nodeListMark(nodes))))
    }

    @Test fun refusesWhatItDidNotAskFor() {
        val sealed = route()!!.sealedFor(offered.offer, group)
        assertFails { offered.openRoute(sealed, "ef".repeat(32)) }
        assertFails { OfferedSetup("ef".repeat(32), nodes).openRoute(sealed, group) }
        // Nobody can make this phone connect to a node that it doesn't know.
        assertFails { OfferedSetup(secret, nodes.take(1)).openRoute(sealed, group) }
    }

    @Test fun requestsCarryIt() {
        val who = WhoIAm("ab".repeat(32), proof = kotlinx.serialization.json.JsonObject(emptyMap()), record = kotlinx.serialization.json.JsonObject(emptyMap()))
        assertEquals(offered.offer, SealedIntroCrypto.openInviteIntro(SealedIntroCrypto.encodeInviteIntro("Bob", "Hi", who, offered.offer))!!.setup)
        assertNull(SealedIntroCrypto.openInviteIntro(SealedIntroCrypto.encodeInviteIntro("Bob", "Hi", who))!!.setup)
    }
}
