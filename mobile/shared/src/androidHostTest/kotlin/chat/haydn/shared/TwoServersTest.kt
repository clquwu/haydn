package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TwoServersTest {
    private val own = listOf("https://a.example", "https://b.example/", "https://c.example")

    @Test
    fun theSecondServerIsAnotherOneOfMine() {
        assertNull(chooseSecondServer("g", "https://a.example", listOf("https://a.example/"), null))
        val chosen = (1..40).map { chooseSecondServer("chat $it", "https://a.example/", own, null) }.toSet()
        assertEquals(setOf<String?>("https://b.example", "https://c.example"), chosen, "chats are spread")
        assertEquals(chooseSecondServer("x", "https://a.example", own, null), chooseSecondServer("x", "https://a.example", own.reversed(), null))
    }

    @Test
    fun somebodyElsesServerComesFirst() {
        fun listed(address: String, operator: String) = ListedServer(address, operator, "", "0".repeat(64))
        val list = ServerList(1, 1, listOf(listed("https://a.example", "Haydn"), listed("https://b.example", "Haydn"), listed("https://c.example", "Club")))
        repeat(20) { assertEquals("https://c.example", chooseSecondServer("chat $it", "https://a.example", own, list)) }
    }

    @Test
    fun theOwnerTellsBothServers() {
        fun event(vararg servers: String) = HaydnEvent(eventIdHex = "b".repeat(32), createdAtMs = 1, kind = EventKind.ChatServers(servers.toList()))
        val sent = event("https://a.example", "https://b.example")
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        assertFailsWith<IllegalArgumentException> { event().encode() }
        assertFailsWith<IllegalArgumentException> { event("https://a.example", "https://b.example", "https://c.example").encode() }
    }
}
