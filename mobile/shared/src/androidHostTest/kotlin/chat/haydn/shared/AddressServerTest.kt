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
        val found = runBlocking { findAddressServer(own, public, account) { (host, port) -> asked += "$host:$port"; "$host:$port" in up } }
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
}
