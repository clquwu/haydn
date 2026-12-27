package chat.haydn.app

import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.HaydnAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardingTest {
    private val text = BetaMessage("1", fromMe = false, senderName = "Bob", text = "Hi", createdAtMs = 1, timeLabel = "")
    private val file = text.copy(text = null, fileName = "a.pdf", fileObjectIdHex = "a", fileKeyHex = "b", fileSha256Hex = "c")

    @Test
    fun onlyWhatSomebodyWroteOrSentCanBeForwarded() {
        assertTrue(text.canBeForwarded())
        assertTrue(file.canBeForwarded())
        assertFalse(text.copy(isNotice = true).canBeForwarded())
        assertFalse(text.copy(hiddenLocally = true).canBeForwarded())
        assertFalse("the file never got here", file.copy(fileObjectIdHex = null).canBeForwarded())
        assertFalse(text.copy(voiceDurationMs = 3_000).canBeForwarded())
    }

    @Test
    fun onlyChatsThatCanBeWrittenInAreOffered() {
        val open = BetaConversation("open", "open", "Ann", "ann", isLocalCoppiceBacked = true)
        val state = HaydnAppState(conversations = listOf(
            open, open.copy(id = "group", isGroup = true), open.copy(id = "archived", isReadOnlyArchive = true),
            open.copy(id = "setup", isLocalCoppiceBacked = false), open.copy(id = "changed", trustStatus = BetaTrustStatus.KEY_CHANGED),
        ))
        assertEquals(listOf("open", "group"), state.chatsToSendTo().map { it.id })
    }

    @Test
    fun longTextIsCutBetweenCharacters() {
        assertEquals("abc", "abc".fitting(3))
        assertEquals("ab", "abc".fitting(2))
        assertEquals("a", "a😀".fitting(2))
        assertEquals("a😀", "a😀b".fitting(3))
    }
}
