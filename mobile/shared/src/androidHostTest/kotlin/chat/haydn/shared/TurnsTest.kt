package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class TurnsTest {
    @Test
    fun twoThatWantTheSameFileLoadItOnce() = runBlocking {
        val turns = Turns()
        var kept: String? = null
        var loads = 0
        val all = (1..5).map { async { turns.oneAtATime("file") { kept ?: run { loads++; yield(); "content".also { kept = it } } } } }.awaitAll()
        assertEquals(List(5) { "content" }, all)
        assertEquals(1, loads)
        assertEquals(0, turns.size)
    }

    @Test
    fun othersDoNotWaitAndAFailureFreesTheTurn() = runBlocking {
        val turns = Turns()
        val open = CompletableDeferred<Unit>()
        val slow = launch { turns.oneAtATime("a") { open.await() } }
        yield()
        assertEquals(1, turns.oneAtATime("b") { 1 })
        val waiting = launch { turns.oneAtATime("a") {} }
        yield()
        waiting.cancelAndJoin()
        slow.cancelAndJoin()
        assertFailsWith<IllegalStateException> { turns.oneAtATime("a") { error("no connection") } }
        assertEquals(2, turns.oneAtATime("a") { 2 })
        assertEquals(0, turns.size)
    }
}
