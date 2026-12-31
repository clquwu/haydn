package chat.haydn.shared

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserSessionTest {
    @Test
    fun aNewNameAloneIsNewsForTheBrowser() {
        val session = BrowserSession()
        assertFalse(session.has(emptyList(), emptyList(), "Ada"), "an account without chats has a name too")
        session.order = listOf("chat")
        session.me = "Ada"
        assertTrue(session.has(listOf("chat"), emptyList(), "Ada"))
        assertFalse(session.has(listOf("chat"), listOf("secret"), "Ada"), "a chat was locked")
        assertFalse(session.has(listOf("chat"), emptyList(), "Grace"))
        session.restart("epoch")
        assertFalse(session.has(emptyList(), emptyList(), "Ada"))
    }

    @Test
    fun aSlowServerHoldsUpNothingButItsOwnBrowser() = runTest {
        val session = BrowserSession()
        val sent = mutableListOf<Byte>()
        var failures = 0
        fun send(post: suspend (ByteArray) -> Unit) =
            session.send(this, List(8) { byteArrayOf(it.toByte()) }, post = { post(it); sent += it[0] }, failed = { failures++ })
        send { delay(20_000) }
        assertEquals(0, currentTime, "whoever asked goes on at once")
        assertTrue(session.isBusy)
        advanceTimeBy(100_000)
        assertTrue(session.isBusy)
        advanceUntilIdle()
        assertFalse(session.isBusy)
        assertEquals(List(8) { it.toByte() }, sent)

        sent.clear()
        send { if (it[0] == 2.toByte()) throw IOException("no answer") }
        advanceUntilIdle()
        assertEquals(listOf<Byte>(0, 1), sent, "nothing follows what got lost")
        assertEquals(1, failures)

        // Full until the browser has read some of it.
        sent.clear()
        var refused = 0
        send { if (it[0] == 2.toByte() && refused++ < 2) throw IOException("HTTP 429") }
        advanceUntilIdle()
        assertEquals(List(8) { it.toByte() }, sent)
        assertEquals(1, failures, "nothing is sent twice")

        // Removed on the phone.
        sent.clear()
        send { delay(1_000) }
        advanceTimeBy(1_500)
        session.stop()
        advanceUntilIdle()
        assertEquals(listOf<Byte>(0), sent)
        assertEquals(1, failures)
    }
}

class BrowserPollsTest {
    private val mail = listOf(1L to ByteArray(1))
    private fun link(token: String) = BrowserLink("11", token, "https://$token.example", used = true)

    @Test
    fun aSilentServerHoldsUpNeitherTheSyncNorOtherBrowsers() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val polls = BrowserPolls(scope)
        val silent = CompletableDeferred<Unit>()
        val asked = AtomicInteger()
        val links = mapOf("a" to link("a"), "b" to link("b"), "c" to link("c"))
        suspend fun round() = polls.collect(links, waitMs = 300) { id, _ ->
            if (id == "b") { asked.incrementAndGet(); silent.await() }
            if (id == "c") error("Refused")
            mail
        }
        val first = round()
        assertEquals(setOf("a", "c"), first.keys)
        assertEquals(mail, first.getValue("a").requests.getOrThrow())
        assertTrue(first.getValue("c").requests.isFailure)
        assertEquals(setOf("a", "c"), round().keys)
        assertEquals(1, asked.get(), "still the same request")
        val again = polls.collect(mapOf("b" to link("new")), waitMs = 5_000) { _, _ -> mail }
        assertEquals("new", again.getValue("b").tokenHex, "linked again")
        round()
        silent.complete(Unit)
        // The browser was removed meanwhile. The sync sees by the token which link this was for.
        assertEquals("b", polls.collect(emptyMap()) { _, _ -> mail }.getValue("b").tokenHex)
        scope.cancel()
    }
}
