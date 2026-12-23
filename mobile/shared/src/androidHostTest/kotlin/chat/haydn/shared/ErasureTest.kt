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

    @Test
    fun aFileThatStaysKeepsThePhoneUnerased() {
        val chats = File(folder, "chats").apply { File(this, "stuck").mkdirs() }
        val stuck = File(chats, "stuck")
        File(stuck, "messages").writeText("old")
        File(chats, "keys").writeText("old")
        File(chats, "update").writeText("new")
        fun erase() = Erasure(marker).run { if (!chats.deleteInside { it != "update" }) throw IOException("left") }
        stuck.setWritable(false)
        assertFailsWith<IOException> { erase() }
        assertTrue(Erasure(marker).unfinished)
        assertFalse(File(chats, "keys").exists(), "the rest is gone all the same")
        stuck.setWritable(true)
        // Nobody can say that a folder is empty which can't be read.
        chats.setReadable(false)
        assertFailsWith<IOException> { erase() }
        chats.setReadable(true)
        erase()
        assertFalse(Erasure(marker).unfinished)
        assertEquals(listOf("update"), chats.list()!!.toList())
        assertTrue(File(folder, "never-there").deleteInside())
        folder.deleteRecursively()
    }

    /** An update moves the saved account to another name. It was ended while it wrote there. */
    @Test
    fun aHalfWrittenFileIsReplacedByTheWholeOne() {
        val target = File(folder, "state.g2.00ff.enc").apply { writeText("half") }
        target.replaceWith("the whole account".toByteArray(), beside = File(folder, "state.g2.tmp.00ff"))
        assertEquals("the whole account", target.readText())
        assertFalse(File(folder, "state.g2.tmp.00ff").exists())
    }
}
