package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuilibriumTest {
    private val nodes = listOf("a", "b", "c").map { QuilibriumNode("$it.example:8340", "Qm" + it.repeat(44)) }
    private val route = QuilibriumRoute(1, "00".repeat(40), "2a".repeat(32), nodes, 2)

    /** What one phone thinks, and what it says to the other. */
    private inner class Phone(val isOwner: Boolean, var wants: Boolean = false, var known: Set<QuilibriumNode> = nodes.toSet()) {
        var ours = emptySet<QuilibriumNode>()
        var use = QuilibriumUse()
        var now = 1_000L
        val sends get() = use.sends(isOwner)

        fun talkTo(other: Phone): Int {
            val all = known.map { KnownNode(it, if (it in ours) OUR_OPERATOR else "") }
            if (use.needsRoute(isOwner, wants, all)) use = use.copy(route = route.copy(revision = (use.route?.revision ?: 0) + 1, nodes = nodesForChat(all) { it.node.address }))
            val word = use.nextWord(isOwner, wants) { it in known } ?: return 0
            use = use.afterSaying(word, now)
            other.use = other.use.afterHearing(word, other.isOwner, other.now)
            return 1
        }
    }

    private fun settle(vararg phones: Phone): Int {
        var words = 0
        repeat(6) { words += phones[0].talkTo(phones[1]) + phones[1].talkTo(phones[0]) }
        return words
    }

    @Test
    fun nothingHappensUntilBothTurnItOn() {
        val (owner, joiner) = Phone(isOwner = true) to Phone(isOwner = false)
        assertEquals(0, settle(owner, joiner), "nothing is said about it by itself")
        for (first in listOf(owner, joiner)) first.also { it.wants = true }.let {
            settle(owner, joiner)
            assertEquals(owner.wants && joiner.wants, owner.sends)
            assertEquals(owner.wants && joiner.wants, joiner.sends)
        }
        assertEquals(0, settle(owner, joiner), "and once is enough")
        assertEquals(owner.use.route, joiner.use.route)
    }

    @Test
    fun onceAChatStopsTheServerHearsWhoMayWriteAndTheNodesAreOnlyRead() {
        val (owner, joiner) = Phone(isOwner = true, wants = true) to Phone(isOwner = false, wants = true)
        val phones = listOf(owner, joiner).onEach { it.now = System.currentTimeMillis() }
        fun toNodes(phone: Phone) = (0..3).filter { kind ->
            ConversationCryptoMeta("c", phone.isOwner, "", "", "bb", quilibrium = phone.use, me = testMe, peerSide = "side", peerDeviceIdHex = "phone").usesQuilibriumFor(ByteArray(8).also { it[4] = kind.toByte() })
        }
        settle(owner, joiner)
        for (phone in phones) assertEquals(listOf(0, 1, 2, 3), toNodes(phone))
        joiner.wants = false
        settle(owner, joiner)
        for (phone in phones) assertEquals(listOf(2, 3), toNodes(phone), "registrations and messages go to the server")
    }

    @Test
    fun nobodySendsBeforeTheOtherReads() {
        for (ownerFirst in listOf(true, false)) {
            val (owner, joiner) = Phone(isOwner = true, wants = true) to Phone(isOwner = false, wants = true)
            val phones = if (ownerFirst) listOf(owner, joiner) else listOf(joiner, owner)
            repeat(8) {
                phones[it % 2].talkTo(phones[1 - it % 2])
                for ((from, to) in listOf(owner to joiner, joiner to owner)) assertTrue(!from.sends || to.use.reads(to.now), "step $it")
            }
            assertTrue(owner.sends && joiner.sends)
        }
    }

    @Test
    fun aPhoneOnlyUsesNodesThatItKnows() {
        val (owner, joiner) = Phone(isOwner = true, wants = true) to Phone(isOwner = false, wants = true, known = nodes.take(2).toSet())
        settle(owner, joiner)
        assertFalse(owner.sends || joiner.sends || joiner.use.reads(joiner.now))
        joiner.known = nodes.toSet()
        settle(owner, joiner)
        assertTrue(owner.sends && joiner.sends)
        joiner.known = emptySet()
        assertEquals(0, settle(owner, joiner), "one that was fine stays fine")
    }

    @Test
    fun aChatMovesToOtherNodesWhenItHasTo() {
        val (owner, joiner) = Phone(isOwner = true, wants = true) to Phone(isOwner = false, wants = true)
        settle(owner, joiner)
        // One gone is no reason yet, because two are left.
        for (phone in listOf(owner, joiner)) phone.known = nodes.drop(1).toSet()
        assertEquals(0, settle(owner, joiner))
        val new = QuilibriumNode("new.example:8340", "Qm" + "n".repeat(44))
        owner.known = setOf(nodes[2], new)
        settle(owner, joiner)
        assertFalse(owner.sends || joiner.sends, "the other phone doesn't know the new one yet")
        joiner.known = owner.known
        settle(owner, joiner)
        assertTrue(owner.sends && joiner.sends)
        assertEquals(setOf(nodes[2], new), joiner.use.route!!.nodes.toSet())
        // Once there is one of ours, it gets a copy.
        owner.ours = setOf(new)
        settle(owner, joiner)
        assertEquals(new, joiner.use.route!!.nodes.first())
        assertTrue(owner.sends && joiner.sends)
        assertEquals(0, settle(owner, joiner), "and then it stays")
    }

    @Test
    fun whileAChatMovesItIsStillRead() {
        val (owner, joiner) = Phone(isOwner = true, wants = true) to Phone(isOwner = false, wants = true)
        settle(owner, joiner)
        val new = QuilibriumNode("new.example:8340", "Qm" + "n".repeat(44))
        owner.known = setOf(nodes[2], new)
        // The new route was heard, and then the phone is off for a week before it can answer.
        owner.talkTo(joiner)
        assertEquals(2, joiner.use.route!!.revision)
        assertFalse(joiner.sends)
        assertTrue(joiner.use.reads(joiner.now + 30 * 86_400_000L), "or its delivery store would be deleted")
        // It doesn't know that node, so for now the chat goes back to its servers.
        settle(owner, joiner)
        assertEquals(0, joiner.use.saidHas)
        assertTrue(joiner.use.reads(joiner.now + 7 * 86_400_000L))
        assertFalse(joiner.use.reads(joiner.now + 9 * 86_400_000L))
        joiner.known = owner.known
        settle(owner, joiner)
        assertTrue(owner.sends && joiner.sends && joiner.use.reads(joiner.now + 90 * 86_400_000L))
    }

    @Test
    fun afterItIsTurnedOffWhatIsUnderWayStillArrives() {
        val (owner, joiner) = Phone(isOwner = true, wants = true) to Phone(isOwner = false, wants = true)
        settle(owner, joiner)
        joiner.wants = false
        settle(owner, joiner)
        for (phone in listOf(owner, joiner)) {
            assertFalse(phone.sends)
            assertTrue(phone.use.reads(phone.now + 7 * 86_400_000L))
            assertFalse(phone.use.reads(phone.now + 9 * 86_400_000L))
        }
        joiner.wants = true
        settle(owner, joiner)
        assertTrue(owner.sends && joiner.sends && joiner.use.reads(joiner.now + 90 * 86_400_000L))
    }

    @Test
    fun onlyTheOwnerChoosesTheRoute() {
        val owner = QuilibriumUse(route = route, said = true, saidHas = 1)
        assertEquals(route, owner.afterHearing(QuilibriumWord(true, 1, route.copy(revision = 5)), isOwner = true, nowMs = 1).route)
        val joiner = QuilibriumUse().afterHearing(QuilibriumWord(true, 1, route), isOwner = false, nowMs = 1)
        assertEquals(route, joiner.afterHearing(QuilibriumWord(true, 1, route.copy(secret = "00".repeat(32))), isOwner = false, nowMs = 1).route, "the same revision")
        for (bad in listOf(
            route.copy(secret = "2a"), route.copy(config = ""), route.copy(config = "zz"), route.copy(nodes = emptyList()), route.copy(copies = 4),
            route.copy(nodes = List(3) { nodes[0] }), route.copy(revision = 0),
        )) assertNull(QuilibriumUse().afterHearing(QuilibriumWord(true, 1, bad), isOwner = false, nowMs = 1).route, "$bad")
    }

    @Test
    fun oneCopyIsOnOurNodesAndTheOtherOnSomebodyElses() {
        fun known(name: String, operator: String) = KnownNode(QuilibriumNode("$name:8340", "Qm$name"), operator)
        val ours = List(3) { known("ours$it", OUR_OPERATOR) }
        val others = List(4) { known("other$it", "Club ${it / 2}") }
        val chosen = (1..60).map { chat -> nodesForChat(ours + others) { PlatformCrypto.sha256("$chat|${it.node.address}".toByteArray()).toHexLower() }.map { it.address } }
        for (nodes in chosen) {
            assertEquals(listOf(true, false, false, true), nodes.map { it.startsWith("ours") }, "$nodes")
            assertEquals(2, nodes.filter { it.startsWith("other") }.distinctBy { it[5].digitToInt() / 2 }.size, "of two operators")
        }
        assertEquals(3 + 4, chosen.flatMap { it.take(2) }.distinct().size, "chats are spread over all of them")
        assertEquals(4, nodesForChat(others) { it.node.address }.distinct().size, "also without ours")
        assertEquals(3, nodesForChat(ours) { it.node.address }.size)
        assertEquals(emptyList(), nodesForChat(emptyList()) { "" })
    }

    @Test
    fun chatsThatNobodyWakesAreReadLessOften() {
        val (hour, week) = 3_600_000L to 7 * 86_400_000L
        assertEquals(10 * 60_000L, readAgainAfterMs(serversTell = true, quietForMs = hour))
        assertEquals(60 * 60_000L, readAgainAfterMs(serversTell = true, quietForMs = week))
        assertEquals(15_000L, readAgainAfterMs(serversTell = false, quietForMs = hour), "nobody else says that something is there")
        assertEquals(40_000L, readAgainAfterMs(serversTell = false, quietForMs = 48 * hour), "a call rings for a minute")
        assertEquals(5 * 60_000L, readAgainAfterMs(serversTell = false, quietForMs = week))
        assertEquals(10 * 60_000L, readAgainAfterMs(serversTell = true, quietForMs = -hour), "from a phone whose clock is ahead")
    }

    @Test
    fun serversCanAllBeSilentAtOnce() {
        val outages = ServerOutages()
        listOf("a", "b").forEach { outages.failed(it, 1_000, 1_100) }
        assertFalse(outages.isDown("a"), "perhaps the phone has no connection")
        assertTrue(outages.isSilent("a") && outages.isSilent("b") && outages.isSilentNow("a", 1_200))
        assertFalse(outages.isSilentNow("a", 60_000), "time to ask again")
        outages.answered("a", 61_000)
        assertFalse(outages.isSilent("a") || outages.isSilentNow("a", 61_001))
        assertTrue(outages.isSilent("b"))
    }

    @Test
    fun aChatWithoutQuilibriumSaysNothingAboutIt() {
        fun event(word: QuilibriumWord?) =
            HaydnEvent(eventIdHex = "b".repeat(32), createdAtMs = 1, kind = EventKind.ChatServers(listOf("https://a.example"), 3, word))
        val sent = event(QuilibriumWord(true, 1, route))
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        assertFalse("quilibrium" in event(null).encode().decodeToString(), "nothing new for chats without it")
        val biggest = route.copy(config = "ab".repeat(8 * 1024))
        assertEquals(biggest, (HaydnEvent.decode(event(QuilibriumWord(true, 1, biggest)).encode()).kind as EventKind.ChatServers).quilibrium?.route)
        assertFailsWith<IllegalArgumentException> { event(null).copy(kind = EventKind.ChatServers(emptyList(), 3)).encode() }
    }

    @Test
    fun theSecretForAccountNewsIsKept() {
        val heard = QuilibriumUse().afterHearing(QuilibriumWord(on = true, news = "ab"), isOwner = true, nowMs = 1)
        assertEquals("ab", heard.news)
        assertEquals("ab", heard.afterHearing(QuilibriumWord(on = false), isOwner = true, nowMs = 2).news, "\"off\" doesn't say it")
    }
}
