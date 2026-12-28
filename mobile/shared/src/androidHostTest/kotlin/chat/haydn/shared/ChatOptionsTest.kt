package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatOptionsTest {
    private val me = "aa".repeat(32)
    private val bob = "bb".repeat(32)
    private val eve = "ee".repeat(32)
    private val trip = "11".repeat(32)
    private val work = "22".repeat(32)

    private fun message(id: String) = BetaMessage(id, fromMe = false, senderName = "Bob", text = "Hi", createdAtMs = 1, timeLabel = "")
    private fun chat(id: String, account: String) = BetaConversation(id, id, id, account)
    private fun group(id: String) = BetaConversation(id, id, id, "", isGroup = true)
    private fun meta(id: String, account: String) = ConversationCryptoMeta(id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = account)

    private val before = PersistedBetaBundle(
        conversationMeta = mapOf("bob" to meta("bob", bob), "eve" to meta("eve", eve)),
        smallGroups = listOf(trip, work).associateWith { SmallGroupMeta(it, it, me, listOf(me, bob), emptyMap()) },
        unnotifiedIncomingKeys = listOf("msg|bob|1", "msg|$trip|2", "msg|eve|3"),
        appState = HaydnAppState(
            isOnboarded = true, meAccountIdHex = me,
            conversations = listOf(chat("bob", bob).copy(unreadCount = 1, unreadIds = listOf("1")), chat("eve", eve), group(trip), group(work)),
        ),
    )

    private fun PersistedBetaBundle.chat(id: String) = appState.conversations.single { it.id == id }

    @Test
    fun aMutedChatCountsButDoesNotAlert() {
        val muted = before.withMuted("bob", true)
        assertEquals(listOf("msg|$trip|2", "msg|eve|3"), muted.unnotifiedIncomingKeys)
        val next = muted.withIncomingMessage("bob", message("4"), open = false)
        assertEquals(2, next.chat("bob").unreadCount)
        assertEquals(muted.unnotifiedIncomingKeys, next.unnotifiedIncomingKeys)
        val missed = muted.withIncomingMessage("bob", message("5"), open = false, alerts = true)
        assertTrue("msg|bob|5" in missed.unnotifiedIncomingKeys, "a missed call is still told")
        assertTrue("msg|bob|6" in next.withMuted("bob", false).withIncomingMessage("bob", message("6"), open = false).unnotifiedIncomingKeys)
        assertEquals(muted, muted.withMuted("bob", true))
    }

    @Test
    fun onlyTheMembersOfAMutedGroupAreTold() {
        assertEquals(emptySet(), before.withMuted("bob", true).chatsToTellMuted, "a chat between two stays on this phone")
        val muted = before.withMuted(trip, true)
        assertEquals(setOf("bob"), muted.chatsToTellMuted)
        assertEquals(listOf(trip), muted.mutedGroupsWith(bob))
        assertEquals(emptyList(), muted.mutedGroupsWith(eve))
        val loud = muted.copy(chatsToTellMuted = emptySet()).withMuted(trip, false)
        assertEquals(setOf("bob"), loud.chatsToTellMuted)
        assertEquals(emptyList(), loud.mutedGroupsWith(bob))

        val sent = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = 1, kind = EventKind.MutedGroups(listOf(trip)))
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        assertNull(WakeUps.kindOf(sent, 1, onCall = null), "nobody is woken to hear it")
        assertFailsWith<IllegalArgumentException> { sent.copy(kind = EventKind.MutedGroups(listOf("trip"))).encode() }
        assertFailsWith<IllegalArgumentException> { sent.copy(kind = EventKind.MutedGroups(List(101) { trip })).encode() }
    }

    @Test
    fun aLockedPhoneStaysQuietOnlyIfNothingLoudComesTheSameWay() {
        fun quiet(bundle: PersistedBetaBundle) = bundle.quietWakeChannels()
        val channel = wakeChannel("bob", me)
        assertEquals(emptySet(), quiet(before))
        assertEquals(emptySet(), quiet(before.withMuted("bob", true)), "both groups with Bob still alert")
        assertEquals(emptySet(), quiet(before.withMuted("bob", true).withMuted(trip, true)))
        assertEquals(setOf(channel), quiet(before.withMuted("bob", true).withMuted(trip, true).withMuted(work, true)))
        assertEquals(setOf(wakeChannel("eve", me)), quiet(before.withMuted("eve", true)))

        val watch = WakeWatch(ringMs = 60_000)
        fun hear(report: WakeTimes, atMs: Long) =
            watch.take(listOf(WakeAnswer("s", listOf(channel), WakeReport(atMs, mapOf(channel to report)))), { 0 }, atMs, quiet = setOf(channel))
        assertFalse(hear(WakeTimes(message = 900), 1_000).message)
        assertTrue(hear(WakeTimes(message = 900, call = 1_900), 2_000).ringing, "calls still ring")
    }

    @Test
    fun nothingFromSomebodyBlockedIsKeptOrFetched() {
        val request = PendingHandleRequest(id = 7, handle = "me", senderAccount = bob, senderDisplayName = "Bob", introText = "", createdAtMs = 1, originOperatorUrl = "https://s")
        val asked = before.copy(
            unnotifiedIncomingKeys = before.unnotifiedIncomingKeys + "hreq|https://s|7",
            appState = before.appState.copy(pendingHandleRequests = listOf(request)),
        )
        val blocked = asked.withBlocked("bob")
        assertEquals(setOf(bob), blocked.blockedAccounts)
        assertTrue(blocked.chat("bob").let { it.blocked && it.isReadOnlyArchive && it.unreadCount == 0 })
        assertTrue(blocked.conversationMeta.getValue("bob").egressFenced)
        assertEquals(listOf("msg|$trip|2", "msg|eve|3"), blocked.unnotifiedIncomingKeys)
        assertEquals(emptyList(), blocked.appState.pendingHandleRequests)
        assertFalse(blocked.chat("eve").blocked)

        val free = blocked.withUnblocked("bob")
        assertEquals(emptySet(), free.blockedAccounts)
        assertTrue(free.chat("bob").let { !it.blocked && it.isReadOnlyArchive }, "only a new invite opens a chat again")
        assertFailsWith<IllegalArgumentException> { before.withBlocked(trip) }
    }

    @Test
    fun somebodyBlockedWithoutAChatCanBeUnblocked() {
        val asked = "c".repeat(64)
        val servers = listOf("https://a", "https://b")
        val blocked = before.copy(appState = before.appState.copy(relayUrls = servers)).withBlocked("bob")
            .let { it.copy(blockedAccounts = it.blockedAccounts + asked, blockedNames = mapOf(asked to "Cleo")) }
        assertEquals(setOf(bob, asked), blocked.blockedPeople().map { it.accountIdHex }.toSet())
        assertTrue(blocked.blockedPeople().any { it.accountIdHex == asked && it.name == "Cleo" })

        val free = blocked.withUnblockedAccount(asked)
        assertEquals(setOf(bob), free.blockedAccounts)
        assertEquals(mapOf(asked to servers.toSet()), free.unblocksToTell, "each server has a block of its own")
        assertEquals(emptyMap(), free.blockedNames)
        assertEquals(free, free.withUnblockedAccount(asked), "twice changes nothing")
        assertEquals("Account cccccccc", blocked.copy(blockedNames = emptyMap()).blockedPeople().first { it.accountIdHex == asked }.name)

        val again = free.withUnblocked("bob").withBlocked("bob")
        assertEquals(setOf(asked), again.unblocksToTell.keys, "blocked again, so nothing is taken back")
    }

    @Test
    fun openingAChatTakesTheMarkAway() {
        val marked = before.withChat("eve") { it.copy(markedUnread = true) }
        assertTrue(marked.chat("eve").markedUnread)
        assertFalse(marked.withChatRead("eve").chat("eve").markedUnread)
    }
}
