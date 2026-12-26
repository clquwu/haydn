package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val A = "https://a.example"
private const val B = "https://b.example"

class DirectorySyncTest {
    private val key = ByteArray(32) { 5 }
    private val account = "aa".repeat(32)

    /** With the rules of the real one. */
    private class FakeServer : SlotServer {
        val slots = mutableMapOf<String, Pair<Long, ByteArray>>()
        var up = true
        var takesMore = Int.MAX_VALUE

        val asked = mutableListOf<String>()
        var delayMs = 0L
        override suspend fun get(slotId: String): Pair<Long, ByteArray>? {
            asked += slotId
            delay(delayMs)
            return if (up) slots[slotId] else throw IOException("down")
        }
        override suspend fun put(slotId: String, revision: Long, sealed: ByteArray) {
            if (!up || takesMore <= 0) throw IOException("down")
            // The message backup's list has the eighth.
            if (sealed.size > 32 * 1024 || (slotId !in slots && slots.size == 7)) throw IOException("400")
            if (revision <= (slots[slotId]?.first ?: 0L)) throw IllegalStateException("409")
            takesMore--
            slots[slotId] = revision to sealed
        }
        override suspend fun delete(slotId: String) {
            if (!up || takesMore <= 0) throw IOException("down")
            takesMore--
            slots -= slotId
        }
    }

    private val servers = mapOf(A to FakeServer(), B to FakeServer())
    private val a = servers.getValue(A)
    private val b = servers.getValue(B)

    private inner class Phone(vararg urls: String) : DirectoryPhone {
        override var bundle = PersistedBetaBundle(appState = HaydnAppState(meAccountIdHex = account, isOnboarded = true, relayUrls = urls.toList()))
        val memory = BackupMemory()
        override fun commitBundle(next: PersistedBetaBundle) { bundle = next }
        override fun slots(address: String) = servers.getValue(address)
        override fun adopt(stored: StoredDirectory) = adopt(stored, late = true)
        private fun adopt(stored: StoredDirectory, late: Boolean) { stored.payload?.let { commitBundle(bundle.withDirectory(it, late, it.updatedAtMs)) } }
        fun restore() = read().let { adopt(it, late = false); commitBundle(bundle.withDirectoryChecked(it)) }
        fun sync(force: Boolean = true) = runBlocking { DirectorySync(this@Phone, key, memory).run(force) }
        fun read() = runBlocking { DirectorySync(this@Phone, key, memory).read() }
        fun knows(chats: List<BetaConversation>) = commitBundle(bundle.copy(appState = bundle.appState.copy(conversations = chats)))
    }

    private fun chat(n: Int, name: String = "Ada", at: Long = n.toLong()) = BetaConversation(
        id = n.toString().padStart(64, '0'), coppiceGroupIdHex = "c", title = "$name $n", peerAccountIdHex = "bb".repeat(32),
        messages = listOf(BetaMessage("m$n", fromMe = false, senderName = null, text = "Hi", createdAtMs = at, timeLabel = "")),
    )

    @Test
    fun manyGroupsFromOneContactDoNotPushOutPrivateChats() {
        val private = (1..40).map { chat(it) } + chat(41).copy(isReadOnlyArchive = true)
        val groups = (100..400).map { chat(it).copy(isGroup = true, peerAccountIdHex = "", memberNames = List(8) { "Somebody with a long name" }, messages = emptyList()) }
        val phone = Phone(A)
        phone.knows(groups + private)
        phone.sync()
        assertTrue(phone.bundle.appState.chatsNotInBackup > 0)
        assertTrue(names(phone).containsAll(private.map { it.title }))

        fun owned(count: Int, messages: List<BetaMessage>) = groups.take(count).let { some ->
            PersistedBetaBundle(
                smallGroups = some.associate { it.id to SmallGroupMeta(it.id, it.title, "mallory", emptyList()) },
                appState = HaydnAppState(conversations = some.map { it.copy(messages = messages) }),
            ).hasEnoughGroupsFrom("mallory")
        }
        assertFalse(owned(19, emptyList()))
        assertTrue(owned(20, emptyList()))
        assertFalse(owned(50, listOf(BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = ""))))
    }

    @Test
    fun aListThatNoServerTakesIsNotCalledSaved() {
        val phone = Phone(A, B)
        phone.knows(listOf(chat(1)))
        phone.sync(force = false)
        assertFalse(phone.bundle.appState.contactListNotSaved)
        a.takesMore = 0
        b.takesMore = 0
        phone.knows(listOf(chat(1), chat(2)))
        assertFailsWith<IOException> { phone.sync(force = false) }
        assertTrue(phone.bundle.appState.contactListNotSaved)
        // It isn't asked again right away, and that doesn't make it true.
        runCatching { phone.sync(force = false) }
        assertTrue(phone.bundle.appState.contactListNotSaved)
        b.takesMore = 100
        phone.sync()
        assertFalse(phone.bundle.appState.contactListNotSaved, "one server is enough")
    }

    @Test
    fun moreThan32SpacesAreRestored() {
        fun spaces(count: Int) = List(count) { RecoverySpaceEntry("sp-${it.toString().padStart(32, '0')}", "https://hub${it % 3}.example.org") }
        val phone = Phone(A)
        phone.commitBundle(phone.bundle.copy(pendingSpaceRestores = spaces(60)))
        phone.sync()
        assertEquals(spaces(60), phone.read().payload?.spaces)
        assertEquals(0, phone.bundle.appState.spacesNotInBackup)
        phone.commitBundle(phone.bundle.copy(pendingSpaceRestores = spaces(500)))
        phone.sync()
        assertEquals(500, phone.bundle.appState.spacesNotInBackup + phone.read().payload!!.spaces.size, "the user hears about the others")

        // One more or less that isn't in the list either way.
        for (count in listOf(501, 500)) {
            phone.commitBundle(phone.bundle.copy(pendingSpaceRestores = spaces(count)))
            phone.sync(force = false)
            assertEquals(count, phone.bundle.appState.spacesNotInBackup + phone.read().payload!!.spaces.size)
        }
    }

    @Test
    fun aSpaceThatWasRemovedFromThePhoneStaysGone() {
        fun space(id: String, hub: String, vararg backups: String) =
            BetaSpace(SpaceManifestInfo(id, id, activeHubs = listOf(hub, *backups)), activeHubUrl = hub, agreedHubs = listOf(hub, *backups))
        val phone = Phone(A)
        val spaces = listOf(space("gone", "https://dead.example", "https://shared.example"), space("kept", "https://shared.example"))
        phone.commitBundle(
            phone.bundle.copy(
                appState = phone.bundle.appState.copy(spaces = spaces, activeSpaceId = "gone"),
                pendingSpaceRestores = listOf(RecoverySpaceEntry("gone", "https://dead.example")),
                knownSpaceHubs = listOf("https://earlier.example"),
            ).rememberingSpaceHubs(),
        )
        phone.sync()
        assertEquals(listOf("gone", "kept"), phone.read().payload?.spaces?.map { it.spaceId })

        val saved = Json.encodeToString(phone.bundle.withoutSpace("gone"))
        assertFalse("dead.example" in saved, "nothing is left that the phone could ask")
        phone.commitBundle(Json.decodeFromString(saved))
        assertEquals("kept", phone.bundle.appState.activeSpaceId)
        phone.sync(force = false)
        val restored = checkNotNull(phone.read().payload)
        assertEquals(listOf("kept"), restored.spaces.map { it.spaceId })
        assertEquals(setOf("https://earlier.example", "https://shared.example"), restored.knownSpaceHubs.toSet())
    }

    @Test
    fun aRestoredSpaceThatStillWaitsCanBeRemoved() {
        val dead = RecoverySpaceEntry("dead", "https://dead.example")
        val alone = RecoverySpaceEntry("alone", "https://alone.example")
        val other = RecoverySpaceEntry("other", "https://dead.example")
        val restored = PersistedBetaBundle(
            pendingSpaceRestores = listOf(dead, alone, other), knownSpaceHubs = listOf("https://dead.example", "https://alone.example"),
        )
        val left = restored.withoutSpace("alone").withoutSpace("dead")
        assertEquals(listOf(other), left.pendingSpaceRestores)
        assertEquals(listOf("https://dead.example"), left.knownSpaceHubs, "another Space still waits for this one")
        val answer = BetaSpace(SpaceManifestInfo("dead", "Club"), activeHubUrl = "https://dead.example")
        assertEquals(left, left.withReopened(dead, answer), "an answer that comes late doesn't bring it back")
    }

    @Test
    fun aRestoredSpaceOpensWithoutLeavingTheOneOnTheScreen() {
        fun space(id: String) = BetaSpace(SpaceManifestInfo(id, id), activeHubUrl = "https://hub.example", activeChannelId = "c-$id")
        val entries = listOf("a", "b", "gone").map { RecoverySpaceEntry(it, "https://hub.example") }
        val first = PersistedBetaBundle(pendingSpaceRestores = entries).withReopened(entries[0], space("a"))
        assertEquals("a" to "c-a", first.appState.activeSpaceId to first.appState.activeSpaceChannelId)
        val all = first.withReopened(entries[1], space("b")).withReopened(entries[2], null)
        assertEquals("a" to "c-a", all.appState.activeSpaceId to all.appState.activeSpaceChannelId)
        assertEquals(listOf("a", "b"), all.appState.spaces.map { it.id })
        assertEquals(emptyList(), all.pendingSpaceRestores)
    }

    @Test
    fun aHubThatStaysSilentIsAskedLessAndLess() {
        val hub = "https://dead.example"
        val pauses = RestorePauses()
        var now = 1_000_000L
        fun minutesUntilNextTry(offline: Boolean = false): Int {
            pauses.failed(hub, now, offline)
            return generateSequence(1) { it + 1 }.first { pauses.isOver(hub, now + it * 60_000L) }.also { now += it * 60_000L }
        }
        assertTrue(pauses.isOver(hub, now))
        assertEquals(listOf(1, 2, 4), List(3) { minutesUntilNextTry() })
        assertEquals(4, minutesUntilNextTry(offline = true), "without a connection the hub isn't to blame")
        assertEquals(listOf(8, 16, 32, 60, 60), List(5) { minutesUntilNextTry() })
        pauses.failed(hub, now, offline = false)
        assertTrue(pauses.isOver("https://other.example", now))
        pauses.end(hub)
        assertTrue(pauses.isOver(hub, now), "the user asked for it")
    }

    /** Its first message lets a group into a full list. Which chats are in it decides, not every message. */
    @Test
    fun aGroupThatIsUsedNowGetsIntoAFullList() {
        val groups = (100..500).map { chat(it).copy(isGroup = true, peerAccountIdHex = "", memberNames = List(8) { "Somebody with a long name" }, messages = emptyList()) }
        val phone = Phone(A)
        phone.knows(groups)
        phone.sync(force = false)
        val leftOut = groups.first { it.title !in names(phone) }
        fun write(id: String, n: Int) = phone.knows(phone.bundle.appState.conversations.map {
            if (it.id == id) it.copy(messages = it.messages + chat(n).messages) else it
        })
        write(leftOut.id, 1)
        assertTrue(phone.sync(force = false))
        assertTrue(leftOut.title in names(phone))
        write(leftOut.id, 2)
        assertFalse(phone.sync(force = false), "nothing else moved")
    }

    /** The app was closed after the account was there and before anything was restored. */
    @Test
    fun aRestoreThatWasCutOffDoesNotEraseWhatAServerThatWasDownHas() {
        val old = Phone(A, B)
        old.knows(listOf(chat(1)))
        old.sync()
        b.up = false
        old.knows(listOf(chat(1), chat(2)))
        old.sync()

        val new = Phone(A, B)
        new.commitBundle(new.bundle.withNothingRestoredYet())
        a.up = false
        b.up = true
        new.sync()
        new.knows(new.bundle.appState.conversations + chat(3))
        new.sync()
        a.up = true
        new.memory.directoryRetryAtMs.clear()
        new.sync()
        assertEquals(setOf("Ada 1", "Ada 2", "Ada 3"), names(new))
    }

    /** The backup was turned on again while A was away. Then the app was closed before anything was restored. */
    @Test
    fun theNewestListSaysWhetherTheBackupIsOn() {
        val old = Phone(A, B)
        fun turn(on: Boolean) = old.commitBundle(old.bundle.copy(appState = old.bundle.appState.copy(messageBackupEnabled = on)))
        turn(on = false)
        old.sync()
        a.up = false
        turn(on = true)
        Thread.sleep(2)
        old.sync()
        for (firstUp in listOf(listOf(a, b), listOf(a), listOf(b))) {
            servers.values.forEach { it.up = it in firstUp }
            val new = Phone(A, B)
            new.commitBundle(new.bundle.withNothingRestoredYet())
            new.sync()
            servers.values.forEach { it.up = true }
            new.memory.directoryRetryAtMs.clear()
            new.sync()
            assertTrue(new.bundle.appState.messageBackupEnabled)
        }
    }

    @Test
    fun longAddressesLeaveRoomForTheContacts() {
        fun long(n: Int) = "https://" + "$n".padStart(60, 'a') + ".${"b".repeat(60)}.${"c".repeat(60)}.example"
        val phone = Phone(A, *Array(80) { long(it) })
        phone.commitBundle(
            phone.bundle.copy(
                knownSpaceHubs = List(40) { long(100 + it) },
                pendingSpaceRestores = List(80) { RecoverySpaceEntry("sp-$it", long(200 + it)) },
            ),
        )
        phone.knows(listOf(chat(1)))
        phone.sync()
        val stored = checkNotNull(phone.read().payload)
        assertEquals(listOf("Ada 1"), stored.contacts.map { it.title })
        assertTrue(A in stored.relayUrls && long(139) in stored.knownSpaceHubs, "the first servers and the newest hubs")
    }

    @Test
    fun whatIsNotInTheListDoesNotCostAnything() {
        val phone = Phone(A)
        phone.knows((1..50).map { chat(it) })
        phone.sync(force = false)
        val made = phone.memory.directoryHash
        phone.commitBundle(phone.bundle.copy(appState = phone.bundle.appState.copy(lastSyncLabel = "Synced")))
        assertFalse(phone.sync(force = false))
        assertTrue(made != null && made === phone.memory.directoryHash)
        phone.knows(listOf(chat(1)))
        assertTrue(phone.sync(force = false))
    }

    private fun names(phone: Phone) = phone.read().payload?.contacts.orEmpty().map { it.title }.toSet()

    /** The order changes too, so contacts move from one page to another. */
    @Test
    fun anUploadThatIsCutOffLeavesTheOldList() {
        val first = (1..400).map { chat(it) }
        val second = (1..410).map { chat(it, "Bob", at = 1_000L - it) }
        val phone = Phone(A)
        phone.knows(first)
        phone.sync()
        assertEquals(first.map { it.title }.toSet(), names(phone))
        val pages = a.slots.size
        assertTrue(pages > 2, "long enough to need several pages")
        for (after in 0 until pages) {
            a.takesMore = after
            phone.knows(second)
            assertFailsWith<IOException> { phone.sync() }
            assertEquals(first.map { it.title }.toSet(), names(phone), "cut off after $after pages")
        }
        a.takesMore = Int.MAX_VALUE
        phone.sync()
        assertEquals(second.map { it.title }.toSet(), names(phone))
        phone.knows(first)
        phone.sync()
        assertEquals(first.map { it.title }.toSet(), names(phone), "and back in the other set")
    }

    @Test
    fun theLongestListFitsNextToTheOldOne() {
        val phone = Phone(A)
        phone.knows((1..2_000).map { chat(it) })
        repeat(3) { phone.sync() }
        assertEquals(7, a.slots.size)
        assertTrue(phone.bundle.appState.chatsNotInBackup > 0)
        assertEquals(2_000 - phone.bundle.appState.chatsNotInBackup, names(phone).size)
    }

    @Test
    fun aServerThatWasAwayGetsTheListLater() {
        val phone = Phone(A, B)
        phone.knows(listOf(chat(1)))
        b.up = false
        assertTrue(phone.sync(force = false))
        b.up = true
        assertFalse(phone.sync(force = false), "it is left alone for a minute")
        phone.memory.directoryRetryAtMs.clear()
        assertTrue(phone.sync(force = false))
        a.up = false
        assertEquals(setOf("Ada 1"), names(phone))
        a.up = true
        phone.knows(listOf(chat(1, at = 99)))
        assertFalse(phone.sync(force = false), "only the time of its oldest message is new")
    }

    @Test
    fun serversThatDoNotAnswerAreNotWaitedForOneAfterTheOther() = runTest {
        val phone = Phone(A, B)
        phone.knows(listOf(chat(1)))
        servers.values.forEach { it.delayMs = 10_000 }
        assertTrue(DirectorySync(phone, key, phone.memory).run(force = false))
        assertEquals(10_000, currentTime)
    }

    @Test
    fun noServerIsAFailure() {
        val phone = Phone(A, B)
        phone.knows(listOf(chat(1)))
        a.up = false
        b.up = false
        assertFailsWith<IOException> { phone.sync() }
    }

    /** B was away during the restore and has a newer list than A. */
    @Test
    fun aNewerListIsMergedBeforeItIsReplaced() {
        val old = Phone(A, B)
        old.knows(listOf(chat(1)))
        old.sync()
        a.up = false
        old.knows(listOf(chat(1), chat(2)))
        old.sync()

        a.up = true
        b.up = false
        val new = Phone(A, B)
        new.restore()
        new.knows(new.bundle.appState.conversations + chat(3))
        new.sync()
        b.up = true
        new.memory.directoryRetryAtMs.clear()
        new.sync(force = false)
        // A has a list without the chat that was only on B.
        new.sync(force = false)
        for (server in listOf(a, b)) {
            servers.values.forEach { it.up = it === server }
            assertEquals(setOf("Ada 1", "Ada 2", "Ada 3"), names(new))
        }
    }

    /** The second phone never saw what the first one put on B, and is lost before it could. */
    @Test
    fun listsThatWentTheirOwnWayAreBothRestored() {
        for (order in listOf(arrayOf(A, B), arrayOf(B, A))) for (changes in 1..3) {
            servers.values.forEach { it.slots.clear(); it.up = true }
            val first = Phone(*order)
            first.knows(listOf(chat(1)))
            first.sync()
            a.up = false
            first.knows(listOf(chat(1), chat(2)))
            first.sync()

            a.up = true
            b.up = false
            val second = Phone(*order)
            second.restore()
            for (n in 1..changes) {
                second.knows(second.bundle.appState.conversations + chat(2 + n))
                second.sync()
            }

            b.up = true
            val third = Phone(*order)
            third.restore()
            third.sync(force = false)
            third.sync(force = false)
            for (server in listOf(a, b)) {
                servers.values.forEach { it.up = it === server }
                assertEquals((1..2 + changes).map { "Ada $it" }.toSet(), names(Phone(*order)), "$changes")
            }
        }
    }

    /** What a phone removed stays away if the other list is only an older one of the same phone. */
    @Test
    fun anOlderListOnAnotherServerIsNotMixedIn() {
        val old = Phone(A, B)
        old.knows(listOf(chat(1), chat(2)))
        old.sync()
        b.up = false
        old.knows(listOf(chat(1)))
        old.sync()
        for (bAnswers in listOf(true, false)) {
            b.up = bAnswers
            val new = Phone(A, B)
            new.restore()
            b.up = true
            new.sync()
            assertEquals(setOf("Ada 1"), names(new))
        }
    }

    @Test
    fun twoPhonesInUseKeepWhatTheOtherOneAdded() {
        val one = Phone(A, B)
        one.knows(listOf(chat(1)))
        one.sync()
        val two = Phone(A, B)
        two.restore()
        two.sync()
        fun Phone.adds(n: Int) { knows(bundle.appState.conversations + chat(n)); sync(force = false) }
        one.adds(2)
        two.adds(3)
        one.adds(4)
        // Each of them only reaches one server.
        b.up = false
        two.adds(5)
        b.up = true
        a.up = false
        one.adds(6)
        a.up = true
        val restored = Phone(A, B)
        restored.restore()
        restored.sync(force = false)
        assertEquals((1..6).map { "Ada $it" }.toSet(), restored.bundle.appState.conversations.map { it.title }.toSet())
        assertEquals((1..6).map { "Ada $it" }.toSet(), names(restored))
    }

    @Test
    fun aSpaceThatWasRemovedHereDoesNotComeBackFromAnotherPhone() {
        fun space(id: String) = RecoverySpaceEntry(id, "https://hub.example")
        val one = Phone(A)
        one.commitBundle(one.bundle.copy(pendingSpaceRestores = listOf(space("gone"), space("kept"))))
        one.sync()
        val two = Phone(A)
        two.restore()
        one.commitBundle(one.bundle.withoutSpace("gone"))
        one.sync()
        two.commitBundle(two.bundle.copy(pendingSpaceRestores = two.bundle.pendingSpaceRestores + space("new")))
        two.sync()
        one.knows(listOf(chat(1)))
        one.sync(force = false)
        assertEquals(setOf("kept", "new"), one.bundle.pendingSpaceRestores.map { it.spaceId }.toSet())
        assertEquals(setOf("kept", "new"), one.read().payload!!.spaces.map { it.spaceId }.toSet())
    }

    /** B only has the first page of an old list, and further ones of a much newer list that never got its first page. */
    @Test
    fun anUploadThatWasCutOffLongAgoDoesNotHoldUpTheNextPhone() {
        val chats = (1..400).map { chat(it) }
        val old = Phone(A, B)
        old.knows(chats)
        old.sync()
        b.up = false
        old.knows(chats.take(399))
        old.sync()
        old.commitBundle(old.bundle.copy(directoryRevision = 510))
        old.knows(chats + chat(500))
        b.up = true
        b.takesMore = 2
        old.memory.directoryRetryAtMs.clear()
        old.sync(force = false)
        assertTrue(b.slots.values.any { it.first > 510 })
        b.takesMore = Int.MAX_VALUE

        a.up = false
        val new = Phone(A, B)
        new.restore()
        new.knows(new.bundle.appState.conversations + chat(401))
        var tries = 1
        while (runCatching { new.sync() }.isFailure) assertTrue(++tries <= 4, "it counts up one by one")
        assertEquals((1..401).map { "Ada $it" }.toSet(), names(new))
    }

    /** B was away during the restore. Its list is newer or older than the one from A. */
    @Test
    fun newerNamesOfRestoredChatsWin() {
        for (newerOnB in listOf(true, false)) {
            servers.values.forEach { it.slots.clear(); it.up = true }
            val group = chat(2).copy(isGroup = true, peerAccountIdHex = "", memberNames = listOf("Me", "Bob"))
            fun write(on: String, at: Long, contact: BetaConversation, members: BetaConversation) = Phone(on).also {
                it.knows(listOf(contact, members))
                it.sync()
                // The time in the list is that of the phone, so it is written again with another one.
                val first = it.read().payload!!.copy(updatedAtMs = at, pages = 1)
                val slot = RecoveryBackupCrypto.directoryPageSlotId(key, 0, first.pageSet)
                // B's has the higher number either way, because each phone goes on counting by itself.
                val list = first.copy(revision = if (on == A) 1 else 5)
                servers.getValue(on).slots[slot] = list.revision to RecoveryBackupCrypto.sealDirectory(key, account, slot, list)
            }
            val (before, after) = chat(1, "Ada") to chat(1, "Countess")
            val renamed = group.copy(memberNames = listOf("Me", "Robert"))
            write(A, at = if (newerOnB) 1_000 else 2_000, if (newerOnB) before else after, if (newerOnB) group else renamed)
            write(B, at = if (newerOnB) 2_000 else 1_000, if (newerOnB) after else before, if (newerOnB) renamed else group)

            b.up = false
            val new = Phone(A, B)
            new.commitBundle(new.bundle.withNothingRestoredYet())
            new.restore()
            // This one goes on here, so only its contact can change the name.
            new.knows(new.bundle.appState.conversations + chat(5, "Eve"))
            new.sync()
            b.up = true
            new.memory.directoryRetryAtMs.clear()
            repeat(2) { new.sync(force = false) }
            for (server in listOf(a, b)) {
                servers.values.forEach { it.up = it === server }
                val contacts = Phone(A, B).read().payload!!.contacts.associateBy { it.conversationId }
                assertEquals(listOf("Countess 1", "Eve 5"), listOf(1, 5).map { contacts.getValue(chat(it).id).title }, "$newerOnB")
                assertEquals(listOf("Me", "Robert"), contacts.getValue(group.id).memberNames, "$newerOnB")
            }
        }
        // A chat that goes on here keeps the name it has.
        val live = listOf(chat(1, "Now"))
        assertEquals(live, live.withRestoredContacts(listOf(RecoveryContactEntry(chat(1).id, "bb", "Then")), newNames = true))
    }

    @Test
    fun aNewUsernameKeyIsOnlyPublishedOnceAServerHasIt() = runBlocking {
        val phone = Phone(A, B)
        phone.commitBundle(phone.bundle.copy(sealedIntroPrivHex = "11".repeat(32), sealedIntroPubHex = "22".repeat(32), usernameKeyNotInBackup = true))
        suspend fun require() = requireKeyInBackup({ phone.bundle }) { DirectorySync(phone, key, phone.memory).run(force = false) }
        servers.values.forEach { it.up = false }
        repeat(2) { assertFailsWith<IOException> { require() } }
        b.up = true
        phone.memory.directoryRetryAtMs.clear()
        require()
        a.up = false
        assertEquals("11".repeat(32), phone.read().payload?.usernameKeyPrivHex)
        b.up = false
        require()
    }

    /** The phone had these chats before, and its user removed one. */
    @Test
    fun theOwnOlderListDoesNotBringBackARemovedChat() {
        val phone = Phone(A, B)
        phone.knows(listOf(chat(1), chat(2)))
        phone.sync()
        b.up = false
        phone.knows(listOf(chat(1)))
        phone.sync()
        b.up = true
        // As after an update from an app that didn't note which server has what.
        phone.commitBundle(phone.bundle.copy(directoryOn = emptyMap()))
        phone.sync()
        assertEquals(1, phone.bundle.appState.conversations.size)
        assertEquals(setOf("Ada 1"), names(phone))
    }

    /** Six pages of 16 KiB, and one of them from the list before. */
    @Test
    fun aListFromAnOlderAppIsStillRead() {
        fun store(page: Int, revision: Long, vararg names: String) {
            val slot = RecoveryBackupCrypto.directoryPageSlotId(key, page)
            val payload = RecoveryDirectoryPayload(revision = revision, updatedAtMs = revision, pages = 6,
                contacts = names.map { RecoveryContactEntry(it, "bb", it) })
            a.slots[slot] = revision to RecoveryBackupCrypto.sealDirectory(key, account, slot, payload)
        }
        store(0, 7, "zero")
        for (page in 1..5) store(page, if (page == 3) 6 else 7, "page $page", "zero")
        val stored = Phone(A).read()
        assertFalse(stored.incomplete)
        assertEquals(setOf("zero", "page 1", "page 2", "page 3", "page 4", "page 5"), stored.payload!!.contacts.map { it.title }.toSet())
    }

    /** With the message backup, six old pages leave one slot, and the new list needs three. */
    @Test
    fun theFirstUploadAfterAnOldAppFindsRoomAndNeverLosesAnything() {
        val chats = (1..330).map { chat(it) }
        val all = chats.map { it.title }.toSet()
        fun oldList(pages: Int) {
            a.slots.clear()
            a.takesMore = Int.MAX_VALUE
            for ((page, some) in chats.chunked(55).withIndex()) {
                val slot = RecoveryBackupCrypto.directoryPageSlotId(key, page)
                val payload = RecoveryDirectoryPayload(revision = 7, updatedAtMs = 7, pages = pages,
                    contacts = some.map { RecoveryContactEntry(it.id, it.peerAccountIdHex, it.title) })
                a.slots[slot] = 7L to RecoveryBackupCrypto.sealDirectory(key, account, slot, payload)
            }
        }
        var steps = 0
        while (true) {
            oldList(pages = 6)
            val phone = Phone(A)
            phone.commitBundle(phone.bundle.copy(directoryRevision = 7, directoryOn = mapOf(A to "from the old app")))
            phone.knows(chats)
            assertEquals(all, names(phone))
            a.takesMore = steps
            val done = runCatching { phone.sync() }.isSuccess
            val stored = phone.read()
            assertEquals(all, stored.payload!!.contacts.map { it.title }.toSet(), "cut off after $steps steps")
            assertFalse(stored.incomplete || stored.lost)
            a.takesMore = Int.MAX_VALUE
            repeat(3) { phone.sync() }
            assertEquals(all, names(phone))
            if (done) break
            steps++
        }
        assertEquals(8, steps, "two pages moved, two deleted, four new ones")

        // The old list became shorter, but its old pages were never deleted.
        oldList(pages = 2)
        val phone = Phone(A)
        phone.knows(chats)
        phone.sync()
        assertEquals(all, names(phone))
    }

    @Test
    fun aListWithALostPageIsNotReplacedAtOnce() {
        val chats = (1..400).map { chat(it) }
        val all = chats.map { it.title }.toSet()
        val old = Phone(A, B)
        old.knows(chats)
        old.sync()
        val head = RecoveryBackupCrypto.directoryPageSlotId(key, 0)
        val page = RecoveryBackupCrypto.directoryPageSlotId(key, 1)
        val before = servers.values.map { it.slots.toMap() }
        fun restored(): Phone {
            servers.values.forEachIndexed { n, server -> server.slots.clear(); server.slots += before[n] - page }
            return Phone(A, B).also { new ->
                new.restore()
                assertTrue(new.bundle.appState.conversations.size in 1..<400)
                new.knows(new.bundle.appState.conversations + chat(401))
                assertFailsWith<IOException> { new.sync(force = false) }
                assertEquals(before[0][head], a.slots[head], "the server may still be repaired")
                new.memory.directoryRetryAtMs.clear()
            }
        }
        val repaired = restored()
        a.slots[page] = before[0].getValue(page)
        repaired.sync(force = false)
        assertEquals(all + "Ada 401", names(repaired))

        // Another server still has that page of the list before.
        val older = Phone(B)
        val mixed = restored()
        b.slots.clear()
        older.knows((1..350).map { chat(it) })
        older.sync()
        b.slots -= head
        assertTrue(page in b.slots)
        assertTrue(mixed.read().lost, "part of an older list doesn't make it whole")

        val waited = restored()
        waited.commitBundle(waited.bundle.copy(directoryLostSinceMs = PlatformCrypto.nowEpochMillis() - 25 * 3_600_000L))
        assertTrue(waited.sync(force = false), "new contacts don't wait for ever")
        assertTrue("Ada 401" in names(waited))
        assertTrue(restored().sync(force = true), "the user asked for it")
    }

    /** A lost a page, and nobody knows whether B has it. */
    @Test
    fun newContactsAreBackedUpWhileAPageCannotBeFound() {
        val chats = (1..400).map { chat(it) }
        val page = RecoveryBackupCrypto.directoryPageSlotId(key, 1)
        for (byHand in listOf(true, false)) {
            servers.values.forEach { it.slots.clear(); it.up = true }
            val old = Phone(A, B)
            old.knows(chats)
            old.sync()
            a.slots -= page
            b.up = false
            val new = Phone(A, B)
            new.restore()
            new.knows(new.bundle.appState.conversations + chat(401))
            if (!byHand) {
                assertFailsWith<IOException> { new.sync(force = false) }
                assertFalse("Ada 401" in names(new), "the server may still be repaired")
                new.memory.directoryRetryAtMs.clear()
                new.commitBundle(new.bundle.copy(directoryLostSinceMs = new.bundle.directoryLostSinceMs - 25 * 3_600_000L))
            }
            assertTrue(new.sync(force = byHand))
            assertTrue("Ada 401" in names(Phone(A)))

            b.up = true
            new.memory.directoryRetryAtMs.clear()
            repeat(2) { new.sync(force = false) }
            for (server in listOf(A, B)) assertEquals((1..401).map { "Ada $it" }.toSet(), names(Phone(server)), "$byHand")
        }
    }

    /** The list on A waits for a lost page. B is new and empty. */
    @Test
    fun anotherServerGetsTheNewContactsMeanwhile() {
        val old = Phone(A)
        old.knows((1..400).map { chat(it) })
        old.sync()
        val head = RecoveryBackupCrypto.directoryPageSlotId(key, 0)
        val before = a.slots.getValue(head)
        a.slots -= RecoveryBackupCrypto.directoryPageSlotId(key, 1)
        val new = Phone(A, B)
        new.restore()
        new.knows(new.bundle.appState.conversations + chat(401))
        assertTrue(new.sync(force = false))
        assertTrue("Ada 401" in names(Phone(B)))
        assertEquals(before, a.slots[head])
        assertTrue(new.bundle.directoryLostSinceMs > 0L, "the day goes on")
    }

    /** Two phones wrote at the same moment, and one of them never got to its first page. */
    @Test
    fun pagesOfTwoPhonesAreNotMixed() {
        fun pages(writer: String, revision: Long, name: String) = RecoveryBackupCrypto.splitDirectory(
            RecoveryDirectoryPayload(revision = revision, updatedAtMs = 7, writer = writer,
                contacts = (1..400).map { RecoveryContactEntry(chat(it).id, "bb".repeat(32), "$name $it", createdAtMs = it.toLong()) }),
        )
        fun store(page: Int, payload: RecoveryDirectoryPayload) {
            val slot = RecoveryBackupCrypto.directoryPageSlotId(key, page)
            a.slots[slot] = payload.revision to RecoveryBackupCrypto.sealDirectory(key, account, slot, payload,
                if (page == 0) RecoveryBackupCrypto.DIRECTORY_BUCKET_BYTES else RecoveryBackupCrypto.DIRECTORY_FURTHER_BUCKET_BYTES)
        }
        pages("one", 5, "Ada").forEachIndexed(::store)
        assertFalse(Phone(A).read().lost)
        store(1, pages("two", 6, "Bob")[1])
        assertTrue(Phone(A).read().lost)
    }

    @Test
    fun theNumberOfAListDoesNotDecideWhoFits() {
        fun fits(contacts: Int, title: Int, revision: Long) = RecoveryBackupCrypto.splitDirectory(
            RecoveryDirectoryPayload(revision = revision, updatedAtMs = 7, contacts = List(contacts) { RecoveryContactEntry("$it".padStart(64, '0'), "", "x".repeat(title), createdAtMs = 1) }),
            maxPages = 1,
        ).single().contacts.size
        // One of these lengths ends right at the edge of the page.
        for (title in 0..200) assertEquals(fits(100, title, 0), fits(100, title, 1_000_000_000), "$title")
    }

    @Test
    fun aServerThatWentBackToAnOlderListGetsTheNewOneAgain() {
        val phone = Phone(A)
        phone.knows(listOf(chat(1)))
        phone.sync()
        val backup = a.slots.toMap()
        phone.knows(listOf(chat(1), chat(2)))
        phone.sync()
        a.slots.clear()
        a.slots += backup
        phone.memory.directoryReadAtMs[A] = phone.memory.nowMs() - 25 * 3_600_000L
        assertTrue(phone.sync(force = false))
        assertEquals(setOf("Ada 1", "Ada 2"), names(phone))
        phone.memory.directoryReadAtMs.clear()
        assertFalse(phone.sync(force = false), "nothing is missing")

        a.takesMore = 0
        assertFailsWith<IOException>("an earlier upload doesn't count when the user asks for one") { phone.sync(force = true) }
    }

    /** An old app could have left a page number that a server made up. */
    @Test
    fun aRestoreLooksAgainAtAServerWhoseListDidNotOpen() {
        val old = Phone(A, B)
        old.knows(listOf(chat(1)))
        old.sync()
        b.up = false
        old.knows(listOf(chat(1), chat(2)))
        old.sync()
        b.up = true
        // The newer list arrives damaged once.
        val first = RecoveryBackupCrypto.directoryPageSlotId(key, 0)
        val whole = a.slots.getValue(first)
        a.slots[first] = whole.first to ByteArray(64)
        val new = Phone(A, B)
        new.restore()
        assertEquals(setOf("Ada 1"), new.bundle.appState.conversations.map { it.title }.toSet())
        assertEquals(setOf(A), new.bundle.directoryUnchecked.keys)
        new.sync()
        assertTrue(new.bundle.directoryUnchecked.containsKey(A) && a.slots[first]!!.second.size == 64, "nobody knows what was in it")
        a.slots[first] = whole
        repeat(2) { new.sync() }
        assertEquals(setOf("Ada 1", "Ada 2"), new.bundle.appState.conversations.map { it.title }.toSet())
        for (server in listOf(a, b)) {
            servers.values.forEach { it.up = it === server }
            assertEquals(setOf("Ada 1", "Ada 2"), names(new))
        }
    }

    @Test
    fun aListThatStaysDamagedIsReplacedAfterADay() {
        val old = Phone(A)
        old.knows(listOf(chat(1)))
        old.sync()
        val first = RecoveryBackupCrypto.directoryPageSlotId(key, 0)
        a.slots[first] = 50L to ByteArray(64)
        val new = Phone(A)
        new.restore()
        new.knows(listOf(chat(2)))
        assertFailsWith<IOException> { new.sync(force = false) }
        new.memory.directoryRetryAtMs.clear()
        new.commitBundle(new.bundle.copy(directoryDamagedSinceMs = new.bundle.directoryDamagedSinceMs.mapValues { it.value - 25 * 3_600_000L }))
        assertTrue(new.sync(force = false))
        assertEquals(setOf("Ada 2"), names(new))
    }

    /** B missed an upload, so the same list is in the other set there. */
    @Test
    fun aPageThatOneServerLostComesFromTheOther() {
        val phone = Phone(A, B)
        fun upload(name: String) { phone.knows((1..400).map { chat(it, name) }); phone.sync() }
        upload("Ada")
        b.up = false
        upload("Bob")
        b.up = true
        upload("Eve")
        a.slots -= RecoveryBackupCrypto.directoryPageSlotId(key, 1)
        val stored = Phone(A, B).read()
        assertFalse(stored.lost)
        assertEquals((1..400).map { "Eve $it" }.toSet(), stored.payload!!.contacts.map { it.title }.toSet())
    }

    @Test
    fun aLostPageIsNoticedInTheBackground() {
        val phone = Phone(A)
        val chats = (1..400).map { chat(it) }
        phone.knows(chats)
        phone.sync()
        // Which one is looked at depends on the day.
        a.slots.keys.retainAll(setOf(RecoveryBackupCrypto.directoryPageSlotId(key, 0)))
        assertFalse(phone.sync(force = false), "not every time")
        phone.memory.directoryReadAtMs.clear()
        assertTrue(phone.sync(force = false))
        assertEquals(chats.map { it.title }.toSet(), names(phone))

        // Only once a day, also when the app was closed in between.
        repeat(2) {
            a.asked.clear()
            phone.memory.directoryReadAtMs.clear()
            assertFalse(phone.sync(force = false))
            assertEquals(if (it == 0) 2 else 1, a.asked.size)
        }
    }

    @Test
    fun aListThatCannotBeOpenedIsReplacedWithoutUsingItsNumber() {
        val phone = Phone(A, B)
        a.slots[RecoveryBackupCrypto.directoryPageSlotId(key, 0)] = Long.MAX_VALUE - 1 to ByteArray(64)
        phone.knows(listOf(chat(1)))
        phone.sync()
        assertTrue(phone.bundle.directoryRevision < 100)
        assertEquals(setOf("Ada 1"), names(phone))
    }
}
