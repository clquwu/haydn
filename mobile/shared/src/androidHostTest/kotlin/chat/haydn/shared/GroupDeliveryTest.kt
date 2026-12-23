package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GroupDeliveryTest {
    private val event = WaitingGroupEvent("g", "m", "00")
    private fun bundle(status: BetaDeliveryStatus, vararg notSentTo: String) = PersistedBetaBundle(
        smallGroups = mapOf("g" to SmallGroupMeta("g", "Group", "me", listOf("me", "ada", "bob"))),
        appState = HaydnAppState(
            conversations = listOf(
                BetaConversation("g", "g", "Group", "", isGroup = true, messages = listOf(
                    BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = status, notSentTo = notSentTo.toList()),
                )),
            ),
        ),
    )
    private fun PersistedBetaBundle.message() = appState.conversations.single().messages.single()
    private fun PersistedBetaBundle.status() = message().delivery

    @Test
    fun aMessageIsOnlySentOnceEverybodyHasIt() {
        val sending = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("ada", "bob"), event)
        val first = sending.withoutWaiting("ada", event).withGroupCopySent("g", "m", "ada")
        assertEquals(BetaDeliveryStatus.SENDING, first.status(), "bob's copy is still on its way")
        val settled = first.withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, settled.status())
        assertEquals(listOf("bob"), settled.message().notSentTo)
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, settled.withGroupCopySent("g", "m", "bob").status())
    }

    @Test
    fun aCopyCountsHoweverItWasSent() {
        val id = "ab".repeat(16)
        val group = "cd".repeat(32)
        val message = HaydnEvent(eventIdHex = id, createdAtMs = 1, kind = EventKind.Text("Hi"))
        fun copy(action: String) = HaydnEvent(
            eventIdHex = "ef".repeat(16), createdAtMs = 1,
            kind = EventKind.GroupSync(groupId = group, action = action, payloadJson = message.encode().toHexLower()),
        ).encode()
        val waiting = bundle(BetaDeliveryStatus.QUEUED_OFFLINE, "ada", "bob").let { b ->
            val chat = b.appState.conversations.single()
            b.copy(
                smallGroups = mapOf(group to b.smallGroups.getValue("g").copy(groupIdHex = group)),
                appState = b.appState.copy(conversations = listOf(chat.copy(id = group, messages = chat.messages.map { it.copy(eventIdHex = id) }))),
            )
        }
        val one = waiting.withCopySent(copy("message"), "ada")
        assertEquals(listOf("bob"), one.message().notSentTo)
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, one.withCopySent(copy("message"), "bob").status())
        assertEquals(waiting, waiting.withCopySent(copy("call"), "ada"))
        assertEquals(waiting, waiting.withCopySent(message.encode(), "ada"))
    }

    @Test
    fun aPartlySentMessageKnowsWhetherCopiesAreOnTheirWay() {
        val some = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("bob"), event).withGroupCopySent("g", "m", "ada").withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME to true, some.status() to some.message().copiesWaiting)
        assertEquals(false, some.withoutWaiting("bob", event).withSettledGroupMessages().message().copiesWaiting)
        assertEquals(false, some.withGroupCopySent("g", "m", "bob").message().copiesWaiting)
    }

    @Test
    fun aGroupOnlyLosesItsOwnerWhenNoOtherChatWithThemIsLeft() {
        fun chat(id: String, archived: Boolean = false) = BetaConversation(id, id, "Ada", "ada", isReadOnlyArchive = archived)
        fun lost(vararg chats: BetaConversation) =
            PersistedBetaBundle(appState = HaydnAppState(conversations = chats.toList())).isOwnerLost("ada") { it == "old" }
        assertEquals(true, lost(chat("old")))
        assertEquals(true, lost(chat("old", archived = true), chat("older", archived = true)))
        assertEquals(false, lost(chat("old", archived = true), chat("new")))
        assertEquals(false, lost(chat("new")))
        assertEquals(false, lost())
    }

    @Test
    fun aGroupThatWasInterruptedAtTheStartIsFinished() {
        fun early(group: String) = EarlyGroupEvent(group, "ada", "Ada", "00", createdAtMs = 1)
        val cut = bundle(BetaDeliveryStatus.SENDING).copy(earlyGroupEvents = listOf(early("g"), early("g"), early("not here yet")))
        assertEquals(setOf("g"), cut.newGroupsToFinish())
        assertEquals(setOf("g"), cut.copy(earlyGroupEvents = emptyList(), missedEarlyGroups = listOf("g", "h")).newGroupsToFinish())
    }

    @Test
    fun onlyWhatCouldNotBeSavedIsReadAgain() = runBlocking {
        var failedSaves = 3
        var read = 0
        skipUnless({ failedSaves }) { read++; error("nonsense") }
        assertEquals(1, read, "nonsense is skipped and doesn't stop the chat")
        assertFailsWith<IllegalStateException> { skipUnless({ failedSaves }) { failedSaves++; error("the disk is full") } }
        assertFailsWith<CancellationException> { skipUnless({ failedSaves }) { throw CancellationException("locked") } }
        Unit
    }

    @Test
    fun twoTimerChangesAtTheSameMomentEndTheSameEverywhere() {
        val chat = BetaConversation("c", "c", "Ada", "ada")
        val mine = chat.withTimer(60, 5, "aa").withTimer(3_600, 5, "bb")
        val theirs = chat.withTimer(3_600, 5, "bb").withTimer(60, 5, "aa")
        assertEquals(3_600, mine.disappearingSeconds)
        assertEquals(mine, theirs)
        assertEquals(60, mine.withTimer(60, 6, "00").disappearingSeconds)
        assertEquals(mine, mine.withTimer(60, 4, "ff"))
    }

    @Test
    fun aFileSomebodyCannotFetchStaysMarkedWithTheirName() {
        // Nothing waits for bob, because no server of his has the file.
        val sent = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("ada"), event)
            .withoutWaiting("ada", event).withGroupCopySent("g", "m", "ada").withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, sent.status())
        val group = sent.smallGroups.getValue("g").copy(memberDisplayNames = mapOf("ada" to "Ada", "bob" to "Bob"))
        assertEquals("Not sent to Bob", listOf(sent.message()).withMissingNames(group).single().sentToSomeLabel())
    }

    @Test
    fun aMessageNobodyGotWaitsOrFails() {
        val queued = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("ada"), event)
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, queued.withSettledGroupMessages().status())
        assertEquals(BetaDeliveryStatus.FAILED, queued.withoutWaiting("ada", event).withSettledGroupMessages().status())
        val draft = PersistedOutboxDraft(1, "w", "", "queued")
        val inOutbox = queued.withoutWaiting("ada", event).copy(
            conversationMeta = mapOf("dm" to ConversationCryptoMeta("dm", true, "", "", "ada")),
            outboxDrafts = mapOf("dm" to listOf(draft)),
        )
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, inOutbox.withSettledGroupMessages().status())
    }

    @Test
    fun messagesFromAnOlderVersionStillBecomeSent() {
        val old = bundle(BetaDeliveryStatus.QUEUED_OFFLINE)
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, old.withSettledGroupMessages().status())
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, old.withGroupCopySent("g", "m", "ada").status())
    }

    @Test
    fun theInviteToTheGroupOutlivesAFullQueue() {
        val invite = WaitingGroupEvent("g", "invite", "", action = GROUP_CREATE)
        val many = (1..600).map { WaitingGroupEvent("g", "m$it", "00") }
        val kept = limitWaiting(listOf(invite) + many)
        assertEquals(500, kept.size)
        assertEquals(invite, kept.first())
        assertEquals("m600", kept.last().eventIdHex)
        val large = limitWaiting(listOf(invite) + (1..10).map { WaitingGroupEvent("g", "l$it", "0".repeat(90_000)) })
        assertEquals(listOf("invite", "l6", "l7", "l8", "l9", "l10"), large.map { it.eventIdHex })
    }

    @Test
    fun oneSenderCannotPushOutTheEarlyMessagesOfOthers() {
        fun early(n: Int, sender: String, payload: String = "00") = EarlyGroupEvent("g", sender, sender, payload, n.toLong(), receivedAtMs = n.toLong())
        var kept = listOf(early(0, "ada"))
        repeat(400) { kept = limitEarly(kept, early(it + 1, "bob")) }
        assertEquals(101, kept.size)
        assertEquals("ada", kept.first().senderAccountIdHex)
        assertEquals(400L, kept.last().createdAtMs)
        repeat(10) { kept = limitEarly(kept, early(500 + it, "bob", "0".repeat(90_000))) }
        assertTrue(kept.sumOf { it.payloadHex.length } <= 300_002)
    }

    @Test
    fun theOutboxForgetsDisappearedTextOnceItIsNotNeeded() {
        fun draft(status: String, expires: Long?) = PersistedOutboxDraft(1, "e", "text", status, expiresAtMs = expires)
        val drafts = mapOf("c" to listOf(draft("uploaded", 5), draft("quarantined", 5), draft("queued", 5), draft("uploaded", 50), draft("uploaded", null)))
        assertEquals(listOf("", "", "text", "text", "text"), drafts.withoutExpiredText(10).getValue("c").map { it.eventBytesB64 })
    }

    @Test
    fun onlySavingDecidesWhetherAMessageCountsAsSent() = runBlocking {
        var delivered = 0
        saveThenDeliver("m", {}) { delivered++; error("The server doesn't answer") }
        assertEquals(1, delivered)
        val uncertain = assertFailsWith<UncertainAdmissionException> {
            saveThenDeliver("m", { throw UncertainWitnessCommitException("Maybe saved") }) { delivered++ }
        }
        assertEquals("m", uncertain.eventIdHex, "so the app looks for it instead of offering to send it again")
        assertFailsWith<IllegalArgumentException> { saveThenDeliver("m", { throw IllegalArgumentException("Full") }) { delivered++ } }
        assertEquals(1, delivered)
    }
}
