package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MessageChangesTest {
    private fun message(id: String, mine: Boolean = false, sender: String? = null, text: String? = "Text of $id") = BetaMessage(
        id, fromMe = mine, senderName = null, senderAccount = sender, text = text, createdAtMs = 1_000, timeLabel = "",
        delivery = if (mine) BetaDeliveryStatus.SENT_TO_RELAY else null,
    )

    private fun chat(id: String, vararg messages: BetaMessage, peer: String = "ada", group: Boolean = false) =
        BetaConversation(id, id, "Ada", if (group) "" else peer, messages = messages.toList(), isGroup = group)

    private fun bundle(vararg chats: BetaConversation) = PersistedBetaBundle(appState = HaydnAppState(meAccountIdHex = "me", conversations = chats.toList()))
    private fun PersistedBetaBundle.messages(chat: String = "c") = appState.conversations.single { it.id == chat }.messages
    private fun PersistedBetaBundle.change(change: MessageChange, chat: String = "c") = withWaitingChange(chat, change).withChangesMade(chat)

    @Test
    fun theLatestTextCountsInWhateverOrderItArrives() {
        val edits = listOf(MessageChange("a", atMs = 2_000, text = "two"), MessageChange("a", atMs = 3_000, text = "three"))
        for (order in listOf(edits, edits.reversed())) {
            val after = order.fold(bundle(chat("c", message("a")))) { b, edit -> b.change(edit) }
            assertEquals("three" to 3_000L, after.messages().single().let { it.text to it.editedAtMs })
            assertTrue(after.waitingChanges.isEmpty())
        }
    }

    @Test
    fun nothingIsLeftOfADeletedMessage() {
        val secret = message("a").copy(
            replyToEventIdHex = "z", replyPreviewText = "quote", fileName = "plan.pdf", fileObjectIdHex = "0b", fileKeyHex = "0c", reactions = mapOf("me" to "👍"),
        )
        val reply = message("b", mine = true).copy(replyToEventIdHex = "a", replyPreviewText = "Text of a")
        val before = bundle(chat("c", secret, reply).copy(unreadCount = 1)).copy(
            unnotifiedIncomingKeys = listOf("msg|c|a", "msg|c|b"), reactionIndex = mapOf("c" to mapOf("a" to mapOf("me" to "👍"))),
        )
        val after = before.change(MessageChange("a", atMs = 2_000))
        val (gone, quoting) = after.messages()
        assertEquals(BetaMessage("a", fromMe = false, senderName = null, text = null, createdAtMs = 1_000, timeLabel = "", isDeleted = true), gone)
        assertEquals("Message deleted", quoting.replyPreviewText)
        assertEquals(listOf("msg|c|b"), after.unnotifiedIncomingKeys)
        assertTrue(after.reactionIndex.getValue("c").isEmpty())
        assertEquals(listOf(RowsToDelete("a", mine = false, sentAtMs = 1_000)), after.rowsToDelete["c"])
        // An edit that comes later changes nothing any more.
        assertEquals(after.messages(), after.change(MessageChange("a", atMs = 9_000, text = "back")).messages())
    }

    @Test
    fun nothingIsLeftOfAPhotoThatWasViewedOnce() {
        val photo = EventKind.FileCard(
            displayName = "p.jpg", mimeType = "image/jpeg", sizeBytes = 9, caption = "Only for you",
            objectRef = EncryptedMediaRef(transport = "sia", objectId = "0b", keyHex = "0c", ciphertextSha256Hex = "0d", expiresAtMs = 9),
        )
        val waiting = message("a", text = null).asOnceFrom(photo)
        assertEquals("View-once photo", waiting.summary())
        assertEquals(null, waiting.toArchive("c", emptySet()))
        val opened = MessageChange("a", atMs = 2_000, opened = true)
        val after = bundle(chat("c", waiting)).change(opened)
        val gone = after.messages().single()
        assertEquals("Photo opened", gone.summary())
        assertEquals(listOf(null, null, null, null), listOf(gone.text, gone.fileObjectIdHex, gone.fileKeyHex, gone.fileSha256Hex))
        assertEquals(listOf(RowsToDelete("a", mine = false, sentAtMs = 1_000)), after.rowsToDelete["c"])
        // It can't be used to delete any other message.
        assertEquals("Text of b", bundle(chat("c", message("b"))).change(opened.copy(target = "b")).messages().single().text)
    }

    @Test
    fun aSenderKeepsNothingOfAPhotoToViewOnce() {
        val sent = message("a", mine = true, text = "words").copy(fileName = "p.jpg", fileMimeType = "image/jpeg", fileObjectIdHex = "0b", fileKeyHex = "0c").asSentOnce()
        assertEquals(message("a", mine = true, text = null).copy(viewOnce = true), sent)
        val after = bundle(chat("c", sent)).change(MessageChange("a", mine = true, atMs = 2_000, opened = true))
        assertEquals("Photo opened", after.messages().single().summary())
    }

    @Test
    fun nobodyChangesTheMessageOfSomebodyElse() {
        val mine = bundle(chat("c", message("a", mine = true)))
        assertEquals(mine.messages(), mine.change(MessageChange("a", atMs = 2_000)).messages())
        assertEquals(mine.messages(), mine.change(MessageChange("a", atMs = 2_000, text = "I agree")).messages())

        val group = bundle(chat("g", message("a", sender = "ada"), message("a:bob", sender = "bob"), group = true))
        val after = group.change(MessageChange("a", "bob", atMs = 2_000), "g").messages("g")
        assertEquals(listOf(false, true), after.map { it.isDeleted }, "only the one of the sender, although both have the same ID")
        assertEquals(group.messages("g"), group.change(MessageChange("a", "eve", atMs = 2_000), "g").messages("g"))
    }

    @Test
    fun aChangeWaitsForItsMessage() {
        val early = bundle(chat("c")).change(MessageChange("a", atMs = 2_000, text = "new")).change(MessageChange("b", atMs = 2_000))
        assertEquals(2, early.waitingChanges.getValue("c").size)
        val chats = early.appState.conversations.map { it.copy(messages = listOf(message("a"), message("b"))) }
        val after = early.copy(appState = early.appState.copy(conversations = chats)).withChangesMade("c")
        assertEquals(listOf("new" to false, null to true), after.messages().map { it.text to it.isDeleted })
        assertTrue(after.waitingChanges.isEmpty())
    }

    @Test
    fun aFloodOfChangesStaysSmall() {
        val many = (1..500).fold(bundle(chat("c"))) { b, n -> b.withWaitingChange("c", MessageChange("$n", atMs = 1, text = "x")) }
        assertEquals((401..500).map { "$it" }, many.waitingChanges.getValue("c").map { it.target })
        val long = (1..100).fold(bundle(chat("c"))) { b, n -> b.withWaitingChange("c", MessageChange("$n", atMs = 1, text = "x".repeat(16_000))) }
        assertTrue(long.waitingChanges.getValue("c").sumOf { it.text!!.length } <= 200_000)
        assertEquals("100", long.waitingChanges.getValue("c").last().target)
    }

    @Test
    fun aPhotoOrANoticeHasNoTextToEdit() {
        val photo = message("a", mine = true).copy(fileName = "photo.jpg")
        assertFalse(photo.hasEditableText)
        assertTrue(photo.canBeDeletedForEveryone)
        assertSame(photo, MessageChange("a", mine = true, atMs = 5_000, text = "x").of(photo))
        assertFalse(message("a", mine = true).copy(isNotice = true).canBeDeletedForEveryone)
        assertFalse(message("a").canBeDeletedForEveryone)
        assertFalse(message("a", mine = true).copy(delivery = BetaDeliveryStatus.FAILED).canBeDeletedForEveryone)
        assertFalse(message("a", mine = true).copy(isDeleted = true).canBeDeletedForEveryone)
    }

    @Test
    fun olderPagesChangeTooAndGoIntoTheBackupAgain() {
        val pages = mutableMapOf("old" to listOf(message("a"), message("b"), message("c").copy(replyToEventIdHex = "a", replyPreviewText = "Text of a")), "other" to listOf(message("d")))
        val before = bundle(chat("c")).copy(
            localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("old", 1_000, inBackup = true), HistoryPage("other", 1_000, inBackup = true)))),
        )
        fun run(change: MessageChange, found: MutableList<String> = mutableListOf()) = before.withChangesInPages(
            "c", listOf(change), { _, file -> pages[file] }, { _, messages -> "new".also { pages[it] = messages } }, found = { _, m -> found += m.eventIdHex },
        )
        val found = mutableListOf<String>()
        val edited = run(MessageChange("a", atMs = 2_000, text = "new"), found)
        assertEquals(listOf("a"), found)
        assertEquals(listOf("new" to false, "other" to true), edited.localHistory.getValue("c").pages.map { it.file to it.inBackup })
        assertEquals("old", edited.localHistory.getValue("c").pages.first().name)
        assertEquals(listOf("new", null, "new"), pages.getValue("new").let { (a, _, c) -> listOf(a.text, null, c.replyPreviewText) })
        assertEquals(listOf("a", "b", "c").map { backupId("c", it) }, edited.archivedMessageEventIds, "the others aren't sent once more")

        val deleted = run(MessageChange("a", atMs = 2_000))
        assertEquals(listOf(true, true), deleted.localHistory.getValue("c").pages.map { it.inBackup })
        assertTrue(pages.getValue("new").first().isDeleted)
        assertSame(before, run(MessageChange("unknown", atMs = 2_000)))
    }

    @Test
    fun aDeletedGroupMessageLeavesEveryChatItTravelledIn() {
        val group = SmallGroupMeta("g", "Trip", "me", listOf("me", "ada", "bob"), mapOf("me" to "Me", "ada" to "Ada", "bob" to "Bob"))
        val meta = { id: String, peer: String -> ConversationCryptoMeta(groupIdHex = id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = peer) }
        val waiting = HaydnEvent(eventIdHex = "a1".repeat(16), createdAtMs = 1_000, kind = EventKind.Text("hi")).encode().toHexLower()
        val before = bundle(
            chat("g", message("a1".repeat(16), mine = true), message("b1".repeat(16), sender = "ada"), group = true), chat("one", peer = "ada"), chat("two", peer = "bob"),
        ).copy(
            smallGroups = mapOf("g" to group), conversationMeta = mapOf("one" to meta("one", "ada"), "two" to meta("two", "bob")),
            waitingGroupEvents = mapOf("bob" to listOf(WaitingGroupEvent("g", "a1".repeat(16), waiting))),
        )
        val mine = before.change(MessageChange("a1".repeat(16), mine = true, atMs = 2_000), "g")
        assertEquals(setOf("one", "two"), mine.rowsToDelete.keys)
        assertTrue(mine.waitingGroupEvents.isEmpty(), "whoever hasn't got it doesn't get it any more")
        assertEquals(setOf("one"), before.change(MessageChange("b1".repeat(16), "ada", atMs = 2_000), "g").rowsToDelete.keys)
    }

    @Test
    fun badChangesAreRefused() {
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "a1".repeat(16), createdAtMs = 1_000, kind = kind)
        val target = "b1".repeat(16)
        assertEquals(EventKind.Edit(target, "x"), HaydnEvent.decode(event(EventKind.Edit(target, "x")).encode()).kind)
        assertEquals(EventKind.Delete(target), HaydnEvent.decode(event(EventKind.Delete(target)).encode()).kind)
        for (bad in listOf(EventKind.Edit("zz", "x"), EventKind.Edit(target, " "), EventKind.Edit(target, "x".repeat(HaydnEvent.MAX_TEXT_BODY_BYTES + 1)), EventKind.Delete("")))
            assertFailsWith<Exception> { HaydnEvent.decode(event(bad).encode()) }
        assertNull(WakeUps.kindOf(event(EventKind.Delete(target)), 1_000, null), "nobody is woken up for it")
        assertNull(WakeUps.kindOf(event(EventKind.Edit(target, "x")), 1_000, null))
    }
}
