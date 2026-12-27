package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChangeWatchTest {
    private val watch = ChangeWatch()
    private fun mark(number: Long, since: String = "a") = ChangeMark("https://s.example", since, number)

    @Test
    fun aChatIsLeftAloneOnlyAfterTwoCompleteLooks() {
        assertTrue(watch.hasNews("chat", mark(0)), "never looked at, even if nothing happened since the server started")
        assertFalse(watch.needsOnlySecondLook("chat", mark(1)))
        watch.looked("chat", mark(1), finished = true)
        assertTrue(watch.hasNews("chat", mark(1)))
        assertTrue(watch.needsOnlySecondLook("chat", mark(1)))
        watch.looked("chat", mark(1), finished = true)
        assertFalse(watch.hasNews("chat", mark(1)))
        assertFalse(watch.needsOnlySecondLook("chat", mark(1)) || watch.needsOnlySecondLook("chat", mark(2)), "or it would go on without a pause")
        watch.looked("failing", mark(1), finished = false)
        assertFalse(watch.needsOnlySecondLook("failing", mark(1)))
        assertTrue(watch.hasNews("chat", mark(2)))
        assertTrue(watch.hasNews("other", mark(1)))
    }

    @Test
    fun aLookThatEndedEarlyDoesNotCount() {
        watch.looked("chat", mark(1), finished = true)
        watch.looked("chat", mark(1), finished = false)
        watch.looked("chat", mark(1), finished = true)
        assertTrue(watch.hasNews("chat", mark(1)))
        watch.looked("chat", mark(1), finished = true)
        assertFalse(watch.hasNews("chat", mark(1)))
        // Something new arrived in between: the older look says nothing about it.
        watch.looked("chat", mark(2), finished = true)
        assertTrue(watch.hasNews("chat", mark(2)))
    }

    /** The first server settled, then the other one was asked for a while. */
    @Test
    fun theFirstServersOldMarkSaysNothingAfterALookAtTheOther() {
        for (finished in listOf(true, false)) {
            repeat(2) { watch.looked("chat", mark(1), finished = true) }
            assertFalse(watch.hasNews("chat", mark(1)))
            watch.looked("chat", mark(7, since = "b"), finished)
            assertTrue(watch.hasNews("chat", mark(1)), "$finished")
        }
    }

    @Test
    fun aChatWithMoreToReadIsNotLeftWaiting() {
        val memory = ChangeMemory()
        memory.looked("chat", finished = false, broughtSomething = true)
        assertTrue("chat" in memory.hasMore)
        memory.looked("chat", finished = false, broughtSomething = false)
        assertFalse("chat" in memory.hasMore, "its server is away, so asking again brings nothing")
        memory.looked("chat", finished = false, broughtSomething = true)
        memory.looked("chat", finished = true, broughtSomething = true)
        assertFalse("chat" in memory.hasMore)
    }

    @Test
    fun afterARestartEverythingIsNew() {
        repeat(2) { watch.looked("chat", mark(1), finished = true) }
        assertTrue(watch.hasNews("chat", mark(1, since = "b")))
    }
}
