package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    private fun meta(id: String, account: String) = ConversationCryptoMeta(id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = account, me = testMe.copy(accountIdHex = me), peerSide = "side", peerDeviceIdHex = "phone")

    private val before = PersistedBetaBundle(
        conversationMeta = mapOf("bob" to meta("bob", bob), "eve" to meta("eve", eve)),
        smallGroups = listOf(trip, work).associateWith { SmallGroupMeta(
            it, it, me, listOf(me, bob), emptyMap(), shared = testSecrets.copy(boxes = listOf(KnownBox(GroupBox("https://relay.example", it, "f".repeat(64))))),
        ) },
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
    fun aLockedPhoneStaysQuietForWhatIsMuted() {
        val channel = wakeChannel("bob", me)
        val ofTrip = before.smallGroups.getValue(trip).shared.wakeChannel()!!
        assertEquals(emptySet(), before.quietWakeChannels())
        assertEquals(setOf(channel), before.withMuted("bob", true).quietWakeChannels(), "groups with Bob have channels of their own")
        assertEquals(setOf(ofTrip), before.withMuted(trip, true).quietWakeChannels())
        assertEquals(emptySet(), before.withMuted(trip, true).withMuted(trip, false).quietWakeChannels())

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
        assertEquals(emptyMap(), free.unblocksToTell, "no server ever heard of the block")
        assertEquals(emptyMap(), free.blockedNames)
        assertEquals(free, free.withUnblockedAccount(asked), "twice changes nothing")
        assertEquals("Account cccccccc", blocked.copy(blockedNames = emptyMap()).blockedPeople().first { it.accountIdHex == asked }.name)
    }

    /** Each request comes from an account of its own, and a server that declined it doesn't know who that was. */
    @Test
    fun whoeverIsUnblockedCanAskAgainWithTheSameRequest() {
        fun request(from: String, asker: String) = PendingHandleRequest(
            id = 7, handle = "ada", senderAccount = from, senderDisplayName = "", introText = "", introProofJson = "", createdAtMs = 1, askedBy = asker,
        )
        val servers = listOf("https://a", "https://b")
        val asker = "d".repeat(64)
        val blocked = before.copy(appState = before.appState.copy(relayUrls = servers)).withDeclined(request(bob, asker)).withBlocked("bob")
        assertEquals(blocked, blocked.withDeclined(request(bob, asker)), "twice changes nothing")
        val free = blocked.withUnblocked("bob")
        assertEquals(mapOf(asker to servers.toSet()), free.unblocksToTell, "each server has to hear it")
        assertEquals(emptyMap(), free.declinedAskers)

        val many = (0 until 300).fold(blocked) { next, i -> next.withDeclined(request(i.toString().padStart(64, '0'), asker)) }
        assertEquals(200, many.declinedAskers.size)
        assertTrue(bob in many.declinedAskers, "still needed")
    }

    @Test
    fun decliningAndBlockingSavesBlockAndName() {
        val request = PendingHandleRequest(
            id = 9, handle = "me", senderAccount = bob, senderDisplayName = "Bob", introText = "", createdAtMs = 1,
        )
        val blocked = before.withBlockedAsker(request)
        assertTrue(bob in blocked.blockedAccounts)
        assertEquals("Bob", blocked.blockedNames[bob])
        val nameless = before.withBlockedAsker(request.copy(senderDisplayName = ""))
        assertTrue(bob in nameless.blockedAccounts)
        assertFalse(bob in nameless.blockedNames)
    }

    @Test
    fun openingAChatTakesTheMarkAway() {
        val marked = before.withChat("eve") { it.copy(markedUnread = true) }
        assertTrue(marked.chat("eve").markedUnread)
        assertFalse(marked.withChatRead("eve").chat("eve").markedUnread)
    }
}
