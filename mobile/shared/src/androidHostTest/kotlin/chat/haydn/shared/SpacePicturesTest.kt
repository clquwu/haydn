package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SpacePicturesTest {
    @Test
    fun picturesComeOnceTheServerAnswersAgain() = runTest {
        val wanted = Channel<String>(Channel.UNLIMITED)
        val asked = ArrayList<Pair<Long, Set<String>>>()
        val shown = HashSet<String>()
        var works = false
        val loading = launch {
            loadSpacePictures(wanted, {}, { who ->
                asked += currentTime to who
                if (works) SpacePictures(who.associateWith { ByteArray(1) }, emptySet()) else SpacePictures(emptyMap(), who)
            }) { account, _ -> shown += account }
        }
        wanted.send("ann"); wanted.send("bob")
        advanceTimeBy(400_000)
        assertEquals(listOf(200L, 30_200L, 90_200L, 210_200L, 330_200L), asked.map { it.first }, "now and then, not all the time")
        assertEquals(emptySet(), shown)
        works = true
        advanceTimeBy(120_000)
        assertEquals(setOf("ann", "bob"), shown)
        assertEquals(6, asked.size)
        advanceTimeBy(3_600_000)
        assertEquals(6, asked.size, "nothing is missing")
        wanted.send("cleo")
        advanceTimeBy(1_000)
        assertEquals(setOf("cleo"), asked.last().second)
        loading.cancel()
    }

    @Test
    fun aClosedAppDoesNotAskAgain() = runTest {
        val wanted = Channel<String>(Channel.UNLIMITED)
        val open = Channel<Unit>()
        var asked = 0
        val loading = launch { loadSpacePictures(wanted, { open.receive() }, { asked++; SpacePictures(emptyMap(), it) }) { _, _ -> } }
        wanted.send("ann")
        advanceTimeBy(3_600_000)
        assertEquals(1, asked)
        open.send(Unit)
        runCurrent()
        assertEquals(2, asked)
        loading.cancel()
    }
}
