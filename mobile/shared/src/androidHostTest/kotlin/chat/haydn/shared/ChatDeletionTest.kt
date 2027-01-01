package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatDeletionTest {
    private val a = "https://a.example"
    private val b = "https://b.example"
    private val c = "https://c.example"
    private val gone = "1".repeat(64)
    private val other = "2".repeat(64)
    private val group = "3".repeat(64)
    private val now = 1_000_000_000_000L
    private val hour = 3_600_000L

    private fun account(name: String, vararg on: String) = testMe.copy(namespace = "haydn.chat.account.$name", on = on.toList())
    private fun meta(id: String, person: String, me: ChatAccount = account(id.take(3), a)) = ConversationCryptoMeta(
        groupIdHex = id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = person,
        originOperatorUrl = "$a/", secondOperatorUrl = b, me = me, peerSide = "side of $person $id", peerDeviceIdHex = "phone", startedAtMs = now - 9 * 24 * hour,
    )
    private fun message(id: String, at: Long = now - hour) = BetaMessage(eventIdHex = id, fromMe = false, senderName = "Bob", text = id, createdAtMs = at, timeLabel = "")
    private fun chat(id: String, person: String, vararg messages: BetaMessage) =
        BetaConversation(id = id, coppiceGroupIdHex = id, title = "Bob", peerAccountIdHex = person, messages = messages.toList())

    private fun bundle() = PersistedBetaBundle(
        conversationMeta = mapOf(gone to meta(gone, "bob").copy(callsAs = account("calls", c)), other to meta(other, "ann")),
        peerStatementsJson = mapOf("bob" to "{}", "ann" to "{}", "side of bob $gone" to "{}", "side of ann $other" to "{}"),
        outboxDrafts = mapOf(gone to emptyList(), other to emptyList()),
        reactionIndex = mapOf(gone to emptyMap(), other to emptyMap()),
        localHistory = mapOf(gone to LocalHistory(), other to LocalHistory()),
        unnotifiedIncomingKeys = listOf("msg|$gone|1", "msg|$other|1"),
        accountNews = emptyMap(),
        archivedMessageEventIds = listOf(backupId(gone, "m1"), backupId(other, "m2")),
        hiddenFromBackup = setOf(backupId(gone, "m0"), backupId(other, "m0")),
        appState = HaydnAppState(
            meAccountIdHex = "me", relayUrls = listOf(a, b), activeConversationId = gone,
            conversations = listOf(chat(gone, "bob", message("m1")), chat(other, "ann", message("m2"))),
        ),
    )
    private fun PersistedBetaBundle.deleted(id: String = gone, later: () -> Long = { hour }) = withoutChat(id, now, later = later)
    private fun archived(chat: String, id: String, at: Long) = ArchivedTextMessage(conversationId = chat, eventIdHex = id, fromMe = false, senderName = "Bob", text = "text", createdAtMs = at)

    @Test
    fun nothingOfTheChatIsLeftInTheState() {
        val next = bundle().deleted().copy(accountsToDelete = emptyList(), chatsToErase = emptyMap())
        val saved = kotlinx.serialization.json.Json.encodeToString(PersistedBetaBundle.serializer(), next)
        assertFalse(gone in saved, "the ID is still somewhere")
        assertFalse("bob" in saved, "the person is still in " + saved.substringBefore("bob").takeLast(150))
        assertEquals(bundle().conversationMeta.getValue(other), next.conversationMeta[other])
        assertEquals(listOf(other), next.appState.conversations.map { it.id })
        assertNull(next.appState.activeConversationId)
    }

    @Test
    fun eachServerDeletesTheAccountsAtATimeOfItsOwn() {
        var n = 0
        val next = bundle().deleted { ++n * hour }
        assertEquals(listOf(setOf(a, b), setOf(c)), next.accountsToDelete.map { it.dueAtMs.keys })
        val times = next.accountsToDelete.flatMap { it.dueAtMs.values }
        assertEquals(times.size, times.toSet().size)
        assertTrue(times.all { it > now })
        // Until then their keys stay, and the servers may be asked.
        assertTrue(next.accountsToDelete.all { it.account in next.chatAccounts() })
        assertTrue(c in next.chatServers())
        assertFalse(c in next.chatServers(includeArchived = false))
        val (chat, calls) = next.accountsToDelete.map { it.account }
        val half = next.withAccountGone(chat, a)
        assertEquals(setOf(b), half.accountsToDelete.first().dueAtMs.keys)
        assertEquals(emptyList(), half.withAccountGone(chat, b).withAccountGone(calls, c).accountsToDelete)
    }

    /** Somebody writes "see you at eight" and deletes the chat. The other phone may be off for days. */
    @Test
    fun whatWasSentCanStillArrive() {
        val day = 24 * hour
        fun mine(at: Long, delivery: BetaDeliveryStatus? = BetaDeliveryStatus.SENT_TO_RELAY, file: Boolean = false, expires: Long? = null) =
            message("mine", at).copy(fromMe = true, delivery = delivery, largeFileIdHex = "f".takeIf { file }, expiresAtMs = expires)
        fun stays(isGroup: Boolean, vararg messages: BetaMessage) = chat(gone, "bob", *messages).copy(isGroup = isGroup).sentStaysMs(now)
        assertEquals(0L, stays(false, message("theirs", now)), "what came for this phone goes within hours")
        assertEquals(13 * day, stays(false, mine(now - 5 * day), mine(now - day), message("theirs", now)))
        assertEquals(0L, stays(false, mine(now - 15 * day, file = true)))
        assertEquals(0L, stays(false, mine(now, BetaDeliveryStatus.QUEUED_OFFLINE), mine(now, BetaDeliveryStatus.FAILED)))
        assertEquals(6 * day, chat(gone, "bob", mine(now - day, file = true)).copy(readByPeerUpToMs = now).sentStaysMs(now), "they can read it without loading the photo")
        assertEquals(0L, chat(gone, "bob", mine(now - day)).copy(readByPeerUpToMs = now).sentStaysMs(now))
        assertEquals(hour, stays(false, mine(now - day, expires = now + hour)), "a message that disappears doesn't have to stay longer")
        assertEquals(6 * day, stays(true, mine(now - day, file = true), mine(now)), "messages in a group are in its boxes")

        val sent = bundle().let { it.copy(appState = it.appState.copy(conversations = listOf(chat(gone, "bob", mine(now))))) }.deleted()
        val (chat, calls) = sent.accountsToDelete.map { it.dueAtMs.values }
        assertTrue(chat.all { it == now + 14 * day + hour } && calls.all { it == now + hour })
    }

    @Test
    fun aServerThatIsGoneForGoodIsNotAskedForever() {
        val next = bundle().deleted()
        assertTrue(next.withoutHopelessDeletions(now + 24 * hour) === next)
        assertEquals(emptyList(), next.withoutHopelessDeletions(now + 60 * 24 * hour).accountsToDelete)
    }

    @Test
    fun aPersonInAnotherChatOrGroupStaysKnown() {
        val both = bundle().let { it.copy(smallGroups = mapOf(group to groupOf("bob"))) }.deleted()
        assertTrue("bob" in both.peerStatementsJson)
        assertFalse("bob" in bundle().deleted().peerStatementsJson)
        val blocked = bundle().copy(blockedAccounts = setOf("bob")).deleted()
        assertEquals(mapOf("bob" to "Bob"), blocked.blockedNames)
        assertTrue("bob" in blocked.blockedAccounts)
    }

    private fun groupOf(owner: String, me: ChatAccount? = null) = SmallGroupMeta(
        group, "Trip", owner, listOf("me", "bob"), shared = testSecrets, me = me, sendsAs = account("files", a), callsAs = account("rings", c),
    )

    @Test
    fun theMakersAccountOfAGroupStaysUntilTheOthersReadThatItIsClosed() {
        val start = bundle().copy(smallGroups = mapOf(group to groupOf("me", me = account("maker", a))))
            .let { it.copy(appState = it.appState.copy(conversations = it.appState.conversations + BetaConversation(group, group, "Trip", "", isGroup = true))) }
        val due = start.deleted(group).accountsToDelete.associate { it.account.namespace.substringAfterLast('.') to it.dueAtMs.values.min() - now }
        assertEquals(setOf("files", "rings", "maker"), due.keys)
        assertTrue(due.getValue("maker") > 14 * 24 * hour && due.getValue("files") <= 6 * hour)
    }

    @Test
    fun onlyBeingAddedAgainBringsAGroupBack() {
        val start = bundle().copy(smallGroups = mapOf(group to groupOf("bob")))
            .let { it.copy(appState = it.appState.copy(conversations = it.appState.conversations + BetaConversation(group, group, "Trip", "", isGroup = true))) }
        val next = start.deleted(group)
        assertTrue(next.isDeleted(group))
        assertTrue(next.staysDeleted(group, keyNumber = 1), "a late key")
        assertFalse(next.staysDeleted(group, keyNumber = 2))
        assertFalse(next.staysDeleted(other, keyNumber = 1))
        // Of one from a restore, this phone doesn't know the last key.
        val restored = start.copy(smallGroups = emptyMap()).deleted(group)
        assertTrue(restored.staysDeleted(group, keyNumber = 900))
    }

    @Test
    fun theWholeChatLeavesTheBackupAndLaterMessagesStay() {
        val next = bundle().deleted()
        val mark = next.hiddenInBackup.keys.single()
        assertTrue(isWholeChat(mark))
        assertEquals(setOf(backupId(other, "m0")), next.hiddenFromBackup)
        assertEquals(listOf(backupId(other, "m2")), next.archivedMessageEventIds)
        val left = listOf(archived(gone, "x", now - 5), archived(other, "y", now - 5), archived(gone, "z", now + 5)).without(setOf(mark))
        assertEquals(listOf("y", "z"), left.map { it.eventIdHex })
        // With the backup off, only the next one that is turned on has to know.
        val off = bundle().let { it.copy(appState = it.appState.copy(messageBackupEnabled = false)) }.deleted()
        assertTrue(off.hiddenInBackup.isEmpty() && off.hiddenFromBackup.any(::isWholeChat))
    }

    @Test
    fun anOlderContactListDoesNotBringTheChatBack() {
        fun list(at: Long) = RecoveryDirectoryPayload(revision = 1, writer = "", updatedAtMs = at, contacts = listOf(RecoveryContactEntry(gone, "bob", "Bob")))
        val here = bundle().deleted()
        assertFalse(gone in here.withDirectory(list(now + hour), late = true, now + hour).appState.conversations.map { it.id })
        // The same after a restore, where only the backup says it.
        val mark = here.hiddenInBackup.keys
        val restored = PersistedBetaBundle(hiddenFromBackup = mark)
        assertEquals(emptyList(), restored.withDirectory(list(now - hour), late = true, now).appState.conversations)
        assertEquals(listOf(gone), restored.withDirectory(list(now + hour), late = true, now).appState.conversations.map { it.id })
    }

    @Test
    fun notesGoWithTheirFilesAndNewOnesAreKept() {
        val file = ChatFile("f".repeat(64), "k", "h", 5)
        val start = bundle().withNotes().let { it.withChat(NOTES_CHAT) { chat -> chat.copy(messages = listOf(message("n1").copy(file = file))) } }
        val next = start.withoutChat(NOTES_CHAT, now, listOf(file)) { hour }
        assertTrue(next.appState.conversations.none { it.isNotes })
        assertEquals(mapOf(NOTES_CHAT to listOf(file)), next.chatsToErase)
        assertEquals(emptyList(), next.accountsToDelete)
        val again = listOf(archived(NOTES_CHAT, "n2", now + 1)).without(next.hiddenInBackup.keys)
        assertEquals(1, again.size)
    }

    @Test
    fun aRestoredChatDeletedBeforeItWentOnIsQueuedAndDeletedOnEveryServer() {
        val on = GoesOn("5e".repeat(32), lockedFor(1), listOf(a, b), "a1".repeat(32))
        val restored = PersistedBetaBundle(
            restoredChats = mapOf(gone to RestoredChat(sinceMs = now, goesOn = on, opened = "secret")),
            appState = HaydnAppState(
                meAccountIdHex = "me", relayUrls = listOf(a), activeConversationId = gone,
                conversations = listOf(chat(gone, "bob"), chat(other, "ann")),
            ),
        )
        val deleted = restored.withoutChat(gone, now) { hour }
        val one = deleted.restoredToDelete.single()
        assertEquals(RestoredToDelete(on, "secret", now + hour), one)
        assertEquals(setOf(a, b), deleted.serversToTell())
        val saved = kotlinx.serialization.json.Json.encodeToString(PersistedBetaBundle.serializer(), deleted.copy(restoredToDelete = emptyList(), chatsToErase = emptyMap()))
        assertFalse(gone in saved, "the ID is still somewhere")
        assertFalse("bob" in saved, "the person is still somewhere")

        val made = account("made", a)
        val swapped = deleted.withKeysToDelete(one, made, now + hour) { 2 * hour }
        assertTrue(swapped.restoredToDelete.isEmpty())
        assertEquals(listOf(setOf(a, b)), swapped.accountsToDelete.map { it.dueAtMs.keys })
        assertEquals(listOf(setOf(b)), swapped.withAccountGone(made, a).accountsToDelete.map { it.dueAtMs.keys })
        assertTrue(swapped.withAccountGone(made, a).withAccountGone(made, b).accountsToDelete.isEmpty())

        assertTrue(deleted.withoutHopelessDeletions(now + 24 * hour) === deleted)
        assertTrue(deleted.withoutHopelessDeletions(now + 42 * 24 * hour).restoredToDelete.isEmpty())
    }
}
