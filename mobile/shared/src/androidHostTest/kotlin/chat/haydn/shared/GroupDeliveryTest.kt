package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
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
}
