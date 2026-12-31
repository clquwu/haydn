package chat.haydn.shared

import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** With two real servers, where the program is there: HAYDN_RELAY=…/haydn-relay. */
class RealServersTest {
    private val folder = Files.createTempDirectory("haydn-real").toFile()

    private fun server(port: Int, other: Int): Process {
        val process = ProcessBuilder(
            System.getenv("HAYDN_RELAY"), "--listen", "127.0.0.1:$port", "--public-origin", "127.0.0.1:$port", "--data-dir", File(folder, "$port").path, "--operator", "Test-$port",
        ).redirectErrorStream(true).redirectOutput(File(folder, "$port.log")).apply { environment()["HAYDN_OHTTP_ALLOWED_TARGETS"] = "http://127.0.0.1:$other" }.start()
        repeat(200) {
            if (runCatching { java.net.Socket("127.0.0.1", port).close() }.isSuccess) return process
            Thread.sleep(50)
        }
        error("It didn't start: " + File(folder, "$port.log").readText().takeLast(500))
    }

    private fun random() = Random.nextBytes(32).toHexLower()

    @Test
    fun oneConnectionCarriesAllQuestionsAndComesBackAfterAnOutage() {
        if (System.getenv("HAYDN_RELAY") == null) return
        val (target, between) = List(2) { ServerSocket(0) }.map { it.localPort.also { _ -> it.close() } }
        var answering = server(target, between)
        val passing = server(between, target)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                val url = "http://127.0.0.1:$target"
                val relay = HttpRelayClient(listOf(url), ohttpGatewayUrl = "http://127.0.0.1:$between", lines = QuestionLines(scope, HoldTimes()))
                assertTrue(relay.hasLineTo(url))
                val standing = StandingQuestions(scope) { server, question -> relay.askOnLine(question, server) }
                val chats = List(20) { listOf(random(), random()) }
                val known = withTimeout(20_000) { standing.marksOf(url, chats) }
                assertEquals(40, known.size)
                // Questions about device lists go the same way. Nobody published one here.
                val lists = RecordWatch(scope, System::currentTimeMillis) { server, question -> relay.askOnLine(question, server) }
                val people = List(3) { random() }
                lists.watch(url, people, 60)
                assertEquals(RecordWatch.NOT_HERE, withTimeout(10_000) { lists.markNow(url, people[1]) })
                // Alerts ring through the same connection, and nobody else's.
                val channels = List(20) { random() }
                val now = relay.askOnLine(WakeQuestion(channels.take(1)), url).now
                val waiting = channels.map { async(Dispatchers.IO) { runCatching { relay.askOnLine(WakeQuestion(listOf(it), now, 120), url) } } }
                delay(3_000)
                assertTrue(waiting.none { it.isCompleted })
                relay.postWake(channels[7], WakeKind.MESSAGE, url)
                assertEquals(setOf(channels[7]), withTimeout(10_000) { waiting[7].await() }.getOrThrow().channels.keys)
                delay(1_000)
                assertEquals(1, waiting.count { it.isCompleted })
                // The other server is gone for a while.
                val news = async { standing.awaitOther(url, known) }
                delay(300)
                answering.destroyForcibly().waitFor()
                assertFalse(withTimeout(20_000) { news.await() })
                assertEquals(null, withTimeout(20_000) { lists.markNow(url, people[1]) })
                assertTrue(waiting.filterIndexed { i, _ -> i != 7 }.all { withTimeout(20_000) { it.await() }.exceptionOrNull() is IOException })
                answering = server(target, between)
                val backAt = System.currentTimeMillis()
                val again = withTimeout(60_000) {
                    while (true) {
                        try { return@withTimeout standing.marksOf(url, chats) } catch (e: IOException) { println("${(System.currentTimeMillis() - backAt) / 1000.0} s: ${e.message}"); delay(500) }
                    }
                    @Suppress("UNREACHABLE_CODE") known
                }
                assertEquals(known.keys, again.keys)
            }
        } finally {
            scope.cancel()
            answering.destroyForcibly(); passing.destroyForcibly()
            folder.deleteRecursively()
        }
    }
}
