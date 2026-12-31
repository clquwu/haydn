package chat.haydn.shared

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AddressServerTest {
    private val ours = listOf("a.example" to 3478, "b.example" to 3478)
    private val public = listOf("one.example:3478", "two.example:19302", "three.example:3478")

    /** Which one is chosen while only [up] answer, and who was asked. */
    private fun find(vararg up: String, account: String = "me", own: List<Pair<String, Int>> = ours): Pair<String?, Set<String>> {
        val asked = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val found = runBlocking { findAddressServer(own, public, account, answers = { (host, port) -> asked += "$host:$port"; "$host:$port" in up }) }
        return found to asked
    }

    @Test
    fun oursComesFirstAndNobodyElseHearsOfIt() {
        val (found, asked) = find("b.example:3478", *public.toTypedArray())
        assertEquals("b.example:3478", found)
        assertEquals(setOf("a.example:3478", "b.example:3478"), asked)
    }

    @Test
    fun onlyOnePublicOneIsAskedWhileItAnswers() {
        val (found, asked) = find(*public.toTypedArray())
        assertTrue(found in public)
        assertEquals(1, asked.count { it in public })
        assertEquals(found, find(*public.toTypedArray()).first, "the same next time")
        assertEquals(3, (1..40).map { find(*public.toTypedArray(), account = "account $it").first }.toSet().size, "not the same for everybody")
        // Another one if it is gone.
        assertTrue(find(*(public - found!!).toTypedArray()).first in public - found)
    }

    @Test
    fun withoutAnAnswerThereIsNone() {
        assertNull(find().first)
        assertNull(runBlocking { findAddressServer(emptyList(), emptyList(), "me") { true } })
        assertNull(runBlocking { findAddressServer(emptyList(), listOf("no port in it:x"), "me") { true } })
    }

    @Test
    fun onlyARealAnswerCounts() {
        fun answersWith(change: (ByteArray) -> ByteArray): Boolean = DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            val answering = thread {
                runCatching {
                    while (true) {
                        val question = DatagramPacket(ByteArray(100), 100)
                        server.receive(question)
                        assertEquals("000100002112a442", question.data.copyOf(8).toHexLower())
                        assertEquals(20, question.length)
                        val answer = change("01010000".hexToBytes() + question.data.copyOfRange(4, 20))
                        server.send(DatagramPacket(answer, answer.size, question.socketAddress))
                    }
                }
            }
            tellsAddress("127.0.0.1" to server.localPort).also { server.close(); answering.join() }
        }
        assertTrue(answersWith { it })
        assertFalse(answersWith { it.also { answer -> answer[1] = 0x11 } }, "refused")
        assertFalse(answersWith { it.also { answer -> answer[10]++ } }, "to another question")
        assertFalse(answersWith { it.copyOf(10) }, "cut off")
    }

    /** Otherwise each call would wait for answers that can't come. */
    @Test
    fun aNetworkThatBlocksUdpIsNotAsked() {
        fun server(vararg urls: String) = TurnCredentials(urls = urls.toList(), username = "u", credential = "c", ttlSeconds = 600)
        val udp = server("turn:a.example:3478?transport=udp")
        assertFalse(listOf(udp).needTcp())
        assertFalse(emptyList<TurnCredentials>().needTcp())
        assertTrue(listOf(udp, server("turn:b.example:3478?transport=udp", "turn:b.example:3478?transport=tcp")).needTcp())
    }

    /** For a file: a server that keeps the chat could tell by the time which chat it is for. */
    @Test
    fun aServerWithoutThisChatIsAskedFirst() {
        val own = listOf("https://a.example/", "https://b.example")
        val listed = listOf("https://a.example", "https://b.example", "https://c.example", "https://d.example:8443")
        for (me in 1..20) {
            assertEquals(listOf("b.example", "a.example"), placesForAddress(own, emptyList(), listOf("https://A.example"), "$me").map { it.first })
            val all = placesForAddress(own, listed, own, "$me")
            assertEquals(setOf("c.example" to 3478, "d.example" to 3478), all.take(2).toSet())
            assertEquals(4, all.size)
            assertEquals(all, placesForAddress(own.reversed(), listed.reversed(), own, "$me"), "always the same order")
        }
        assertEquals(listOf("::1" to 3478), placesForAddress(listOf("http://[::1]:8787", "nonsense", ""), emptyList(), emptyList(), "me"))
    }

    /** Our two servers count as one, also when only one of them has the chat, or when that one is down. */
    @Test
    fun whoeverPassesOnIsAskedBeforeAllServersOfTheOneWhoKeepsTheChat() {
        val list = ServerList(1, 1, listOf(
            ListedServer("https://a.example", "Haydn", identity = "0".repeat(64), known = true), ListedServer("https://b.example", "Haydn", identity = "0".repeat(64), known = true), ListedServer("https://ny.example", "Club", identity = "0".repeat(64)),
        ))
        val (a, b, ny) = list.servers.map { it.address }
        for (me in 1..20) for (down in listOf(null, a)) for (ofChat in listOf(listOf(a), listOf(a, b))) {
            val isDown = { server: String -> server == down }
            val asked = placesForAddress(listOf(a, b).filterNot(isDown), list.servers.map { it.address }.filterNot(isDown), ofChat, "$me", ServerChoice(list), isDown).map { it.first }
            assertEquals("ny.example", asked.first(), "$ofChat without $down")
            assertEquals(list.servers.map { it.address }.filterNot(isDown).size, asked.size)
        }
        // While that one is down, too, one of ours is better than none.
        assertEquals("b.example", placesForAddress(listOf(b), listOf(b), listOf(a, b), "me", ServerChoice(list)) { it != b }.first().first)
    }

    @Test
    fun oneIsAskedAtATimeAndNotForEachFile() = runBlocking {
        var now = 0L
        var up = setOf("a.example")
        val asked = mutableListOf<String>()
        val address = AddressForFiles({ now }) { (host, _) -> asked += host; host in up }
        val places = listOf("a.example" to 3478, "b.example" to 3478, "c.example" to 3478, "d.example" to 3478)
        repeat(5) { assertEquals("a.example:3478", address.find(places, public, "me", network = 1)) }
        assertEquals(listOf("a.example"), asked)
        // Another network, a chat on other servers, or after ten minutes.
        address.find(places, public, "me", network = 2)
        address.find(places.reversed(), public, "me", network = 2)
        assertEquals(listOf("a.example", "a.example", "d.example", "c.example", "b.example"), asked.take(5))
        asked.clear()
        up = emptySet()
        now += 10 * 60_000
        repeat(5) { assertNull(address.find(places, listOf("one.example:3478"), "me", network = 2)) }
        assertEquals(listOf("a.example", "b.example", "c.example", "one.example"), asked, "the public one last, and nobody again")
    }
}
