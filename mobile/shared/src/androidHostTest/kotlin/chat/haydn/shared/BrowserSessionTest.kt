package chat.haydn.shared

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

class BrowserSessionTest {
    @Test
    fun aNewNameAloneIsNewsForTheBrowser() {
        val session = BrowserSession()
        assertFalse(session.has(emptyList(), "Ada"), "an account without chats has a name too")
        session.order = listOf("chat")
        session.me = "Ada"
        assertTrue(session.has(listOf("chat"), "Ada"))
        assertFalse(session.has(listOf("chat"), "Grace"))
        session.restart("epoch")
        assertFalse(session.has(emptyList(), "Ada"))
    }
}

class BrowserPollsTest {
    private val mail = listOf(1L to ByteArray(1))
    private fun link(token: String) = BrowserLink("11", token, "https://$token.example")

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
        silent.complete(Unit)
        // The browser was removed meanwhile. The sync sees by the token which link this was for.
        assertEquals("b", polls.collect(emptyMap()) { _, _ -> mail }.getValue("b").tokenHex)
        scope.cancel()
    }
}
