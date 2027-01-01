package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatAgainTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private val old = "1".repeat(64)
    private val new = "2".repeat(64)
    private val third = "3".repeat(64)
    private val other = "4".repeat(64)
    private val group = "5".repeat(64)
    private val me = "0e".repeat(32)
    private val ada = "aa".repeat(32)
    private val bob = "bb".repeat(32)
    private val servers = listOf("https://a.example", "https://b.example")

    private fun meta(id: String, person: String = ada, phone: String = "old") = ConversationCryptoMeta(
        groupIdHex = id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = person, me = testMe.copy(locked = lockedFor(1)),
        peerSide = "a1".repeat(32), peerDeviceIdHex = phone, enrollmentComplete = true, originOperatorUrl = servers[0], secondOperatorUrl = servers[1],
    )
    private fun message(id: String, mine: Boolean = false, delivery: BetaDeliveryStatus? = null) =
        BetaMessage(eventIdHex = id, outboxSequence = if (mine) 7 else null, fromMe = mine, senderName = null, text = id, createdAtMs = now - hour, timeLabel = "", delivery = delivery)
    private fun chat(id: String, person: String = ada, vararg messages: BetaMessage) =
        BetaConversation(id = id, coppiceGroupIdHex = id, title = "Ada", peerAccountIdHex = person, isLocalCoppiceBacked = true, messages = messages.toList())
    private fun event(n: Int) = HaydnEvent(eventIdHex = hexId(n).take(32), createdAtMs = now, kind = EventKind.Text("text $n"))
    private fun draft(n: Int, status: String) = PersistedOutboxDraft(n.toLong(), event(n).eventIdHex, Base64.encode(event(n).encode()), status)

    /** Two messages are on servers or on their way, one waits. */
    private fun stayed() = PersistedBetaBundle(
        conversationMeta = mapOf(old to meta(old).copy(hiddenEventIds = listOf("h")), other to meta(other, bob)),
        outboxDrafts = mapOf(old to listOf(draft(1, "uploaded"), draft(2, "queued"))),
        reactionIndex = mapOf(old to emptyMap()), localHistory = mapOf(old to LocalHistory()), messageCounts = mapOf(old to MessageCounts()),
        unnotifiedIncomingKeys = listOf("msg|$old|1", "msg|$other|1"),
        appState = HaydnAppState(
            meAccountIdHex = me, relayUrls = servers, activeConversationId = old,
            conversations = listOf(chat(old, ada, message("in"), message(event(2).eventIdHex, mine = true, delivery = BetaDeliveryStatus.QUEUED_OFFLINE)), chat(other, bob)),
        ),
    )

    @Test
    fun theChatStaysTheSameWithNewKeysAndSendsWhatWaited() {
        val waits = stayed().withNewPhone(setOf(old), now)
        assertEquals(now, waits.waitsSinceMs(old))
        assertNull(waits.waitsSinceMs(other))
        assertEquals(listOf(event(2).eventIdHex), waits.waitingSends.getValue(old).map { it.eventIdHex })
        assertEquals(listOf("uploaded"), waits.outboxDrafts.getValue(old).map { it.status }, "nothing is left that the old keys could still send")
        val next = waits.continuedAs(meta(new, phone = "new"), old, "", iAmNew = false, nowMs = now)
        val chat = next.appState.conversations.first { it.id == new }
        assertEquals(listOf(new, other), next.appState.conversations.map { it.id })
        assertEquals("Ada" to new, chat.title to next.appState.activeConversationId)
        assertEquals("Ada set up Haydn on a new phone.", chat.messages.last().text)
        assertTrue(chat.messages.last().isNotice && !chat.isReadOnlyArchive && chat.trustStatus == BetaTrustStatus.UNVERIFIED)
        assertEquals(old, next.nameOf(new))
        val sends = next.outboxDrafts.getValue(new).single()
        assertEquals("queued" to event(2).eventIdHex, sends.status to sends.eventIdHex)
        val shown = chat.messages.first { it.eventIdHex == event(2).eventIdHex }
        assertEquals(sends.sequence to BetaDeliveryStatus.QUEUED_OFFLINE, shown.outboxSequence to shown.delivery)
        assertNull(next.waitsSinceMs(new))
        assertEquals(listOf("h"), next.conversationMeta.getValue(new).hiddenEventIds)
        assertEquals(listOf("msg|$new|1", "msg|$other|1"), next.unnotifiedIncomingKeys)
        // The old number is only left as the name, and for erasing its keys.
        val saved = kotlinx.serialization.json.Json.encodeToString(PersistedBetaBundle.serializer(), next.copy(firstIds = emptyMap(), chatsToErase = emptyMap()))
        assertFalse(old in saved, "still in " + saved.substringBefore(old).takeLast(150))
        assertTrue(old in next.chatsToErase)

        val twice = next.withNewPhone(setOf(new), now + hour).continuedAs(meta(third, phone = "third"), new, "", iAmNew = false, nowMs = now + hour)
        assertEquals(old, twice.nameOf(third), "it keeps its first name")
        assertEquals(mapOf(third to old), twice.firstIds)
    }

    @Test
    fun aRestoredChatWaitsAndGoesOnUnlessItEnded() {
        val on = GoesOn("5e".repeat(32), lockedFor(1), servers, "a1".repeat(32))
        val entry = RecoveryContactEntry(old, ada, "Ada", goesOn = on)
        val payload = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = listOf(entry, RecoveryContactEntry(other, bob, "Bob")), writer = "")
        val restored = PersistedBetaBundle(appState = HaydnAppState(isOnboarded = true, meAccountIdHex = me)).withDirectory(payload, late = false, nowMs = now)
        assertEquals(now, restored.waitsSinceMs(old))
        assertEquals(setOf(old), restored.chatsNeedingWords())
        assertNull(restored.waitsSinceMs(other), "there is nothing to go on with")
        assertEquals(on, restored.goesOn(restored.appState.conversations.first { it.id == old }), "another restore finds it too")
        val shown = restored.appState.conversations.first { it.id == old }.waiting(restored.waitsSinceMs(old), needsWords = true)
        assertFalse(shown.isReadOnlyArchive || shown.isLocalCoppiceBacked)
        assertTrue(shown.needsWords)

        // The user still uses the phone before, so its chats stay there.
        val both = PersistedBetaBundle(appState = HaydnAppState(isOnboarded = true, meAccountIdHex = me), oldPhoneStays = true)
            .withDirectory(payload.copy(contacts = payload.contacts + RecoveryContactEntry(group, "", "Trip", isGroup = true, maker = me, goesOn = GoesOn(members = listOf(GoesOn.memberMark(ada))))), late = false, nowMs = now)
        assertNull(both.waitsSinceMs(old))
        assertEquals(emptySet(), both.openingAccounts(ByteArray(32) { 7 }).chatsToOpen())
        assertEquals(on, both.goesOn(both.appState.conversations.first { it.id == old }), "a later restore can still take them over")

        val done = restored.continuedAs(meta(new, phone = "their phone"), old, "", iAmNew = true, nowMs = now)
        assertEquals("You set up Haydn on a new phone.", done.appState.conversations.first { it.id == new }.messages.last().text)
        assertFalse(old in done.restoredChats || old in done.chatsToErase)

        val archived = restored.withArchivedChat(old)
        assertNull(archived.waitsSinceMs(old))
        assertNull(archived.goesOn(archived.appState.conversations.first { it.id == old }))
        val blocked = restored.copy(blockedAccounts = setOf(ada))
        assertNull(blocked.goesOn(blocked.appState.conversations.first { it.id == old }))
        assertFalse(old in restored.withoutChat(old, now) { hour }.restoredChats)
    }

    @Test
    fun onlyTheTwoFindTheInviteAndOneOfThemAnswers() {
        val token = inviteAgain(old, "a", "b", "list", 1)
        assertTrue(Regex("[0-9a-f]{32}").matches(token))
        val others = listOf(inviteAgain(new, "a", "b", "list", 1), inviteAgain(old, "b", "a", "list", 1), inviteAgain(old, "a", "c", "list", 1), inviteAgain(old, "a", "b", "newer", 1), inviteAgain(old, "a", "b", "list", 2))
        assertEquals(6, (others + token).toSet().size)
        assertTrue(answersIn("a", "b", haveNewPhone = false))
        assertNotEquals(answersIn("a", "b", haveNewPhone = true), answersIn("b", "a", haveNewPhone = true))
    }

    @Test
    fun itLooksOftenAtFirstAndSeldomLater() {
        val waits = listOf(0L, hour, 24 * hour, 7 * 24 * hour).map(::lookAgainAfterMs)
        assertEquals(waits.sorted(), waits)
        assertEquals(4, waits.toSet().size)
    }

    @Test
    fun anOwnGroupGoesOnWithTheSamePeopleAndHigherNumbers() {
        val entry = RecoveryContactEntry(group, "", "Trip", isGroup = true, memberNames = listOf("Me", "Ada", "Bob"), maker = me, goesOn = GoesOn(members = listOf(ada, bob, "cc".repeat(32)).map(GoesOn::memberMark)))
        val payload = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = listOf(entry, RecoveryContactEntry(old, ada, "Ada"), RecoveryContactEntry(other, bob, "Bob")), writer = "")
        val restored = PersistedBetaBundle(appState = HaydnAppState(isOnboarded = true, meAccountIdHex = me, meName = "Me"), blockedAccounts = setOf(bob)).withDirectory(payload, late = false, nowMs = now)
        assertEquals(setOf(group), restored.chatsToOpen())
        val next = restored.withOwnGroupAgain(group, now)
        val meta = next.smallGroups.getValue(group)
        assertEquals(listOf(me, ada), meta.memberAccountIds, "without somebody who was blocked, and without somebody nobody knows any more")
        assertEquals(GroupPlans(roster = true, newKey = true, newBoxes = true), meta.shared.plans)
        assertTrue(meta.shared.letIn.isEmpty() && meta.shared.slots.isEmpty())
        val chat = next.appState.conversations.first { it.id == group }
        assertFalse(chat.isReadOnlyArchive)
        assertEquals("You set up Haydn on a new phone. In this group, once your chats with them are set up again: Ada.", chat.messages.last().text)
        assertEquals(emptySet(), next.chatsToOpen())
        val later = restored.withOwnGroupAgain(group, now + 5 * 60_000).smallGroups.getValue(group).shared
        assertTrue(meta.shared.key.number > 1_000_000 && later.key.number > meta.shared.key.number && later.rosterNumber > meta.shared.rosterNumber)
    }

    /** What another restore can go on with. The numbers are for whoever plans the size of the list. */
    @Test
    fun manyChatsFitWithEverythingTheyNeed() {
        fun entry(n: Int, whole: Boolean) = RecoveryContactEntry(hexId(n), hexId(n + 100_000), "Contact number $n", letterbox = hexId(n + 200_000),
            goesOn = if (whole) GoesOn(hexId(n + 300_000), lockedFor(n), servers, hexId(n + 400_000)) else null)
        val each = DirectoryPage.sizeOf(entry(1, true))
        fun fit(count: Int) = RecoveryBackupCrypto.splitDirectory(RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = (1..count).map { entry(it, true) }, writer = "w"))
        fun allWhole(count: Int) = fit(count).flatMap { it.contacts }.let { all -> all.size == count && all.all { it.goesOn != null && it.letterbox.isNotEmpty() } }
        val most = (1..100).map { it * 50 }.takeWhile(::allWhole).last()
        for ((chats, size) in listOf(200 to 32, 500 to 64, 1_000 to 128, 2_000 to 256)) assertEquals(size * 1024 - 28, RecoveryBackupCrypto.furtherBucket(fit(chats)), "$chats chats")
        val onOne = (1..100).map { it * 10 }.takeWhile { fit(it).size == 1 }.lastOrNull() ?: 0
        println("DIRECTORY one chat: $each bytes, of these ${each - DirectoryPage.sizeOf(entry(1, false))} to go on; one page up to $onOne chats, everything of up to $most")
        assertTrue(each in 300..420, "$each bytes")
        assertTrue(most >= 2_000, "only $most chats")
        val full = fit(5_000).flatMap { it.contacts }
        assertTrue(full.size == 5_000 && full.all { it.title.isNotEmpty() } && full.any { it.goesOn != null }, "names come before that")
    }

    @Test
    fun rosterNumberSurvivesContactListAndDefaultsToZero() {
        val withNumber = RecoveryContactEntry(group, "", "Trip", isGroup = true, maker = me, goesOn = GoesOn(members = listOf(GoesOn.memberMark(ada)), rosterNumber = 42L))
        val back = DirectoryPage.read(DirectoryPage.write(ByteArray(0), emptyList(), listOf(withNumber))).third.single()
        assertEquals(42L, back.goesOn?.rosterNumber)

        val withoutNumber = RecoveryContactEntry(group, "", "Trip", isGroup = true, maker = me, goesOn = GoesOn(members = listOf(GoesOn.memberMark(ada))))
        val raw = DirectoryPage.write(ByteArray(0), emptyList(), listOf(withoutNumber))
        // Strip the trailing 0-byte rosterNumber varint from the contact blob (and decrement blob length & update nothing else).
        val stripped = raw.copyOf(raw.size - 1)
        // Layout: [format=1][head len=0][hubs=0][spaces=0][contacts=1][contact blob len][contact...]
        stripped[5] = (stripped[5].toInt() - 1).toByte()
        assertEquals(0L, DirectoryPage.read(stripped).third.single().goesOn?.rosterNumber)
    }

    @Test
    fun ownGroupMarksRestoredMembersAsAgain() {
        val entry = RecoveryContactEntry(group, "", "Trip", isGroup = true, memberNames = listOf("Me", "Ada"), maker = me, goesOn = GoesOn(members = listOf(GoesOn.memberMark(ada)), rosterNumber = 7L))
        val payload = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = listOf(entry, RecoveryContactEntry(old, ada, "Ada")), writer = "")
        val restored = PersistedBetaBundle(appState = HaydnAppState(isOnboarded = true, meAccountIdHex = me, meName = "Me")).withDirectory(payload, late = false, nowMs = now)
        val next = restored.withOwnGroupAgain(group, now)
        val meta = next.smallGroups.getValue(group)
        assertEquals(setOf(ada), meta.shared.again)
        assertEquals(7L, meta.shared.savedListNumber)
        val withSlot = meta.copy(shared = meta.shared.copy(slots = mapOf(ada to "aa".repeat(32)), boxes = listOf(KnownBox(GroupBox("https://a.example", "bb".repeat(32), "cc".repeat(32))))))
        assertEquals(true, withSlot.keysFor(ada)?.again)
        val addedAnew = withSlot.copy(shared = withSlot.shared.copy(again = withSlot.shared.again - ada))
        assertNull(addedAnew.keysFor(ada)?.again)
        assertFalse(ada in withSlot.shared.withoutSlot(ada).again)
        assertFalse(ada in withSlot.shared.withKeysOnlyOf(emptySet(), now).again)
    }

    @Test
    fun oneDeadOrFailingServerDoesNotStopOtherChatsFromRenewing() = kotlinx.coroutines.test.runTest {
        val dead = "https://dead.example"
        val live = "https://live.example"
        val renewed = mutableListOf<String>()
        renewEach(mapOf("a" to listOf(dead), "b" to listOf(live)), isDown = { it == dead }) { renewed += it }
        assertEquals(listOf("b"), renewed)

        renewed.clear()
        renewEach(mapOf("a" to listOf(live), "b" to listOf(live)), isDown = { false }) { chat ->
            if (chat == "a") throw java.io.IOException("timeout")
            renewed += chat
        }
        assertEquals(listOf("b"), renewed)
    }
}
