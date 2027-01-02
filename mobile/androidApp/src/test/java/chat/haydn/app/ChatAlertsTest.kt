package chat.haydn.app

import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.StorageInitState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAlertsTest {
    private fun message(id: String, text: String?, fromMe: Boolean = false, deleted: Boolean = false, file: String? = null) = BetaMessage(
        id, fromMe = fromMe, senderName = if (fromMe) null else "Ada", text = text, createdAtMs = id.length.toLong(), timeLabel = "",
        isDeleted = deleted, fileName = file, fileMimeType = file?.let { "image/jpeg" },
    )

    private val chat = BetaConversation(
        "dm", "dm", "Ada", "ada", unreadCount = 3, unreadIds = listOf("bb", "ccc", "dddd"),
        messages = listOf(message("a", "Old"), message("bb", "Hi"), message("me", "Mine", fromMe = true), message("ccc", null, file = "lake.jpg"), message("dddd", "Oops", deleted = true)),
    )
    private val state = HaydnAppState(isOnboarded = true, storageInitState = StorageInitState.READY, conversations = listOf(chat))
    private fun HaydnAppState.said(locked: Boolean = false) = chatAlerts(listOf("dm"), locked).flatMap { it.lines }.map { it.sender to it.text }

    @Test
    fun anUnlockedPhoneShowsWhatIsNew() {
        assertEquals(listOf("Ada" to "Hi", "Ada" to "Photo"), state.said())
        assertEquals(emptyList<ChatAlert>(), state.chatAlerts(listOf("another"), false))
    }

    @Test
    fun nothingShowsWhereItMustNot() {
        assertTrue("on the lock screen", state.said(locked = true).isEmpty())
        assertTrue("turned off", state.copy(messagesInAlerts = false).said().isEmpty())
        assertTrue("Haydn has a lock of its own", state.copy(appLockEnabled = true).said().isEmpty())
        for (quiet in listOf(chat.copy(muted = true), chat.copy(blocked = true), chat.copy(isLocked = true), chat.copy(unreadIds = emptyList()))) {
            assertTrue(state.copy(conversations = listOf(quiet)).said().isEmpty())
        }
    }

    @Test
    fun onlyTheLastFewShow() {
        val many = (1..9).map { message("m$it", "Text $it") }
        assertEquals((5..9).map { "Text $it" }, state.copy(conversations = listOf(chat.copy(messages = many, unreadIds = many.map { it.eventIdHex }))).said().map { it.second })
    }

    @Test
    fun unsentRepliesStayUntilTakenForgottenOrCleared() {
        ChatAlerts.clearUnsent()
        ChatAlerts.keepUnsent("dm", "First")
        ChatAlerts.keepUnsent("dm", "First")
        ChatAlerts.keepUnsent("dm", "Second")
        ChatAlerts.forgetUnsent("dm", "First")
        assertEquals("Second", ChatAlerts.takeUnsent("dm"))
        assertEquals(null, ChatAlerts.takeUnsent("dm"))
        ChatAlerts.keepUnsent("dm", "Secret")
        ChatAlerts.clearUnsent()
        assertEquals(null, ChatAlerts.takeUnsent("dm"))
    }

    @Test
    fun inFlightReplyIsNotOfferedAsDraftUntilItFails() {
        ChatAlerts.clearUnsent()
        ChatAlerts.markSending("dm", "Slow")
        ChatAlerts.keepUnsent("dm", "Slow")
        ChatAlerts.keepUnsent("dm", "Other")
        assertEquals("Other", ChatAlerts.takeUnsent("dm"))
        ChatAlerts.finishSending("dm", "Slow")
        ChatAlerts.keepUnsent("dm", "Slow")
        assertEquals("Slow", ChatAlerts.takeUnsent("dm"))
        ChatAlerts.clearUnsent()
    }
}
