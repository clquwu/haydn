package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadChoiceTest {
    private val choice = DownloadChoice(Random(1))
    private val takes = mutableMapOf<String, Long>()
    private val broken = mutableSetOf<String>()
    private val asked = mutableListOf<String>()
    private var delays = emptyMap<String, Int>()
    private var network = 0
    private var hours = 0L

    private fun TestScope.now() = DownloadChoice.Now(hours * 3_600_000 + currentTime, network, { "x > $it" }, { delays[it] })

    /** Who it came from, and after how long. */
    private suspend fun TestScope.load(servers: List<String> = listOf("a", "b"), have: Set<String> = servers.toSet()): Pair<String?, Long> {
        asked.clear()
        val from = currentTime
        val got = choice.load(choice.order(servers, now()), have, now(), backgroundScope, { asked += it; delay(takes[it] ?: 500); it to (it !in broken) }, { it.second }, {})
        return got?.first to currentTime - from
    }

    @Test
    fun aQuickServerIsAskedAlone() = runTest {
        repeat(20) { assertEquals("a" to 500L, load()) }
        assertEquals(listOf("a"), asked)
        broken += "a"
        assertEquals("b" to 1_000L, load(), "it fails at once, so the other one follows at once")
        broken += "b"
        assertNull(load().first)
    }

    @Test
    fun theOtherOneHelpsWhenItTakesLong() = runTest {
        takes["a"] = 60_000
        assertEquals("b" to DownloadChoice.LONG_MS + 500, load())
        // From then on that one is first.
        assertEquals("b" to 500L, load())
        assertEquals(listOf("b"), asked)
        // Later it gets another chance.
        hours = 3
        takes -= "a"
        assertEquals("a" to 500L, load())
    }

    @Test
    fun aSlowPhoneDoesntAskTwiceEachTime() = runTest {
        takes += mapOf("a" to 20_000L, "b" to 20_000L)
        assertEquals("a" to 20_000L, load())
        assertEquals(listOf("a", "b"), asked)
        assertEquals("a" to 20_000L, load())
        assertEquals(listOf("a"), asked, "it didn't help the last time")
        network = 1
        load()
        assertEquals(listOf("a", "b"), asked)
    }

    @Test
    fun aFileOnOneServerIsOnlyAskedForThere() = runTest {
        takes["a"] = 30_000
        assertEquals("a" to 30_000L, load(have = setOf("a")))
        assertEquals(listOf("a"), asked)
        broken += "a"
        assertEquals("b", load(have = setOf("a")).first, "another one may still have it from Sia")
    }

    @Test
    fun theCloserOneIsFirst() = runTest {
        delays = mapOf("a" to 180, "b" to 40)
        assertEquals("b", load().first)
        delays = mapOf("a" to 50, "b" to 40)
        assertEquals("a", load().first, "there is little between them")
        delays = mapOf("b" to 40)
        assertEquals("a", load().first)
    }
}
