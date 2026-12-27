package chat.haydn.shared

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RequestsTogetherTest {
    private fun frame(requests: List<ByteArray>): ByteArray =
        ByteBuffer.allocate(requests.sumOf { 4 + it.size }).apply { requests.forEach { putInt(it.size).put(it) } }.array()

    private fun answers(framed: ByteArray): List<ByteArray?> {
        val rest = ByteBuffer.wrap(framed)
        return buildList { while (rest.hasRemaining()) rest.getInt().let { size -> add(if (size == -1) null else ByteArray(size).also(rest::get)) } }
    }

    @Test
    fun theyRunAtTheSameTimeAndAreAnsweredInTheirOrder() {
        val requests = List(20) { n -> ByteArray(n) { n.toByte() } }
        // Only goes on once five are here at the same time.
        val together = CyclicBarrier(5)
        val given = answers(exchangeTogether(frame(requests), atOnce = 5) { request -> together.await(20, TimeUnit.SECONDS); request + 1 })
        assertEquals(20, given.size)
        requests.forEachIndexed { n, request -> assertContentEquals(request + 1, given[n]) }
    }

    @Test
    fun afterAFailureNoneIsStartedAnyMore() {
        val asked = AtomicInteger()
        val requests = List(50) { byteArrayOf(it.toByte()) }
        val given = answers(exchangeTogether(frame(requests), atOnce = 1) { request -> if (asked.incrementAndGet() == 4) throw IOException("down") else request })
        assertEquals(4, asked.get())
        assertEquals(50, given.size)
        assertTrue(given.take(3).all { it != null } && given.drop(3).all { it == null })
        assertFailsWith<IOException> { exchangeTogether(frame(requests), atOnce = 5) { throw IOException("down") } }
    }
}
