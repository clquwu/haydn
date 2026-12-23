package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserCompanionTest {
    private val link = BrowserLink("11".repeat(32), "22".repeat(32), "https://relay.example")
    private val epoch = "ab".repeat(16)

    private fun message(id: String, text: String = id, at: Long = 1, expires: Long? = null, hidden: Boolean = false) =
        BetaMessage(
            eventIdHex = id, fromMe = false, senderName = "Ada", text = text, createdAtMs = at, timeLabel = "",
            expiresAtMs = expires, hiddenLocally = hidden,
        )
    private fun chat(id: String, vararg messages: BetaMessage) = BetaConversation(id, id, id, "peer", messages = messages.toList())

    @Test
    fun messagesOpenOnlyInTheirOwnDirectionAndWithTheirOwnKey() {
        val request = BrowserRequest(epoch = epoch, type = "send", id = "cd".repeat(16), chat = "c", text = "hi")
        val sealed = BrowserCompanion.sealRequest(link, request)
        assertEquals(request, BrowserCompanion.openRequest(link, sealed))
        assertFails { BrowserCompanion.openUpdate(link, sealed) }
        assertFails { BrowserCompanion.openRequest(link.copy(channelKeyHex = "33".repeat(32)), sealed) }
        val update = BrowserUpdate(epoch = epoch, n = 1, type = "pong")
        assertEquals(update, BrowserCompanion.openUpdate(link, BrowserCompanion.sealUpdate(link, update)))
    }

    @Test
    fun malformedRequestsAreRefused() {
        for (bad in listOf(
            BrowserRequest(epoch = "short", type = "hello"),
            BrowserRequest(epoch = epoch, type = "send", id = "zz", chat = "c", text = "hi"),
            BrowserRequest(epoch = epoch, type = "send", id = "cd".repeat(16), chat = "c", text = "  "),
        )) assertFails { BrowserCompanion.openRequest(link, BrowserCompanion.sealRequest(link, bad)) }
    }

    @Test
    fun lockedHiddenAndExpiredContentStaysOnThePhone() {
        val state = HaydnAppState(conversations = listOf(
            chat("old", message("a", at = 1), message("gone", at = 2, expires = 10), message("hidden", at = 3, hidden = true)),
            chat("locked", message("secret", at = 9)).copy(isLocked = true),
            chat("new", message("b", at = 5)),
        ))
        val seen = BrowserCompanion.chatsFor(state, nowMs = 10)
        assertEquals(listOf("new", "old"), seen.map { it.id })
        assertEquals(listOf("a"), seen.last().messages.map { it.id })
    }

    @Test
    fun groupReactionsAreShownAsOnThePhone() {
        val state = HaydnAppState(conversations = listOf(
            chat("group", message("a").copy(reactions = mapOf("old" to "👍")), message("b").copy(reactions = mapOf("own" to "🎉"))),
        ))
        fun reactions(index: Map<String, Map<String, String>>) =
            BrowserCompanion.chatsFor(state, 0, mapOf("group" to index)).single()
        val added = reactions(mapOf("a" to mapOf("bob" to "❤️")))
        assertEquals(listOf(listOf("❤️"), listOf("🎉")), added.messages.map { it.reactions })
        val replaced = reactions(mapOf("a" to mapOf("bob" to "😂")))
        assertEquals(listOf("😂"), replaced.messages.first().reactions)
        assertFalse(BrowserCompanion.digest(added) == BrowserCompanion.digest(replaced))
    }

    /** web/messages.js stops longer messages before they are sent. */
    @Test
    fun whatTheBrowserLetsThroughFits() {
        fun event(body: String) = HaydnEvent(
            eventIdHex = "ab".repeat(16), createdAtMs = Long.MAX_VALUE, expiresAtMs = Long.MAX_VALUE,
            kind = EventKind.Text(body, replyToHex = "cd".repeat(16)),
        ).encode()
        event("x".repeat(HaydnEvent.MAX_TEXT_BODY_BYTES))
        event("\n".repeat(15_999))
        assertTrue(event("x".repeat(7_698)).size * 2 <= HaydnEvent.MAX_TEXT_BODY_BYTES)
    }

    @Test
    fun longChatsKeepTheNewestMessagesAndUpdatesStaySmall() {
        val many = (1..200).map { message("m$it", text = "x".repeat(5_000), at = it.toLong()) }.toTypedArray()
        val chats = BrowserCompanion.chatsFor(HaydnAppState(conversations = List(8) { chat("c$it", *many) }), 0)
        assertEquals("m200", chats.first().messages.last().id)
        assertTrue(chats.all { c -> c.messages.sumOf { it.text.length } <= BrowserCompanion.MAX_CHAT_BYTES })
        val batches = BrowserCompanion.batches(chats)
        assertEquals(batches.take(2), BrowserCompanion.batches(chats, most = 2))
        assertEquals(chats, batches.flatten())
        for (batch in batches) {
            val bytes = BrowserCompanion.sealUpdate(link, BrowserUpdate(epoch = epoch, n = 1, type = "chats", chats = batch))
            assertTrue(bytes.size < 512 * 1024)
        }
        assertFalse(BrowserCompanion.digest(chats[0]) == BrowserCompanion.digest(chats[0].copy(unread = 1)))
    }

    @Test
    fun updatesFitTheRelayWhateverIsWrittenInThem() {
        val order = List(1_000) { it.toString().padStart(64, '0') }
        for (text in listOf("\u0001".repeat(800), "語".repeat(5_000), "\"".repeat(8_000), "x".repeat(28_000))) {
            val messages = (1..59).map { message("m$it", text = text, at = it.toLong()).copy(replyPreviewText = text.take(120)) }.toTypedArray()
            val chats = BrowserCompanion.chatsFor(HaydnAppState(conversations = List(5) { chat("c$it", *messages) }), 0)
            assertTrue(chats.all { it.messages.last().id == "m59" })
            val batches = BrowserCompanion.batches(chats, order)
            assertEquals(chats, batches.flatten())
            for (batch in batches) {
                val update = BrowserUpdate(epoch = epoch, n = Long.MAX_VALUE, type = "chats", me = "Ada", order = order, chats = batch, now = Long.MAX_VALUE)
                assertTrue(BrowserCompanion.sealUpdate(link, update).size <= BrowserCompanion.MAX_UPDATE_BYTES)
            }
        }
    }

    @Test
    fun onlyChatsThatChangedAreMadeAgain() {
        val chats = BrowserChats()
        fun state(vararg list: BetaConversation) = HaydnAppState(conversations = list.toList())
        val quiet = chat("quiet", message("a", at = 1))
        val busy = chat("busy", message("b", at = 2, expires = 10))
        val before = chats.of(state(quiet, busy), 0, emptyMap()).associateBy { it.shown.id }
        fun same(id: String, now: Map<String, BrowserChats.Entry>) = now[id] === before[id]

        val more = chats.of(state(quiet.copy(), busy.copy(messages = busy.messages + message("c", at = 3))), 0, emptyMap()).associateBy { it.shown.id }
        assertTrue(same("quiet", more) && !same("busy", more))
        assertEquals(listOf("b", "c"), more.getValue("busy").shown.messages.map { it.id })
        val reacted = chats.of(state(quiet, busy), 0, mapOf("quiet" to mapOf("a" to mapOf("bob" to "👍")))).associateBy { it.shown.id }
        assertEquals(listOf("👍"), reacted.getValue("quiet").shown.messages.single().reactions)
        assertEquals(1, chats.of(state(busy), 9, emptyMap()).single().shown.messages.size)
        assertEquals(0, chats.of(state(busy), 10, emptyMap()).single().shown.messages.size, "it disappeared without any change")
        assertEquals(emptyList(), chats.of(state(busy.copy(isLocked = true)), 0, emptyMap()))
    }
}
