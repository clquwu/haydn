package chat.haydn.shared

import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ErasureTest {
    private val folder = createTempDirectory().toFile().apply { deleteOnExit() }
    private val marker = File(folder, "erasing")

    /** Wherever it stops, the next start knows without the saved state, and goes on until everything is gone. */
    @Test
    fun anInterruptedErasureIsFinishedByTheNextStart() {
        val files = listOf("key", "witness", "state").map { File(folder, it) }
        for (stopAfter in 0..files.size) {
            files.forEach { it.writeText("old") }
            assertFalse(Erasure(marker).unfinished, "a phone that isn't being erased never is")
            assertFailsWith<IOException> {
                Erasure(marker).run {
                    files.take(stopAfter).forEach { it.delete() }
                    throw IOException("closed")
                }
            }
            assertTrue(Erasure(marker).unfinished)
            assertEquals(0L, marker.length(), "it says nothing")

            Erasure(marker).run { files.forEach { it.delete() } }
            assertFalse(Erasure(marker).unfinished)
            assertTrue(files.none { it.exists() })
        }
        folder.deleteRecursively()
    }
}
