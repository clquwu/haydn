package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecordsLaterTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val start = 1_000 * hour
    private val own = "https://own.example"
    private val other = "https://other.example"
    private fun random(seed: Int = 1) = Random(seed)
    private fun chat(id: String, contact: String, server: String = own, second: String = "", startedAtMs: Long = start, checkAtMs: Long = start + 5 * minute) = ConversationCryptoMeta(
        id, true, "", "", contact, me = testMe, peerSide = "side", peerDeviceIdHex = "phone", originOperatorUrl = server, secondOperatorUrl = second,
        startedAtMs = startedAtMs, checkTheirRecordAtMs = checkAtMs,
    )
    private fun bundle(vararg chats: ConversationCryptoMeta, archived: String = "") = PersistedBetaBundle(
        appState = HaydnAppState(
            meAccountIdHex = "me", relayUrls = listOf(own),
            conversations = chats.map { BetaConversation(id = it.groupIdHex, coppiceGroupIdHex = it.groupIdHex, title = "", peerAccountIdHex = it.peerAccountIdHex, isReadOnlyArchive = it.groupIdHex == archived) },
        ),
        conversationMeta = chats.associateBy { it.groupIdHex },
    )

    @Test fun aNewChatAsksAfterSomeMinutes() {
        val times = List(200) { chat("c", "ada").beganAt(start, random(it)).checkTheirRecordAtMs - start }
        assertTrue(times.all { it in 2 * minute until 12 * minute } && times.max() - times.min() > 8 * minute)
        val new = bundle(chat("c", "ada"))
        assertTrue(new.isTooEarlyToAsk("ada", start + 4 * minute))
        assertFalse(new.isTooEarlyToAsk("ada", start + 5 * minute))
        assertTrue(new.isCheckOpen("c"), "until a server had it")
        assertFalse(new.isTooEarlyToAsk("somebody", start))
    }

    @Test fun anotherChatWithThemStillWatchesTheirAccount() {
        val both = bundle(chat("old", "ada", checkAtMs = 0), chat("new", "ada", server = other))
        assertFalse(both.isTooEarlyToAsk("ada", start + minute))
        assertEquals(listOf("old"), both.chatsWith("ada").filter { it.mayAskAboutThem(start + minute) }.map { it.groupIdHex }, "but not on the server of the new chat")
        // One that ended doesn't count.
        assertTrue(bundle(chat("old", "ada", checkAtMs = 0), chat("new", "ada", server = other), archived = "old").isTooEarlyToAsk("ada", start + minute))
    }

    @Test fun eachServerHearsOfANewContactAtItsPlannedTime() {
        val both = bundle(chat("old", "ada", checkAtMs = 0), chat("new", "ada", server = other, checkAtMs = start + 5 * minute))
        assertEquals(null, both.plannedToAskAtMs("ada", own, start), "it knows them")
        assertEquals(start + 5 * minute, both.plannedToAskAtMs("ada", other, start))
        assertEquals(null, both.plannedToAskAtMs("ada", other, start + 5 * minute))
        val missed = both.plannedToAskAtMs("ada", other, start + 8 * minute)
        assertEquals(start + 5 * minute, missed, "until there is a new time")
        assertEquals(null, both.plannedToAskAtMs("somebody", own, start))
    }

    private fun PersistedBetaBundle.withGroup(id: String, owner: String, vararg others: String, over: Boolean = false, shared: GroupSecrets = testSecrets) = copy(
        smallGroups = smallGroups + (id to SmallGroupMeta(id, id, owner, listOf(owner) + others, shared = shared)),
        appState = appState.copy(conversations = appState.conversations + BetaConversation(id, id, id, "", isGroup = true, isReadOnlyArchive = over)),
    )
    private fun PersistedBetaBundle.archive(vararg chats: String) =
        copy(appState = appState.copy(conversations = appState.conversations.map { if (it.id in chats) it.copy(isReadOnlyArchive = true) else it }))

    @Test fun somebodyInTheArchiveIsWatchedWhileThereIsAGroupWithThem() {
        val chats = bundle(chat("c", "ada", server = other, second = own, checkAtMs = 0), chat("d", "bob", checkAtMs = 0), chat("e", "eve", checkAtMs = 0)).archive("c", "d")
        assertEquals(emptySet(), chats.archivedMembers(), "nobody asks about them without a group")
        assertEquals(emptySet(), chats.withGroup("g", "ada", "me", "bob", over = true).archivedMembers(), "or after the group ended")
        val group = chats.withGroup("g", "ada", "me", "bob", "eve", "someone")
        assertEquals(setOf("ada", "bob"), group.archivedMembers(), "eve has a chat, and of someone no server is known")
        assertEquals(listOf("ada", "bob") to listOf("ada"), group.archivedMembersOn(own, start) to group.archivedMembersOn(other, start), "on both servers of the chat, and no other")
        assertEquals(emptyList(), group.archivedMembersOn("https://third.example", start))
        val again = bundle(chat("c", "ada", checkAtMs = 0), chat("new", "ada", checkAtMs = 0)).archive("c").withGroup("g", "ada", "me")
        assertEquals(emptySet(), again.archivedMembers(), "a new chat watches them already")
        val new = bundle(chat("c", "ada")).archive("c").withGroup("g", "ada", "me")
        assertEquals(emptyList<String>() to listOf("ada"), new.archivedMembersOn(own, start) to new.archivedMembersOn(own, start + 5 * minute), "not before the time planned for it")
    }

    @Test fun aRemovedPhoneOfSomebodyInTheArchiveEndsTheirGroupAndABrowserDoesNot() {
        val key = ByteArray(32) { 7 }
        val before = bundle(chat("c", "ada", checkAtMs = 0)).archive("c").withGroup("hers", "ada", "me").withGroup("mine", "me", "ada", "bob")
        fun PersistedBetaBundle.lost() = smallGroups.filterValues { it.ownerLostReadOnly }.keys
        assertEquals(setOf("hers"), before.withListOf("ada", setOf("phone"), setOf("new")).lost())
        assertEquals(before, before.withListOf("ada", setOf("phone", "browser"), setOf("phone")), "only a browser went")
        assertEquals(before, before.withListOf("ada", setOf("new", "browser"), setOf("new")), "the phone of the old chat went long ago")
        // The group is from the new phone, whatever happens to the one before it.
        val signed = bundle(chat("c", "ada", checkAtMs = 0)).archive("c").withGroup("hers", "ada", "me", shared = testSecrets.withKeyOf("ada", key, 20, KeyPhone("new", 2)))
        assertEquals(emptySet(), signed.withListOf("ada", setOf("phone", "new"), setOf("new")).lost())
        assertEquals(setOf("hers"), signed.withListOf("ada", setOf("phone", "new"), setOf("third")).lost())
    }

    @Test fun aServerMayNotKnowANewContactForADay() {
        val new = bundle(chat("c", "ada"))
        assertTrue(new.mayBeUnknown("ada", start + 23 * hour))
        assertFalse(new.mayBeUnknown("ada", start + 24 * hour))
        assertFalse(new.mayBeUnknown("ada", start - minute), "the clock was turned back")
        assertFalse(bundle(chat("c", "ada", checkAtMs = 0)).mayBeUnknown("ada", start + hour), "a server had it before")
        assertFalse(bundle(chat("old", "ada", checkAtMs = 0), chat("c", "ada")).mayBeUnknown("ada", start + hour))
        assertFalse(new.mayBeUnknown("somebody", start))
    }

    @Test fun whatWasMissedDoesNotAllHappenWhenTheAppOpens() {
        val chats = List(20) { chat("c$it", "contact$it", server = other) }
        val saved = bundle(*chats.toTypedArray())
        val now = start + 8 * minute
        assertTrue(chats.all { saved.isTooEarlyToAsk(it.peerAccountIdHex, now) }, "it isn't asked before there is a new time")
        val planned = saved.withPlannedRecords(now, random())
        val times = planned.conversationMeta.values.map { it.checkTheirRecordAtMs - now }
        assertTrue(times.all { it in 0 until 3 * minute } && times.distinct().size == 20)
        // Whoever opens the app only shortly each time can't put it off for ever.
        val late = saved.withPlannedRecords(start + 13 * minute, random())
        assertSame(late, late.withPlannedRecords(start + 5 * hour, random()))
        assertFalse(late.isTooEarlyToAsk("contact0", start + 5 * hour))
    }

    @Test fun aWrongClockHoldsNothingBack() {
        val planned = bundle(chat("c", "ada", startedAtMs = start + 9_000 * hour, checkAtMs = start + 9_001 * hour)).withPlannedRecords(start, random())
        assertFalse(planned.isTooEarlyToAsk("ada", start))
        assertFalse(planned.mayBeUnknown("ada", start))
    }

    @Test fun ownRecordComesHoursLaterAndOnlyToServersOfChats() {
        val waiting = PendingOutgoingInvite("t", "", "", "", "", originOperatorUrl = "https://invite.example", expiresAtMs = 1L, me = testMe, sealedIntroJson = "{}", creatorReal = "", replyKeyHex = "")
        val planned = bundle(chat("c", "ada", server = other)).copy(pendingOutgoingInvites = mapOf("t" to waiting)).withPlannedRecords(start, random())
        assertEquals(setOf(other), planned.recordOnServers.keys, "not to the user's own, which has it, and not for a request")
        val plan = planned.recordOnServers.getValue(other)
        assertTrue(plan.atMs - start in hour until 6 * hour && !plan.isThere)
        assertEquals(listOf(own), planned.serversWithOwnRecord(), "nobody else would have to hear of a removed device")
        assertSame(planned, planned.withPlannedRecords(start + minute, random(2)))
        val there = planned.copy(recordOnServers = mapOf(other to plan.copy(isThere = true)))
        assertEquals(listOf(own, other), there.serversWithOwnRecord())
        assertEquals(there.recordOnServers, there.withPlannedRecords(start + 900 * hour, random()).recordOnServers)
        // Once nothing is left there.
        assertEquals(emptyMap(), there.copy(conversationMeta = emptyMap()).withPlannedRecords(start, random()).recordOnServers)
    }

    @Test fun severalServersGetItAtDifferentTimes() {
        val planned = bundle(*Array(9) { chat("c$it", "a$it", server = "https://$it.example") }).withPlannedRecords(start, random())
        assertEquals(9, planned.recordOnServers.values.map { it.atMs }.distinct().size)
        assertNotEquals(planned.recordOnServers, bundle(*Array(9) { chat("c$it", "a$it", server = "https://$it.example") }).withPlannedRecords(start, random(7)).recordOnServers)
    }

    @Test fun anOldChatThatMovedAltogetherDoesNotWaitForHours() {
        val now = start + 100 * hour
        val moved = bundle(chat("c", "ada", server = other, second = "https://third.example", checkAtMs = 0)).withPlannedRecords(now, random())
        assertTrue(moved.recordOnServers.values.all { it.atMs - now < 12 * minute })
        // One of its servers has it already.
        val half = bundle(chat("c", "ada", server = own, second = other, checkAtMs = 0)).withPlannedRecords(now, random())
        assertTrue(half.recordOnServers.getValue(other).atMs - now >= hour)
    }

    @Test fun thePictureWaitsForTheCheck() {
        val picture = "p".repeat(64)
        fun with(chat: ConversationCryptoMeta) = bundle(chat).let { it.copy(appState = it.appState.copy(pictures = mapOf("me" to picture))) }
        assertFalse(with(chat("c", "ada")).owesProfile("c"))
        assertTrue(with(chat("c", "ada", checkAtMs = 0)).owesProfile("c"))
    }
}
