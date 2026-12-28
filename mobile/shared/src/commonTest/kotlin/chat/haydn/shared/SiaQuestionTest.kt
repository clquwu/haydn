package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class SiaQuestionTest {
    private var now = 1_000L
    private val question = SiaQuestion { now }

    @Test
    fun `all photos of a chat ask once`() = runTest {
        val photos = List(5) { async(start = CoroutineStart.UNDISPATCHED) { question.ask() } }
        assertTrue(question.open.first())
        question.answer(SiaAnswer.ONCE)
        assertEquals(List(5) { SiaAnswer.ONCE }, photos.awaitAll())
        assertFalse(question.open.first())
        // Once is not always.
        val next = async(start = CoroutineStart.UNDISPATCHED) { question.ask() }
        assertTrue(question.open.first())
        question.answer(SiaAnswer.ALWAYS)
        assertEquals(SiaAnswer.ALWAYS, next.await())
    }

    @Test
    fun `after wait it is quiet for ten minutes`() = runTest {
        val photo = async(start = CoroutineStart.UNDISPATCHED) { question.ask() }
        question.answer(SiaAnswer.WAIT)
        assertEquals(SiaAnswer.WAIT, photo.await())
        now += 10 * 60_000L - 1
        assertEquals(SiaAnswer.WAIT, question.ask())
        now++
        val later = async(start = CoroutineStart.UNDISPATCHED) { question.ask() }
        assertTrue(question.open.first())
        later.cancel()
    }

    @Test
    fun `the question goes when nobody waits any more`() = runTest {
        val (first, second) = List(2) { async(start = CoroutineStart.UNDISPATCHED) { question.ask() } }
        first.cancel()
        first.join()
        assertTrue(question.open.first())
        second.cancel()
        second.join()
        assertFalse(question.open.first())
        // An answer that comes too late changes nothing.
        question.answer(SiaAnswer.WAIT)
        val next = async(start = CoroutineStart.UNDISPATCHED) { question.ask() }
        assertTrue(question.open.first())
        next.cancel()
    }

    @Test
    fun `a proxy or the switch keeps the phone away from the nodes`() {
        assertTrue(HaydnAppState().readsFromSia)
        assertFalse(HaydnAppState(hideFromSia = true).readsFromSia)
        assertFalse(HaydnAppState(socks5ProxyAddress = "127.0.0.1:9050").readsFromSia)
    }
}
