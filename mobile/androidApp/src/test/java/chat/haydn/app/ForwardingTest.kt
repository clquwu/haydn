package chat.haydn.app

import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.ChatFile
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.MAX_NOTE_FILE_BYTES
import chat.haydn.shared.MAX_SPACE_FILE_BYTES
import chat.haydn.shared.NOTES_CHAT
import chat.haydn.shared.UncertainAdmissionException
import chat.haydn.shared.VideoLook
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardingTest {
    private val text = BetaMessage("1", fromMe = false, senderName = "Bob", text = "Hi", createdAtMs = 1, timeLabel = "")
    private val file = text.copy(text = null, fileName = "a.pdf", file = ChatFile("a", "b", "c", 9))

    @Test
    fun onlyWhatSomebodyWroteOrSentCanBeForwarded() {
        assertTrue(text.canBeForwarded())
        assertTrue(file.canBeForwarded())
        assertFalse(text.copy(isNotice = true).canBeForwarded())
        assertFalse(text.copy(hiddenLocally = true).canBeForwarded())
        assertFalse("the file never got here", file.copy(file = null).canBeForwarded())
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

    /** Only what forwarding needs. Anything else fails the test. */
    private class Chats(vararg names: String, private val content: ByteArray = ByteArray(9), private val answers: Map<String, Throwable> = emptyMap(), private val saved: Result<Boolean> = Result.success(true)) :
        HaydnBetaController by Proxy.newProxyInstance(HaydnBetaController::class.java.classLoader, arrayOf(HaydnBetaController::class.java), { _, method, _ -> error(method.name) }) as HaydnBetaController {
        val sent = ArrayList<String>()
        override val state = MutableStateFlow(HaydnAppState(conversations = names.map { BetaConversation(it, it, it, "", isLocalCoppiceBacked = true) }))
        private fun send(chat: String) = answers[chat]?.let { Result.failure(it) } ?: Result.success(Unit).also { sent += chat }
        override suspend fun loadFile(conversationId: String, file: ChatFile) = Result.success(content.copyOf())
        override suspend fun sendText(conversationId: String, body: String, replyToEventIdHex: String?) = send(conversationId)
        override suspend fun sendFile(conversationId: String, displayName: String, mimeType: String, rawBytes: ByteArray, caption: String, viewOnce: Boolean) = send(conversationId)
        override suspend fun sendLargeFile(conversationId: String, displayName: String, mimeType: String, sizeBytes: Long, caption: String, video: VideoLook?, read: suspend (ByteArray, Int, Int) -> Int) = send(conversationId)
        override suspend fun reconcileUncertainSendEvent(conversationId: String, eventIdHex: String) = saved
    }
    private val space = BetaConversation("", "", "", "")

    @Test
    fun oneChatThatCannotTakeItDoesNotStopTheOthers() = runBlocking {
        val paused = Chats("Ann", "Bob", "Cleo", "Dan", answers = listOf("Bob", "Dan").associateWith { IOException("no") })
        assertEquals(listOf("Bob, Dan: Couldn’t send your message. Check the chat before trying again."), paused.forward(space, text, listOf("Ann", "Bob", "Cleo", "Dan")))
        assertEquals(listOf("Ann", "Cleo"), paused.sent)

        val large = Chats(NOTES_CHAT, "Ann", content = ByteArray(MAX_NOTE_FILE_BYTES + 1))
        assertEquals(listOf("$NOTES_CHAT: In your notes, choose a file up to 20 MB."), large.forward(space, file, listOf(NOTES_CHAT, "Ann")))
        assertEquals(listOf("Ann"), large.sent)
    }

    @Test
    fun aFileFromASpaceFitsIntoTheNotes() = runBlocking {
        val chats = Chats(NOTES_CHAT, content = ByteArray(MAX_SPACE_FILE_BYTES))
        assertEquals(emptyList<String>(), chats.forward(space, file, listOf(NOTES_CHAT)))
    }

    @Test
    fun whatWasSavedAfterAllIsNotNamedAsMissing() = runBlocking {
        val unsure = mapOf("Ann" to UncertainAdmissionException("e", "?"))
        for (message in listOf(text, file)) {
            assertEquals(emptyList<String>(), Chats("Ann", answers = unsure).forward(space, message, listOf("Ann")))
            assertEquals(listOf("Ann: This wasn’t saved. You can send it again."), Chats("Ann", answers = unsure, saved = Result.success(false)).forward(space, message, listOf("Ann")))
            assertTrue("Restart Haydn" in Chats("Ann", answers = unsure, saved = Result.failure(IOException())).forward(space, message, listOf("Ann")).single())
        }
        // The text that was too long to go with the photos goes the same way.
        assertEquals(null, Chats("Ann", answers = unsure).sendTextAndCheck("Ann", "words"))
    }

    @Test
    fun longTextIsCutBetweenCharacters() {
        assertEquals("abc", "abc".fitting(3))
        assertEquals("ab", "abc".fitting(2))
        assertEquals("a", "a😀".fitting(2))
        assertEquals("a😀", "a😀b".fitting(3))
    }
}
