package chat.haydn.shared

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking

class HeldQuestionsTest {
    /** One request: what it asked, and the way to answer it. */
    private class Asked(val body: String, val socket: Socket) {
        fun answer(json: String) = socket.getOutputStream().run {
            write("HTTP/1.1 200 OK\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json".toByteArray())
            flush()
        }
    }

    private fun withServer(test: suspend CoroutineScope.(HttpRelayClient, String, LinkedBlockingQueue<Asked>) -> Unit) {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            val asked = LinkedBlockingQueue<Asked>()
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val socket = server.accept()
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                        val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
                        asked += Asked(input.readNBytes(length).decodeToString(), socket)
                    }
                }
            }
            val url = "http://127.0.0.1:${server.localPort}"
            runBlocking { test(this, HttpRelayClient(listOf(url), autoTwoHopOhttp = false), url, asked) }
        }
    }

    private fun LinkedBlockingQueue<Asked>.next() = checkNotNull(poll(10, TimeUnit.SECONDS)) { "Nothing was asked" }

    @Test
    fun theFirstQuestionHasNoTimeAndTheNextOneCanWait() = withServer { relay, url, asked ->
        val channel = "ab".repeat(32)
        val first = async(Dispatchers.IO) { relay.awaitWake(listOf(channel), url, null, 60) }
        asked.next().run {
            assertEquals("""{"channels":["$channel"],"wait_seconds":60}""", body)
            answer("""{"now":7,"channels":{},"waits":true}""")
        }
        assertEquals(WakeReport(7, waits = true), first.await())
        val second = async(Dispatchers.IO) { relay.awaitChanges(listOf(channel), url, "s", listOf(3), 60) }
        asked.next().run {
            assertEquals("""{"names":["$channel"],"since":"s","marks":[3],"wait_seconds":60}""", body)
            // An older server doesn't say whether it waits.
            answer("""{"since":"s","marks":[3]}""")
        }
        assertFalse(second.await().waits)
    }

    @Test
    fun aQuestionThatNobodyWaitsForEndsItsConnection() = withServer { relay, url, asked ->
        val question = async(Dispatchers.IO) { relay.awaitWake(listOf("ab".repeat(32)), url, 7, 120) }
        val connection = asked.next().socket
        val startedAt = System.nanoTime()
        question.cancelAndJoin()
        connection.soTimeout = 5_000
        assertEquals(-1, runCatching { connection.getInputStream().read() }.getOrElse { if ("reset" in it.message.orEmpty()) -1 else throw it })
        assertTrue(System.nanoTime() - startedAt < 5_000_000_000L)
    }

    @Test
    fun givingUpBeforeTheConnectionWasMadeStillEndsIt() {
        val question = HeldQuestion(60)
        question.started(java.net.URL("http://127.0.0.1:1").openConnection() as java.net.HttpURLConnection)
        question.giveUp()
        assertFalse(runCatching { question.sent() }.isSuccess)
        assertFalse(question.arrived)
    }

    @Test
    fun noQuestionNamesMoreChatsThanAServerTakes() {
        val marks = mapOf("me" to 7L) + (1..1_100).associate { "chat $it" to it.toLong() }
        val questions = marks.inQuestions()
        assertEquals(listOf(500, 500, 101), questions.map { it.first.size })
        assertEquals(marks.toList(), questions.flatMap { (names, numbers) -> names.zip(numbers) })
    }

    @Test
    fun onlyTheSameAnswersTwiceMeanThatNothingIsNew() {
        fun news(mark: Long, silent: Set<String> = setOf("https://b.example")) =
            News(mapOf("chat" to ChangeMark("https://a.example", "s", mark)), emptyMap(), silent)
        val memory = ChangeMemory()
        memory.last = news(1)
        assertTrue(memory.changedSince)
        memory.last = news(1)
        assertFalse(memory.changedSince)
        memory.last = news(2)
        assertTrue(memory.changedSince)
        memory.last = news(2, silent = emptySet())
        assertTrue(memory.changedSince, "a server is back")
    }
}
