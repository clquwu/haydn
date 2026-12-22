package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class RingingIceBufferTest {
    @Test
    fun keepsCandidatesInOrderUntilTheCallIsAnswered() {
        val buffer = RingingIceBuffer<String>()
        buffer.add("call", "alice", "one")
        buffer.add("other", "carol", "stale")
        buffer.add("call", "alice", "two")
        assertEquals(listOf("alice" to "one", "alice" to "two"), buffer.take("call"))
        assertEquals(emptyList(), buffer.take("call"))
        assertEquals(emptyList(), buffer.take("other"))
    }

    @Test
    fun dropsTheOldestCallAndExtraCandidates() {
        val buffer = RingingIceBuffer<Int>(maxCalls = 2, maxPerCall = 3)
        repeat(5) { buffer.add("first", "alice", it) }
        assertEquals(3, buffer.take("first").size)
        for (call in listOf("a", "b", "c")) buffer.add(call, "alice", 1)
        assertEquals(emptyList(), buffer.take("a"))
    }
}
