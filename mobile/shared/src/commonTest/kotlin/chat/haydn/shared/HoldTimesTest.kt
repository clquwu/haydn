package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HoldTimesTest {
    @Test
    fun aNetworkThatForgetsConnectionsGetsShorterQuestions() {
        val times = HoldTimes(Random(1))
        fun range(network: Int) = List(500) { times.next(network) }.let { it.min() to it.max() }
        assertEquals(30 to 120, range(1))
        times.brokeOff(100)
        assertEquals(12 to 50, range(1))
        repeat(5) { times.brokeOff(50) }
        assertEquals(5 to 20, range(1))
        assertEquals(30 to 120, range(2))
        // One lost answer, because the server restarted.
        times.brokeOff(120)
        repeat(19) { times.lasted() }
        assertEquals(15 to 60, range(2))
        times.lasted()
        assertEquals(30 to 120, range(2))
        assertTrue(List(50) { times.next(2) }.toSet().size > 20)
    }
}
