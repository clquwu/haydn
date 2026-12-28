package chat.haydn.shared

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GivingWayTest {
    private val way = GivingWay()

    @Test
    fun aCheckStopsForSomebodyWhoWaits() = runBlocking {
        assertTrue(way.during { assertFalse(way.mustStop()) })
        val request = way.request()
        assertFalse(way.during { assertTrue(way.mustStop()) }, "it has to run again")
        request.end()
        assertTrue(way.during { assertFalse(way.mustStop()) })
    }

    @Test
    fun nothingElseIsCutOff() {
        way.request()
        assertFalse(way.mustStop(), "sending a message must not stop for the next one")
    }

    @Test
    fun endingTwiceCountsOnce() = runBlocking {
        val first = way.request()
        val second = way.request()
        first.end()
        first.end()
        assertFalse(way.during { assertTrue(way.mustStop()) }, "the second one still waits")
        second.end()
        assertTrue(way.during { assertFalse(way.mustStop()) })
    }

    @Test
    fun aCheckThatFailsLeavesNothingBehind() = runBlocking {
        runCatching { way.during { error("no connection") } }
        way.request()
        assertFalse(way.mustStop())
    }
}
