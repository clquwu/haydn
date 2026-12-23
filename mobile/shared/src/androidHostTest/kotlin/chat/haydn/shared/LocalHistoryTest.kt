package chat.haydn.shared

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalHistoryTest {
    private fun message(n: Int) = BetaMessage("m$n", fromMe = n % 2 == 0, senderName = null, text = "Text $n", createdAtMs = n.toLong(),
        timeLabel = "", delivery = if (n % 2 == 0) BetaDeliveryStatus.SENT_TO_RELAY else null)

    @Test
    fun nothingIsLostWhenOlderMessagesMoveToPages() {
        val all = (1..1_100).map(::message)
        assertTrue(splitForHistory(all.take(749)).pages.isEmpty())
        val split = splitForHistory(all)
        assertEquals(listOf(250, 250), split.pages.map { it.size })
        assertEquals(all, split.pages.flatten() + split.kept)
    }

    @Test
    fun whatStillChangesOrDisappearsStaysInTheState() {
        val messages = (1..800).map(::message).toMutableList()
        messages[1] = messages[1].copy(delivery = BetaDeliveryStatus.QUEUED_OFFLINE)
        messages[2] = messages[2].copy(expiresAtMs = 5_000)
        messages[3] = messages[3].copy(replyToEventIdHex = "m3", replyPreviewText = "Text 3")
        val split = splitForHistory(messages)
        assertEquals(1, split.pages.size)
        assertTrue(split.kept.map { it.eventIdHex }.containsAll(listOf("m2", "m3")))
        assertNull(split.pages.single().first { it.eventIdHex == "m4" }.replyPreviewText, "no quote outlives a disappearing message")
    }

    @Test
    fun pagesAreEncryptedAndBoundToTheirChatAndName() {
        val dir = Files.createTempDirectory("history").toFile()
        try {
            val key = ByteArray(32) { 1 }
            val files = HistoryPageFiles(dir, "state")
            val messages = (1..3).map(::message)
            val name = files.write(key, "chat", messages)
            assertEquals(messages, files.read(key, "chat", name))
            assertTrue("Text 1" !in File(dir, name).readBytes().decodeToString())
            assertNull(files.read(key, "other chat", name))
            assertNull(files.read(ByteArray(32), "chat", name))
            val second = files.write(key, "chat", messages)
            File(dir, name).copyTo(File(dir, second), overwrite = true)
            assertNull(files.read(key, "chat", second))
            File(dir, "state.g1.enc").writeText("")
            files.deleteAllExcept(setOf(name))
            assertEquals(setOf(name, "state.g1.enc"), dir.list()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }
}
