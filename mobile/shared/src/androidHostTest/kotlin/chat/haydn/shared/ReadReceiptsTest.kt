package chat.haydn.shared

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReadReceiptsTest {
    private fun message(id: String, fromMe: Boolean, at: Long, notice: Boolean = false) = BetaMessage(
        id, fromMe = fromMe, senderName = null, text = "Hi", createdAtMs = at, timeLabel = "", isNotice = notice,
        delivery = if (fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null,
    )

    private val chat = BetaConversation(
        "dm", "dm", "Ada", "ada",
        messages = listOf(message("mine1", true, 1), message("hers1", false, 2), message("mine2", true, 3), message("hers2", false, 4), message("note", false, 5, notice = true)),
    )

    private fun state(chat: BetaConversation, on: Boolean = true) =
        PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(chat), readReceiptsEnabled = on))

    @Test
    fun aReceiptTravelsLikeAMessageAndAlertsNobody() {
        val sent = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = 1, kind = EventKind.ReadReceipt("b".repeat(32)))
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        assertNull(WakeUps.kindOf(sent, 1, onCall = null))
        assertFailsWith<IllegalArgumentException> { sent.copy(kind = EventKind.ReadReceipt("no id")).encode() }
    }

    @Test
    fun oneReceiptIsDueForWhatWasRead() {
        val due = state(chat).withReceiptDue("dm")
        assertEquals(setOf("dm"), due.chatsToTellRead)
        assertEquals(due, due.withReceiptDue("dm"), "nothing to write the second time")
        val told = state(chat.copy(toldReadUpTo = "hers2"))
        assertEquals(told, told.withReceiptDue("dm"), "they know already, and the notice below isn't from them")
        assertEquals(setOf("dm"), state(chat.copy(toldReadUpTo = "hers1")).withReceiptDue("dm").chatsToTellRead)
    }

    @Test
    fun noneIsDueWhenTurnedOffOrInAGroupOrArchive() {
        for (none in listOf(state(chat, on = false), state(chat.copy(isGroup = true)), state(chat.copy(isReadOnlyArchive = true)), state(chat.copy(messages = chat.messages.filter { it.fromMe })))) {
            assertEquals(none, none.withReceiptDue("dm"))
        }
        val off = state(chat.copy(readByPeerUpToMs = 3, readByPeerAtMs = 9)).withReceiptDue("dm").withoutReadReceipts()
        assertTrue(off.chatsToTellRead.isEmpty())
        assertEquals(0L, off.appState.conversations.single().readByPeerUpToMs, "who sends none sees none")
    }

    @Test
    fun aReceiptCoversTheMessagesBeforeItAndNeverGoesBack() {
        val read = chat.withReadByPeer("mine2", 100, chat.messages)
        assertEquals(3L to 100L, read.readByPeerUpToMs to read.readByPeerAtMs)
        assertEquals(read, read.withReadByPeer("mine1", 200, chat.messages), "an older one came late")
        assertEquals(chat, chat.withReadByPeer("hers1", 100, chat.messages), "only my own messages count")
        assertEquals(chat, chat.withReadByPeer("unknown", 100, chat.messages))
        assertEquals(1L, chat.copy(messages = emptyList()).withReadByPeer("mine1", 100, emptyList(), chat.messages).readByPeerUpToMs, "from a page that is loaded")
    }

    @Test
    fun theyAreOnForAccountsFromBeforeThatNeverHadTheChoice() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        assertTrue(json.decodeFromString<HaydnAppState>("""{"readReceiptsEnabled":false}""").readReceiptsEnabled)
        val off = HaydnAppState(readReceiptsEnabled = false)
        assertEquals(off, json.decodeFromString(json.encodeToString(off)))
    }
}
