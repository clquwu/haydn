package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DisappearingMessagesTest {
    private val id = "ab".repeat(16)
    private fun message(id: String, expires: Long? = null, replyTo: String? = null) = BetaMessage(
        eventIdHex = id, fromMe = false, senderName = null, text = id, createdAtMs = 1, timeLabel = "",
        replyToEventIdHex = replyTo, replyPreviewText = replyTo?.let { "quote" }, expiresAtMs = expires,
    )

    @Test
    fun timerEventSurvivesEncodingAndRejectsOddValues() {
        val event = HaydnEvent(eventIdHex = id, createdAtMs = 5, expiresAtMs = 9, kind = EventKind.DisappearingTimer(3_600))
        assertEquals(event, HaydnEvent.decode(event.encode()))
        for (bad in listOf(-1, 1, 59, 2_592_001)) {
            assertFailsWith<IllegalArgumentException> { event.copy(kind = EventKind.DisappearingTimer(bad)).encode() }
        }
        assertEquals(listOf("Off", "1 hour", "1 day", "7 days"), DisappearingMessages.OPTIONS.map(DisappearingMessages::label))
        // Set by another app.
        assertEquals(
            listOf("1 minute 30 seconds", "1 minute 59 seconds", "1 hour 1 second", "2 minutes"),
            listOf(90, 119, 3_601, 120).map(DisappearingMessages::label),
        )
        assertEquals(listOf(0, 90, 3_600, 86_400, 604_800), DisappearingMessages.choices(90))
        assertEquals(DisappearingMessages.OPTIONS, DisappearingMessages.choices(3_600))
    }

    @Test
    fun aFastSenderClockCannotKeepAMessageLongerThanItsTimer() {
        val hour = 3_600_000L
        fun sentAt(ms: Long) = HaydnEvent(eventIdHex = id, createdAtMs = ms, expiresAtMs = ms + hour, kind = EventKind.Text("hi"))
        assertEquals(100 + hour, DisappearingMessages.localDeadline(sentAt(100 + 10 * hour), nowMs = 100))
        assertEquals(50 + hour, DisappearingMessages.localDeadline(sentAt(50), nowMs = 100))
        // Read once more later, it doesn't get more time.
        assertEquals(100 + hour, DisappearingMessages.localDeadline(sentAt(100 + 10 * hour), nowMs = 900, knownMs = 100 + hour))
        assertNull(DisappearingMessages.localDeadline(HaydnEvent(eventIdHex = id, createdAtMs = 1, kind = EventKind.Text("hi")), 100))
    }

    @Test
    fun expiryRemovesTheMessageAndQuotesOfItOnly() {
        val chat = BetaConversation("c", "c", "Ada", "ada", messages = listOf(
            message("gone", expires = 10), message("later", expires = 11),
            message("quotesGone", replyTo = "gone"), message("quotesLater", replyTo = "later"),
        ))
        assertNull(chat.withoutExpired(9))
        val left = chat.withoutExpired(10)!!.messages
        assertEquals(listOf("later", "quotesGone", "quotesLater"), left.map { it.eventIdHex })
        assertEquals(listOf(null, null, "quote"), left.map { it.replyPreviewText })
    }

    @Test
    fun aQuoteGoesOnTimeEvenIfTheQuotedMessageIsNotLoaded() {
        val reply = message("reply", replyTo = "not here").copy(replyExpiresAtMs = 10)
        val chat = BetaConversation("c", "c", "Ada", "ada", messages = listOf(reply))
        assertNull(chat.withoutExpired(9))
        assertNull(chat.withoutExpired(10)!!.messages.single().replyPreviewText)
        val state = HaydnAppState(conversations = listOf(chat))
        val inBrowser = BrowserCompanion.chatsFor(state, nowMs = 9).single().messages.single()
        assertEquals("quote" to 10L, inBrowser.quote to inBrowser.quoteExpires)
        assertNull(BrowserCompanion.chatsFor(state, nowMs = 10).single().messages.single().quote)
    }

    @Test
    fun endedEarlyReturnsDeadlineOnlyForExpiredMessages() {
        val ended = HaydnEvent(eventIdHex = id, createdAtMs = 100, expiresAtMs = 700, kind = EventKind.Text("hi"))
        assertEquals(1_600L, DisappearingMessages.endedEarly(ended, nowMs = 1_000))
        assertEquals(1_300L, DisappearingMessages.endedEarly(ended, nowMs = 700))
        assertNull(DisappearingMessages.endedEarly(ended, nowMs = 699))
        assertNull(DisappearingMessages.endedEarly(ended.copy(expiresAtMs = null), nowMs = 1_000))
        assertNull(DisappearingMessages.endedEarly(ended.copy(kind = EventKind.Reaction(id, "👍")), nowMs = 1_000))
        assertNull(DisappearingMessages.endedEarly(ended.copy(kind = EventKind.ReadReceipt(id)), nowMs = 1_000))
        val notice = message("notice", expires = DisappearingMessages.endedEarly(ended, nowMs = 1_000))
        val chat = BetaConversation("c", "c", "Ada", "ada", messages = listOf(notice))
        assertNull(chat.withoutExpired(1_599))
        assertEquals(emptyList(), chat.withoutExpired(1_600)!!.messages)
    }
}
