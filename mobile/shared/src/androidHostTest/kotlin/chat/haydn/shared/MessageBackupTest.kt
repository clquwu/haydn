package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val A = "https://a.example"
private const val B = "https://b.example"

class MessageBackupTest {
    private val key = ByteArray(32) { 5 }
    private val slot = "ab".repeat(32)

    private class FakeServer : BackupServer {
        var up = true
        var takesList = true
        var takesChunks = true
        /** Takes the next list, but the answer gets lost. */
        var loseAnswer = false
        var list: Pair<Long, ByteArray>? = null
        val chunks = linkedMapOf<String, ByteArray>()
        val broken = mutableSetOf<String>()
        var uploads = 0

        private fun check() { if (!up) throw IOException("down") }
        override suspend fun list() = check().let { list }
        override suspend fun putList(revision: Long, sealed: ByteArray): Boolean {
            check()
            if (!takesList) throw IOException("503")
            if (revision <= (list?.first ?: 0L)) return false
            list = revision to sealed
            if (loseAnswer) { loseAnswer = false; throw IOException("no answer") }
            return true
        }
        override suspend fun deleteList() { check(); list = null }
        override suspend fun chunk(id: String): ByteArray? {
            check()
            if (id in broken) throw IOException("503")
            return chunks[id]
        }
        override suspend fun putChunk(id: String, sealed: ByteArray) {
            check()
            if (!takesChunks) throw IOException("503")
            chunks[id] = sealed
            uploads++
        }
        override suspend fun deleteChunk(id: String) { check(); chunks.remove(id) }
    }

    private val servers = mapOf(A to FakeServer(), B to FakeServer())
    private val a = servers.getValue(A)
    private val b = servers.getValue(B)

    private inner class Phone(override var bundle: PersistedBetaBundle) : BackupPhone {
        val pages = mutableMapOf<String, List<BetaMessage>>()
        var memory = BackupMemory()
        override fun commitBundle(next: PersistedBetaBundle) { bundle = next }
        override fun server(address: String) = servers.getValue(address)
        override fun historyPage(conversationId: String, file: String) = pages[file].orEmpty()
        override fun loadedOlder(conversationId: String) = emptyList<BetaMessage>()
        override fun timeLabel(ms: Long) = "$ms"

        fun sync(now: Boolean = true): Int = runBlocking {
            val sync = ArchiveSync(this@Phone, key, slot, memory, now)
            sync.deleteOldBackups()
            if (bundle.appState.messageBackupEnabled) sync.run() else 0
        }

        fun use(vararg urls: String) = commitBundle(bundle.copy(appState = bundle.appState.copy(relayUrls = urls.toList())))
        fun write(vararg messages: BetaMessage) = commitBundle(
            bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { it.copy(messages = it.messages + messages) })),
        )
        fun listed() = bundle.archivedChunkRefs.ids()
    }

    private fun message(id: String, text: String = id, at: Long = id.hashCode().toLong().and(0xffff), mine: Boolean = false) =
        BetaMessage(eventIdHex = id, fromMe = mine, senderName = null, text = text, createdAtMs = at, timeLabel = "",
            delivery = if (mine) BetaDeliveryStatus.SENT_TO_RELAY else null)

    /** Fills a chunk almost on its own. */
    private fun big(id: String, at: Long) = message(id, text = id + "x".repeat(40_000), at = at)

    private fun phone(vararg urls: String) = Phone(
        PersistedBetaBundle(
            appState = HaydnAppState(
                meAccountIdHex = "aa".repeat(32), isOnboarded = true, relayUrls = urls.toList(), messageBackupEnabled = true,
                conversations = listOf(BetaConversation("c", "c", "Ada", "bb".repeat(32), isReadOnlyArchive = true)),
            ),
        ),
    )

    /** The messages a new phone gets from [server] alone. */
    private fun restorable(server: FakeServer): Set<String> {
        val (revision, sealed) = server.list ?: return emptySet()
        return RecoveryBackupCrypto.openArchiveManifest(key, "aa".repeat(32), slot, revision, sealed).chunks.flatMap { ref ->
            val chunk = requireNotNull(server.chunks[ref.objectIdHex]) { "The list names a chunk that isn't there" }
            RecoveryBackupCrypto.openArchiveChunk(key, "aa".repeat(32), ref.objectIdHex, ref.sha256Hex, chunk).messages.map { it.eventIdHex }
        }.toSet()
    }

    @Test
    fun everyServerCanRestoreEverythingOnItsOwn() {
        val phone = phone(A, B)
        phone.write(message("one"), message("two"))
        assertEquals(2, phone.sync())
        assertEquals(0, phone.sync(), "nothing new")
        assertEquals(setOf("one", "two"), restorable(a))
        assertEquals(setOf("one", "two"), restorable(b))
    }

    /** Its own backup is up to an hour old. Without another server, the messages come from this phone again. */
    @Test
    fun aServerThatWentBackToAnOlderStateGetsTheRestAgain() {
        for (urls in listOf(listOf(A, B), listOf(A))) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            val phone = phone(*urls.toTypedArray())
            phone.write(message("one"))
            phone.sync()
            val oldList = a.list
            val oldChunks = a.chunks.toMap()
            phone.write(big("two", 2), big("three", 3))
            phone.sync()

            a.list = oldList
            a.chunks.clear()
            a.chunks += oldChunks
            phone.memory = BackupMemory()
            repeat(3) { runCatching { phone.sync() } }
            assertEquals(setOf("one", "two", "three"), restorable(a).map { it.take(5).trimEnd('x') }.toSet(), "$urls")
        }
    }

    /** Otherwise the next number would be too big for every other server. */
    @Test
    fun aListThatCannotBeOpenedDoesNotStopTheOtherServers() {
        val phone = phone(A, B)
        a.list = Long.MAX_VALUE - 1 to ByteArray(64)
        phone.write(message("one"))
        repeat(2) { runCatching { phone.sync() } }
        assertEquals(setOf("one"), restorable(b))
        phone.write(message("two"))
        repeat(2) { runCatching { phone.sync() } }
        assertEquals(setOf("one", "two"), restorable(b))
        assertTrue(b.list!!.first < 100)
    }

    @Test
    fun aMessageThatWasHiddenLaterLeavesTheBackup() {
        val phone = phone(A, B)
        phone.write(
            message("one", at = 1), message("two", at = 2),
            message("three", at = 3).copy(replyToEventIdHex = "two", replyPreviewText = "two"),
        )
        phone.sync()
        phone.commitBundle(
            phone.bundle.copy(
                hiddenInBackup = mapOf("two" to 2L),
                appState = phone.bundle.appState.copy(conversations = phone.bundle.appState.conversations.map { chat ->
                    chat.copy(messages = chat.messages.map { if (it.eventIdHex == "two") it.copy(hiddenLocally = true) else it })
                }),
            ),
        )
        phone.sync()
        phone.sync()
        for (server in listOf(a, b)) {
            assertEquals(setOf("one", "three"), restorable(server))
            assertEquals(1, server.chunks.size, "the old chunk is deleted")
        }
        assertTrue(phone.bundle.hiddenInBackup.isEmpty())
        val revision = a.list!!.first
        phone.sync()
        assertEquals(revision, a.list!!.first, "nothing left to do")
    }

    /** The only message of the backup. */
    @Test
    fun theBackupCanBecomeEmptyByHiding() {
        val phone = phone(A)
        phone.write(message("one", at = 1).copy())
        phone.sync()
        phone.commitBundle(
            phone.bundle.copy(
                hiddenInBackup = mapOf("one" to 1L),
                appState = phone.bundle.appState.copy(conversations = phone.bundle.appState.conversations.map { chat ->
                    chat.copy(messages = chat.messages.map { it.copy(hiddenLocally = true) })
                }),
            ),
        )
        phone.sync()
        assertEquals(emptySet(), restorable(a))
    }

    @Test
    fun aListNeverNamesAChunkTheServerDoesNotHave() {
        val phone = phone(A, B)
        phone.write(message("one"))
        a.takesList = false
        b.takesChunks = false
        assertFailsWith<IOException> { phone.sync() }
        assertNull(a.list)
        assertNull(b.list, "B has no chunk, so it must not get the list")
        assertTrue(phone.bundle.archivedMessageEventIds.isEmpty(), "not backed up yet")

        b.takesChunks = true
        assertEquals(1, phone.sync(), "the chunk is copied, then B gets the list")
        assertEquals(setOf("one"), restorable(b))
        assertEquals(1, a.chunks.size)
        assertEquals(1, b.chunks.size)
    }

    @Test
    fun repeatedFailuresLeaveNothingBehind() {
        val phone = phone(A)
        phone.write(message("one"))
        a.takesList = false
        repeat(20) { assertFailsWith<IOException> { phone.sync() } }
        assertEquals(1, a.chunks.size)
        a.takesList = true
        phone.sync()
        phone.write(message("two"))
        phone.sync()
        assertEquals(setOf("one", "two"), restorable(a))
        assertEquals(phone.listed(), a.chunks.keys)
    }

    @Test
    fun aLostAnswerDoesNotUploadTheMessagesAgain() {
        val phone = phone(A)
        phone.write(message("one"))
        a.loseAnswer = true
        // The second try in the same round finds the list on the server.
        assertEquals(1, phone.sync())
        assertEquals(1, a.uploads)
        assertEquals(setOf("one"), restorable(a))
    }

    @Test
    fun theBackupMovesToANewServer() {
        val phone = phone(A)
        repeat(12) { phone.write(big("m$it", it.toLong())) }
        phone.sync()
        assertEquals(12, a.chunks.size)

        phone.use(B)
        phone.commitBundle(phone.bundle.withServersLeavingBackup(listOf(A), gone = emptySet(), nowMs = PlatformCrypto.nowEpochMillis()))
        phone.sync(now = false)
        assertNull(b.list, "not everything is there after one short round")
        assertEquals(12, a.chunks.size)
        phone.sync(now = false)
        assertEquals(12, restorable(b).size)
        phone.sync(now = false)
        assertTrue(a.chunks.isEmpty() && a.list == null, "and the old server's copy is gone")
        assertEquals(setOf(B), phone.bundle.backupCopies.keys)
    }

    @Test
    fun messagesAreUploadedAgainWhenTheOldServerIsGone() {
        val phone = phone(A)
        phone.write(big("one", 1), big("two", 2))
        phone.sync()
        a.up = false
        phone.use(B)
        phone.commitBundle(phone.bundle.withServersLeavingBackup(listOf(A), gone = setOf(A), nowMs = PlatformCrypto.nowEpochMillis()))
        assertEquals(2, phone.sync())
        assertEquals(setOf("one", "two"), restorable(b))
    }

    @Test
    fun anInstallFromBeforeTheseNotesChecksWhatIsReallyThere() {
        val phone = phone(A, B)
        repeat(3) { phone.write(big("m$it", it.toLong())) }
        phone.sync()
        // An older version kept no notes, and B only has the list.
        phone.commitBundle(phone.bundle.copy(backupCopies = emptyMap()))
        b.chunks.clear()
        phone.sync()
        assertEquals(3, restorable(b).size)
    }

    @Test
    fun whatARestoreMissedArrivesLater() {
        val old = phone(A)
        repeat(3) { old.write(big("m$it", it.toLong())) }
        old.sync()
        val refs = old.bundle.archivedChunkRefs
        val missing = refs[1].objectIdHex
        a.broken += missing

        val new = phone(A)
        new.commitBundle(
            new.bundle.copy(
                archivedChunkRefs = refs, archiveManifestRevision = old.bundle.archiveManifestRevision,
                archivedMessageEventIds = listOf("m0", "m2"), missingBackupChunks = mapOf(missing to PlatformCrypto.nowEpochMillis()),
            ),
        )
        new.write(message("new", at = 9))
        new.sync()
        assertTrue(missing in new.listed(), "it isn't dropped while nobody knows where it is")
        assertTrue(missing in new.bundle.missingBackupChunks)

        a.broken.clear()
        new.memory = BackupMemory()
        new.sync()
        assertTrue(new.bundle.missingBackupChunks.isEmpty())
        assertFalse(new.bundle.appState.restoringMessages)
        assertTrue(new.bundle.appState.conversations.single().messages.any { it.eventIdHex == "m1" })
        assertEquals(setOf("m0", "m1", "m2", "new"), restorable(a))
    }

    @Test
    fun aBackupThatWasOutOfReachDuringTheRestoreIsMergedLater() {
        val old = phone(A)
        old.write(message("before", at = 1))
        old.sync()

        val new = phone(A, B)
        new.commitBundle(new.bundle.copy(backupUnchecked = listOf(A)))
        a.up = false
        new.write(message("after", at = 2))
        new.sync()
        assertEquals(setOf("after"), restorable(b))

        a.up = true
        new.memory = BackupMemory()
        new.sync()
        new.sync()
        assertEquals(setOf("before", "after"), new.bundle.appState.conversations.single().messages.map { it.eventIdHex }.toSet())
        assertEquals(setOf("before", "after"), restorable(a))
        assertEquals(setOf("before", "after"), restorable(b))
    }

    @Test
    fun turningItOffDeletesEverythingEvenIfTheServerIsDown() {
        val phone = phone(A)
        phone.write(message("one"))
        phone.sync()
        a.up = false
        phone.commitBundle(phone.bundle.withoutMessageBackup(listOf(A), PlatformCrypto.nowEpochMillis()))
        assertFalse(phone.bundle.appState.messageBackupEnabled)
        phone.sync()
        assertEquals(1, a.chunks.size)
        a.up = true
        phone.memory = BackupMemory()
        phone.sync()
        assertTrue(a.chunks.isEmpty() && a.list == null)
        assertTrue(phone.bundle.backupCopies.isEmpty(), "nothing left to do")

        phone.commitBundle(phone.bundle.copy(appState = phone.bundle.appState.copy(messageBackupEnabled = true)))
        assertEquals(1, phone.sync(), "turning it on again starts over")
        assertEquals(setOf("one"), restorable(a))
    }

    @Test
    fun onlyNewChunksAreUploaded() {
        val phone = phone(A)
        phone.write(big("one", 1))
        phone.sync()
        val first = phone.listed()
        phone.write(big("two", 2))
        phone.sync()
        assertEquals(2, a.uploads, "the full chunk stayed as it was")
        assertTrue(phone.listed().containsAll(first))
        phone.write(message("small", at = 3))
        phone.sync()
        assertEquals(3, a.uploads)
        assertEquals(2, a.chunks.size, "the last chunk was replaced")
    }

    @Test
    fun aFullBackupKeepsTheNewestMessages() {
        val phone = phone(A)
        phone.write(*Array(70) { big("m$it", it + 1L) })
        phone.sync()
        assertEquals((6 until 70).map { "m$it" }.toSet(), restorable(a))
        assertEquals(6L, phone.bundle.appState.messageBackupKeepsSinceMs)
        phone.write(big("newest", 100))
        phone.sync()
        assertTrue("newest" in restorable(a) && "m6" !in restorable(a))
        assertEquals(MAX_ARCHIVE_CHUNKS, a.chunks.size)
        assertEquals(0, phone.sync(), "the old ones don't come back")
    }

    @Test
    fun olderPagesOfAChatAreBackedUpOnce() {
        val phone = phone(A)
        phone.pages["p"] = listOf(message("old", at = 1), message("hidden", at = 2))
        phone.commitBundle(phone.bundle.copy(localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("p", 2)), listOf("hidden")))))
        phone.write(message("new", at = 3))
        assertEquals(2, phone.sync())
        assertEquals(setOf("old", "new"), restorable(a))
        assertTrue(phone.bundle.localHistory.getValue("c").pages.single().inBackup)
    }

    @Test
    fun aMessageThatWasNotSentIsNotRestoredAsSent() {
        fun restored(status: BetaDeliveryStatus) = message("m", mine = true).copy(delivery = status).toArchive("c", emptySet())?.toMessage("")?.delivery
        assertNull(restored(BetaDeliveryStatus.QUEUED_OFFLINE), "backed up once it is sent")
        assertNull(restored(BetaDeliveryStatus.SENDING))
        assertEquals(BetaDeliveryStatus.FAILED, restored(BetaDeliveryStatus.FAILED))
        assertEquals(BetaDeliveryStatus.FAILED, restored(BetaDeliveryStatus.QUARANTINED_REVOKED))
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, restored(BetaDeliveryStatus.SENT_TO_SOME))
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, restored(BetaDeliveryStatus.SENT_TO_RELAY))
        assertNull(message("m").toArchive("c", emptySet())!!.toMessage("").delivery)
    }

    @Test
    fun restoredGroupsStayGroups() {
        val group = RecoveryContactEntry("g", "", "Hiking", isGroup = true, memberNames = listOf("Me", "Ada"))
        val early = emptyList<BetaConversation>().withArchived(listOf(message("m")), "g")
        assertEquals("Restored chat", early.single().title)
        for (chats in listOf(emptyList(), early)) {
            val chat = chats.withRestoredContacts(listOf(group)).single()
            assertTrue(chat.isGroup && chat.isReadOnlyArchive)
            assertEquals("Hiking", chat.title)
            assertEquals(listOf("Me", "Ada"), chat.memberNames)
        }
        assertEquals(1, early.withRestoredContacts(listOf(group)).single().messages.size)
        val live = BetaConversation("g", "g", "Mine", "bb", isLocalCoppiceBacked = true)
        assertEquals(live, listOf(live).withRestoredContacts(listOf(group)).single())
    }
}
