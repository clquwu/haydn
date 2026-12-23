package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.runBlocking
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

        override suspend fun get(slotId: String) = if (up) slots[slotId] else throw IOException("down")
        override suspend fun put(slotId: String, revision: Long, sealed: ByteArray) {
            if (!up || takesMore <= 0) throw IOException("down")
            // The message backup's list has the eighth.
            if (sealed.size > 32 * 1024 || (slotId !in slots && slots.size == 7)) throw IOException("400")
            if (revision <= (slots[slotId]?.first ?: 0L)) throw IllegalStateException("409")
            takesMore--
            slots[slotId] = revision to sealed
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
        override fun adopt(stored: StoredDirectory) = commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(conversations = bundle.appState.conversations.withRestoredContacts(stored.payload?.contacts.orEmpty())),
            ),
        )
        fun restore() = read().let { adopt(it); commitBundle(bundle.withDirectoryChecked(it)) }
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

    /** An old app could have left a page number that a server made up. */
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
