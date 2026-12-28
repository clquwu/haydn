package chat.haydn.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SortChannelsTest {
    @Test fun aChannelMovesOneStepAndStaysAtTheEnds() {
        val list = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), list.moved(0, 1))
        assertEquals(listOf("a", "c", "b"), list.moved(2, -1))
        assertEquals(list, list.moved(0, -1))
        assertEquals(list, list.moved(2, 1))
    }
}
