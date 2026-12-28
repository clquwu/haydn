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
        /** Also of what it has already. */
        var sent = 0
        /** Chunks it has room for, and how many more it takes before it breaks. */
        var room = Int.MAX_VALUE
        var takesMore = Int.MAX_VALUE
        var requests = 0
        var downloads = 0

        private fun check() {
            requests++
            if (!up) throw IOException("down")
        }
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
            downloads++
            return chunks[id]
        }
        /** Like the real one, which never replaces a chunk. */
        override suspend fun putChunk(id: String, sealed: ByteArray): Boolean {
            check()
            sent++
            if (!takesChunks || takesMore <= 0 || (chunks.size >= room && id !in chunks)) throw IOException("503")
            chunks[id]?.let { return it.contentEquals(sealed) }
            takesMore--
            chunks[id] = sealed
            uploads++
            return true
        }
        override suspend fun deleteChunk(id: String) { check(); chunks.remove(id) }
    }

    private val servers = mapOf(A to FakeServer(), B to FakeServer())
    private val a = servers.getValue(A)
    private val b = servers.getValue(B)

    private inner class Phone(override var bundle: PersistedBetaBundle) : BackupPhone {
        val pages = mutableMapOf<String, List<BetaMessage>>()
        var memory = BackupMemory()
        var saves = 0
        var waits = false
        override fun someoneWaits() = waits
        override fun commitBundle(next: PersistedBetaBundle) {
            // As in the app, a save can write pages again under new names.
            bundle = next.withReactionsInPages({ _, file -> pages[file] }, { _, messages -> "p${pages.size}".also { pages[it] = messages } }) { old, _ -> pages[old] = emptyList() }
            saves++
        }
        override fun server(address: String) = servers.getValue(address)
        /** The SDK's own history. The number of a message is its place in it. */
        var sdk = emptyList<BetaMessage>()
        var sdkWorks = true
        var sdkReads = 0
        val sdkFailsFor = mutableSetOf<String>()
        override fun historyPage(conversationId: String, file: String) = pages[file]
        override fun sdkHistory(conversationId: String, after: Long, limit: Int): Pair<List<BetaMessage>, Long> {
            if (!sdkWorks || conversationId in sdkFailsFor) throw IOException("busy")
            sdkReads++
            val rows = sdk.drop(after.toInt()).take(limit)
            return rows to after + rows.size
        }
        override fun timeLabel(ms: Long) = "$ms"

        fun check(now: Boolean = true, rested: Boolean = true, inTurn: suspend (suspend () -> Unit) -> Unit = { it() }): MessageBackupResult = runBlocking {
            if (rested) memory.nextRoundAtMs = 0L
            val sync = ArchiveSync(this@Phone, key, slot, memory, now, inTurn)
            sync.deleteOldBackups()
            if (bundle.appState.messageBackupEnabled) sync.runNoted() else MessageBackupResult(0)
        }
        fun sync(now: Boolean = true): Int = check(now).newMessages

        fun change(id: String, change: (BetaMessage) -> BetaMessage) = commitBundle(
            bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { chat ->
                chat.copy(messages = chat.messages.map { if (it.eventIdHex == id) change(it) else it })
            })),
        )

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
    private fun restorable(server: FakeServer): Set<String> = restorableMessages(server).map { it.eventIdHex }.toSet()

    private fun restorableMessages(server: FakeServer): List<ArchivedTextMessage> {
        val (revision, sealed) = server.list ?: return emptyList()
        return RecoveryBackupCrypto.openArchiveManifest(key, "aa".repeat(32), slot, revision, sealed).chunks.flatMap { ref ->
            val chunk = requireNotNull(server.chunks[ref.objectIdHex]) { "The list names a chunk that isn't there" }
            RecoveryBackupCrypto.openArchiveChunk(key, "aa".repeat(32), ref.objectIdHex, ref.sha256Hex, chunk).messages
        }
    }

    @Test
    fun lookingAtServersThatHaveEverythingSavesNothing() {
        val phone = phone(A, B)
        phone.write(message("one"))
        phone.sync()
        // Notes once a day what it checked.
        phone.sync(now = false)
        phone.memory = BackupMemory()
        phone.saves = 0
        phone.sync(now = false)
        assertEquals(setOf(A, B) to 0, phone.memory.listReadAtMs.keys.toSet() to phone.saves)
    }

    @Test
    fun newMessagesWaitForEachOther() {
        val phone = phone(A)
        phone.write(message("one"))
        phone.sync(now = false)
        assertEquals(setOf("one"), restorable(a))
        phone.write(message("two"))
        repeat(3) { phone.check(now = false, rested = false) }
        assertEquals(1, a.uploads)
        phone.write(message("three"))
        phone.check(now = false)
        assertEquals(2, a.uploads)
        // Nothing new in between, but then the next message goes out at once.
        repeat(2) { phone.check(now = false) }
        assertEquals(2, a.uploads)
        phone.write(message("four"))
        // Somebody who asks for it doesn't wait.
        assertEquals(1, phone.check(rested = false).newMessages)
        assertEquals(setOf("one", "two", "three", "four"), restorable(a))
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

    /** A disk problem on A: its list is still there, but not everything on it. */
    @Test
    fun aBackupByHandFindsAndRepairsWhatAServerLost() {
        val phone = phone(A, B)
        repeat(10) { phone.write(big("m$it", it.toLong())) }
        phone.sync()
        val lost = phone.bundle.archivedChunkRefs.first().objectIdHex
        a.chunks.remove(lost)
        phone.sync()
        assertEquals(10, restorable(a).size)
    }

    @Test
    fun aDamagedPartIsReplacedByAGoodOne() {
        val phone = phone(A, B)
        repeat(3) { phone.write(big("m$it", it.toLong())) }
        phone.sync()
        val damaged = phone.listed().first()
        a.chunks[damaged] = ByteArray(64)
        phone.sync()
        assertEquals(phone.listed(), a.chunks.keys)
        assertEquals(3, restorable(a).size)
        assertEquals(3, restorable(b).size)
    }

    @Test
    fun aLostPartIsNoticedInTheBackground() {
        val phone = phone(A, B)
        repeat(31) { phone.write(big("m$it", it + 1L)) }
        phone.sync()
        // Each day, others are looked at.
        val today = (PlatformCrypto.nowEpochMillis() / (24 * 3_600_000L) % 30).toInt()
        val lost = phone.bundle.archivedChunkRefs[today].objectIdHex
        val chunk = a.chunks.getValue(lost)
        a.chunks.remove(lost)
        phone.memory = BackupMemory()
        a.broken += lost
        phone.sync(now = false)
        a.requests = 0
        phone.sync(now = false)
        assertEquals(0, a.requests, "a server that has trouble isn't asked with every sync")
        a.broken.clear()
        phone.memory = BackupMemory()
        phone.sync(now = false)
        assertEquals(31, restorable(a).size, "the day only counts once the server answered")
        assertTrue(chunk.contentEquals(a.chunks[lost]))
        a.requests = 0
        repeat(5) {
            phone.memory = BackupMemory()
            phone.sync(now = false)
        }
        assertEquals(5, a.requests, "only the list, also when the app was closed in between")
    }

    @Test
    fun aRepairLetsOthersIn() {
        for (now in listOf(true, false)) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            val phone = phone(A)
            repeat(20) { phone.write(big("m$it", it + 1L)) }
            phone.sync()
            val lost = phone.bundle.archivedChunkRefs[0].objectIdHex
            a.chunks.remove(lost)
            phone.commitBundle(phone.bundle.withBackupCopy(A) { it.copy(chunks = it.chunks - lost) })
            phone.memory = BackupMemory()
            phone.waits = true
            var most = 0
            repeat(if (now) 2 else 40) {
                phone.check(now) { turn ->
                    a.requests = 0
                    turn()
                    most = maxOf(most, a.requests)
                }
            }
            assertTrue(most < 12, "$most requests in one turn")
            phone.waits = false
            repeat(2) { phone.sync(now) }
            assertEquals(20, restorable(a).size, "$now")
        }
    }

    /** Few messages in a chunk don't mean that it has room. */
    @Test
    fun fullChunksAreNotReadAgainForEachNewMessage() {
        val phone = phone(A)
        repeat(50) { phone.write(big("m$it", it + 1L)) }
        phone.sync()
        // As from an older version, which didn't note how full they are.
        phone.commitBundle(phone.bundle.copy(backupChunkBytes = emptyMap()))
        fun requests(n: Int): Int {
            a.requests = 0
            phone.write(message("new $n", at = 100L + n))
            phone.check(now = false)
            return a.requests
        }
        repeat(8) { assertTrue(requests(it) < 25) }
        val later = requests(9)
        assertTrue(later < 8, "$later requests for one message")
        assertEquals(59, restorable(a).size)
    }

    /** The server never takes another list with the same number. */
    @Test
    fun aDamagedListOfThisPhoneIsReplacedAtOnce() {
        for (now in listOf(true, false)) {
            a.list = null
            a.chunks.clear()
            val phone = phone(A)
            phone.write(message("one"))
            phone.sync()
            a.list = a.list!!.first to ByteArray(64)
            phone.memory = BackupMemory()
            phone.sync(now)
            assertEquals(setOf("one"), restorable(a))
        }
    }

    /** One part is lost, another one can't be read, and nobody writes anything. */
    @Test
    fun aRepairDoesNotWaitForANewMessage() {
        val phone = phone(A)
        repeat(3) { phone.write(big("m$it", it + 1L)) }
        phone.sync()
        a.chunks.remove(phone.bundle.archivedChunkRefs[0].objectIdHex)
        a.broken += phone.bundle.archivedChunkRefs[1].objectIdHex
        assertFailsWith<IOException> { phone.sync() }
        phone.memory = BackupMemory()
        phone.sync(now = false)
        // It ended without a failure, but A doesn't have everything.
        assertTrue(phone.bundle.appState.messageBackupFailsSinceMs > 0L)
        phone.commitBundle(phone.bundle.copy(appState = phone.bundle.appState.copy(messageBackupFailsSinceMs = PlatformCrypto.nowEpochMillis() - 25 * 3_600_000L)))
        phone.memory = BackupMemory()
        repeat(2) { phone.sync(now = false) }
        a.broken.clear()
        assertEquals(setOf("m0", "m1", "m2"), restorable(a).map { it.take(2) }.toSet())
        assertEquals(0, phone.bundle.appState.messageBackupFailsSinceMs)
    }

    /** One part is lost, and another one can't be read just then. */
    @Test
    fun aRepairDoesNotBackUpOtherMessagesTwice() {
        fun lose(phone: Phone): FakeServer {
            a.list = null
            a.chunks.clear()
            repeat(3) { phone.write(big("m$it", it + 1L)) }
            phone.sync()
            a.chunks.remove(phone.bundle.archivedChunkRefs[0].objectIdHex)
            a.broken += phone.bundle.archivedChunkRefs[1].objectIdHex
            phone.write(message("new", at = 9))
            repeat(2) { assertFailsWith<IOException> { phone.sync() } }
            return a
        }
        val phone = phone(A)
        lose(phone).broken.clear()
        repeat(2) { phone.sync() }
        assertEquals(listOf("m0", "m1", "m2", "new"), restorableMessages(a).map { it.eventIdHex }.sorted())

        val waited = phone(A)
        lose(waited)
        waited.commitBundle(waited.bundle.copy(appState = waited.bundle.appState.copy(messageBackupFailsSinceMs = 1)))
        waited.sync()
        a.broken.clear()
        assertEquals(setOf("m0", "m1", "m2", "new"), restorable(a), "new messages don't wait for ever")
    }

    @Test
    fun aBackupByHandSaysThatAServerDoesNotGiveItBack() {
        val phone = phone(A)
        repeat(10) { phone.write(big("m$it", it.toLong())) }
        phone.sync()
        a.broken += a.chunks.keys
        a.requests = 0
        assertEquals(MessageBackupResult(0, unreadHistory = true), phone.check())
        assertTrue(a.requests < 8, "asked ${a.requests} times")
        a.broken.clear()
        assertEquals(MessageBackupResult(0), phone.check())
    }

    @Test
    fun aServerIsOnlyLeftOnceTheOthersReallyHaveEverything() {
        val phone = phone(A, B)
        repeat(10) { phone.write(big("m$it", it.toLong())) }
        phone.sync()
        a.chunks.remove(phone.bundle.archivedChunkRefs.last().objectIdHex)
        phone.memory = BackupMemory()
        phone.use(A)
        phone.commitBundle(phone.bundle.withServersLeavingBackup(listOf(B), gone = emptySet(), nowMs = PlatformCrypto.nowEpochMillis()))
        repeat(2) {
            phone.sync(now = false)
            assertEquals(10, b.chunks.size, "A isn't fully checked yet")
        }
        repeat(4) { phone.sync(now = false) }
        assertEquals(10, restorable(a).size)
        assertTrue(b.chunks.isEmpty() && b.list == null)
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

    /** Another phone packed it too. The note that it is in the backup is gone by then, because its page is. */
    @Test
    fun aMessageInTheOlderHistoryDoesNotArriveASecondTime() {
        val old = phone(A)
        old.write(message("known", at = 1), message("missed", at = 2))
        old.sync()
        val refs = old.bundle.archivedChunkRefs
        val new = phone(A)
        new.pages["p"] = listOf(message("known", at = 1), message("other", at = 5))
        new.commitBundle(
            new.bundle.copy(
                archivedChunkRefs = refs, archiveManifestRevision = old.bundle.archiveManifestRevision,
                missingBackupChunks = mapOf(refs.single().objectIdHex to PlatformCrypto.nowEpochMillis()),
                localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("p", newestAtMs = 5, inBackup = true)))),
            ),
        )
        new.sync()
        assertTrue(new.bundle.missingBackupChunks.isEmpty())
        assertEquals(listOf("missed"), new.bundle.appState.conversations.single().messages.map { it.eventIdHex })
    }

    @Test
    fun aBackupThatWasOutOfReachDuringTheRestoreIsMergedLater() {
        val old = phone(A)
        old.write(message("before", at = 1))
        old.sync()

        val new = phone(A, B)
        new.commitBundle(new.bundle.withNothingRestoredYet())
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
    fun onlyMessagesThatStayInTheFullBackupAreCounted() {
        val phone = phone(A)
        repeat(64) { phone.write(big("m$it", 100L + it)) }
        phone.sync()
        phone.write(big("late 1", 1), big("late 2", 2), big("new 1", 1_000), big("new 2", 1_001))
        assertEquals(2, phone.sync())
        assertTrue(restorable(a).containsAll(setOf("new 1", "new 2")) && "late 1" !in restorable(a))
        assertEquals(0, phone.sync())
    }

    /** With the most chunks and installs, and more hidden messages than fit. */
    @Test
    fun theLongestListFits() {
        val list = ArchiveManifestPayload(
            revision = 9_999_999, updatedAtMs = 1_766_500_000_000, completeUpTo = 9_999_998, writer = "ab".repeat(8),
            chunks = List(MAX_ARCHIVE_CHUNKS) { ArchiveChunkRef("ab".repeat(32), "cd".repeat(32), 999, 1_766_500_000_000, 1_766_500_000_000) },
            seen = (1..16).associate { "$it".padStart(16, '0') to 9_999_999L }, hidden = List(500) { backupId("c", "$it".padStart(32, '0')) },
        )
        for (chunks in listOf(MAX_ARCHIVE_CHUNKS, 1)) {
            val some = list.copy(chunks = list.chunks.take(chunks))
            val sealed = RecoveryBackupCrypto.sealArchiveManifest(key, "aa".repeat(32), slot, some)
            val opened = RecoveryBackupCrypto.openArchiveManifest(key, "aa".repeat(32), slot, list.revision, sealed)
            assertEquals(some.copy(hidden = opened.hidden), opened)
            assertTrue(opened.hidden.isNotEmpty() && opened.hidden == list.hidden.takeLast(opened.hidden.size), "the newest ones")
        }
    }

    private fun Phone.writeTo(chat: String, vararg messages: BetaMessage) = commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.let { chats ->
                    if (chats.any { it.id == chat }) chats else chats + BetaConversation(chat, chat, chat, "cc".repeat(32), isReadOnlyArchive = true)
                }.map { if (it.id == chat) it.copy(messages = it.messages + messages) else it },
            ),
        ),
    )

    @Test
    fun oneChatCannotPushTheOthersOutOfTheBackup() {
        val phone = phone(A)
        val small = Array(5) { message("small $it", at = it + 1L) }
        phone.writeTo("c", *small)
        phone.sync()
        val before = a.uploads
        // Dated a little ahead, as far as a sender can.
        phone.writeTo("loud", *Array(125) { big("m$it", 1_000_000L + it) })
        phone.sync()
        phone.writeTo("c", message("small 6", at = 900))
        phone.sync()
        val kept = restorableMessages(a)
        assertEquals(small.map { it.eventIdHex }.toSet() + "small 6", kept.filter { it.conversationId == "c" }.map { it.eventIdHex }.toSet())
        assertTrue(kept.count { it.conversationId == "loud" } >= MAX_ARCHIVE_CHUNKS - 2, "the rest of the room is still used")
        assertTrue("m124" in kept.map { it.eventIdHex } && "m0" !in kept.map { it.eventIdHex })
        assertTrue(a.uploads - before <= 125 + 10, "packing the others again costs little: ${a.uploads - before}")
        assertEquals(MAX_ARCHIVE_CHUNKS, a.chunks.size)
        val uploads = a.uploads
        assertEquals(0, phone.sync(), "the old ones don't come back")
        assertEquals(uploads, a.uploads)
    }

    /** Groups that somebody else started, with their messages mixed evenly. */
    private fun Phone.flood(groups: Int, messages: IntRange) {
        val ids = List(groups) { "group $it" }
        commitBundle(bundle.copy(smallGroups = ids.associateWith { SmallGroupMeta(it, it, "dd".repeat(32), emptyList()) }))
        for (n in messages) writeTo(ids[n % groups], message("m$n", "x".repeat(20_000), at = 1_000_000L + n))
    }

    @Test
    fun manyGroupsOfOnePersonCannotPushTheOthersOutEither() {
        for (groups in listOf(3, 20)) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            val phone = phone(A)
            phone.write(message("old", at = 1))
            phone.sync()
            phone.flood(groups, 0 until 260)
            phone.sync()
            val kept = restorable(a)
            assertTrue("old" in kept && "m259" in kept && "m0" !in kept, "$groups groups")
            assertTrue(kept.size > 150, "the rest of the room is still used: ${kept.size}")
            assertEquals(0, phone.sync(), "the old ones don't come back")
        }
    }

    @Test
    fun aChunkThatCannotBeReadDoesNotCostOthersTheirMessages() {
        val phone = phone(A)
        phone.write(message("old", at = 1))
        phone.sync()
        phone.flood(3, 0 until 180)
        phone.sync()
        val list = a.list
        phone.memory = BackupMemory()
        a.broken += a.chunks.keys
        phone.flood(3, 180 until 260)
        repeat(3) { assertEquals(MessageBackupResult(0, unreadHistory = true, changesWait = true), phone.check(), "it waits") }
        assertEquals(list, a.list)
        fun failsSince() = phone.bundle.appState.messageBackupFailsSinceMs
        val since = failsSince()
        assertTrue(since > 0L, "the list on the server is current, but the new messages aren't in it")
        // Also between two rounds, and after a restart.
        phone.check(now = false, rested = false)
        phone.memory = BackupMemory()
        repeat(2) { phone.check(now = false, rested = false) }
        assertEquals(since, failsSince())
        a.broken.clear()
        phone.sync()
        assertEquals(0L, failsSince())
        assertTrue("old" in restorable(a) && "m259" in restorable(a))
    }

    @Test
    fun theSameIdInTwoChatsIsTwoMessages() {
        val phone = phone(A)
        phone.writeTo("c", message("x", "from Ada", at = 1))
        phone.sync()
        phone.writeTo("other", message("x", "from Bob", at = 2))
        phone.sync()
        assertEquals(setOf("c" to "from Ada", "other" to "from Bob"), restorableMessages(a).map { it.conversationId to it.text }.toSet())
        // Hidden in one of them.
        phone.commitBundle(
            phone.bundle.copy(
                hiddenInBackup = mapOf(backupId("c", "x") to 1L),
                appState = phone.bundle.appState.copy(conversations = phone.bundle.appState.conversations.map { chat ->
                    if (chat.id == "c") chat.copy(messages = chat.messages.map { it.copy(hiddenLocally = true) }) else chat
                }),
            ),
        )
        phone.sync()
        assertEquals(listOf("other"), restorableMessages(a).map { it.conversationId })
    }

    @Test
    fun whatAnOlderVersionBackedUpIsNotUploadedAgain() {
        val phone = phone(A)
        phone.write(message("one"))
        phone.sync()
        phone.commitBundle(phone.bundle.copy(archivedMessageEventIds = listOf("one"), backupChunkText = emptyMap()))
        phone.sync()
        assertEquals(1, a.uploads)
    }

    private fun Phone.hide(id: String) {
        val at = bundle.appState.conversations.flatMap { it.messages }.first { it.eventIdHex == id }.createdAtMs
        change(id) { it.copy(hiddenLocally = true) }
        commitBundle(bundle.copy(hiddenInBackup = mapOf(backupId("c", id) to hiddenFrom(at))))
    }

    @Test
    fun anEmptyBackupWhoseAnswerGotLostDoesNotStopTheNextOne() {
        val phone = phone(A)
        phone.write(message("one"))
        phone.sync()
        phone.hide("one")
        a.loseAnswer = true
        runCatching { phone.sync() }
        phone.memory = BackupMemory()
        runCatching { phone.sync() }
        phone.write(message("two"))
        phone.sync()
        assertEquals(setOf("two"), restorable(a))
    }

    /** A new phone after a restore from the servers that are up. */
    private fun restored(vararg urls: String) = phone(*urls).also { phone ->
        val lists = RestoredLists(urls.toList(), urls.filter { servers.getValue(it).up }.associateWith { url ->
            servers.getValue(url).list?.let { (revision, sealed) -> RecoveryBackupCrypto.openArchiveManifest(key, "aa".repeat(32), slot, revision, sealed) }
        })
        val chunks = lists.newest!!.chunks
        val messages = chunks.flatMap { ref ->
            val sealed = urls.map { servers.getValue(it) }.filter { it.up }.firstNotNullOf { it.chunks[ref.objectIdHex] }
            RecoveryBackupCrypto.openArchiveChunk(key, "aa".repeat(32), ref.objectIdHex, ref.sha256Hex, sealed).messages
        }
        phone.commitBundle(
            phone.bundle.withRestoredList(lists, messages, emptyMap()).copy(
                appState = phone.bundle.appState.copy(
                    conversations = phone.bundle.appState.conversations.withArchived(messages.without(lists.hidden).map { it.toMessage("") }, "c"),
                ),
            ),
        )
    }

    /** As an app wrote it that didn't note the writer yet. */
    private fun FakeServer.listFromOlderApp() {
        val (revision, sealed) = list!!
        val manifest = RecoveryBackupCrypto.openArchiveManifest(key, "aa".repeat(32), slot, revision, sealed)
        val older = manifest.copy(writer = "", seen = emptyMap(), hidden = emptyList())
        list = revision to RecoveryBackupCrypto.sealArchiveManifest(key, "aa".repeat(32), slot, older)
    }

    /** Both know the same backup. Then each of them only reaches one server, and both are lost. */
    @Test
    fun phonesThatWentTheirOwnWayLoseNothing() {
        for (moreOnA in 0..1) for (late in listOf(a, b, null)) {
            servers.values.forEach { it.up = true; it.list = null; it.chunks.clear() }
            val one = phone(A, B)
            one.write(message("old", at = 1), message("hidden", at = 2))
            one.sync()
            val two = restored(A, B)
            two.write(message("from two", at = 3))
            two.sync()
            one.memory = BackupMemory()
            one.sync()

            b.up = false
            for (n in 0..moreOnA) {
                one.write(message("on A $n", at = 10L + n))
                one.sync()
            }
            one.hide("hidden")
            one.sync()
            b.up = true
            a.up = false
            for (n in 0..1) {
                two.write(message("on B $n", at = 20L + n))
                two.sync()
            }
            a.up = true

            late?.up = false
            val third = restored(A, B)
            third.write(message("new", at = 30))
            third.sync()
            late?.up = true
            third.memory = BackupMemory()
            repeat(3) { third.sync() }
            val all = setOf("old", "from two", "on B 0", "on B 1", "new") + (0..moreOnA).map { "on A $it" }
            assertEquals(all, restorable(a), "$moreOnA")
            assertEquals(all, restorable(b), "$moreOnA")
            assertTrue(third.bundle.appState.conversations.single().messages.map { it.eventIdHex }.containsAll(all))
        }
    }

    @Test
    fun twoPhonesInUseShareOneBackup() {
        val one = phone(A)
        one.write(message("hidden", at = 1), message("old", at = 2))
        one.sync()
        val two = restored(A)
        one.hide("hidden")
        for (n in 1..80) {
            one.write(message("one $n", at = 10L * n))
            one.sync()
            two.write(message("two $n", at = 10L * n + 1))
            two.sync()
        }
        assertEquals(setOf("old") + (1..80).flatMap { listOf("one $it", "two $it") }, restorable(a))
        assertTrue(two.listed().size < MAX_ARCHIVE_CHUNKS, "${two.listed().size}")
    }

    /** Each replaces chunks that the other one took over, and in the background nobody looks at all of them. */
    @Test
    fun twoPhonesInUseMissNothingInTheBackground() {
        // With an older app, or after a very long time, nobody says what was replaced.
        for (noted in listOf(true, false)) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            fun Phone.syncNow() {
                memory.restoreRetryAtMs = 0L
                memory.serverRetryAtMs.clear()
                sync(now = false)
                if (!noted) commitBundle(bundle.copy(replacedChunks = emptyList()))
            }
            val one = phone(A)
            one.write(message("hidden", at = 1), message("old", at = 2))
            one.sync()
            val two = restored(A)
            one.hide("hidden")
            for (n in 1..40) {
                one.write(message("one $n", at = 10L * n))
                one.syncNow()
                two.write(message("two $n", at = 10L * n + 1))
                two.syncNow()
            }
            repeat(4) { one.syncNow(); two.syncNow() }
            if (noted) assertEquals(setOf("old") + (1..40).flatMap { listOf("one $it", "two $it") }, restorable(a))
            for (phone in listOf(one, two)) {
                assertEquals(emptyMap(), phone.bundle.missingBackupChunks, "$noted")
                assertFalse(phone.bundle.appState.restoringMessages)
            }
        }
    }

    /** What was hidden long ago can only be in the chunks that are new here. */
    @Test
    fun aNewChunkFromAnotherPhoneIsNoReasonToSearchAllOfThem() {
        val one = phone(A)
        one.write(*Array(20) { big("m$it", it + 1L) }, message("hidden", at = 30))
        one.sync()
        one.hide("hidden")
        one.sync()
        val two = restored(A)
        two.write(big("two", 40))
        two.sync()
        a.downloads = 0
        one.write(message("three", at = 50))
        one.sync(now = false)
        one.memory.restoreRetryAtMs = 0L
        repeat(3) { one.sync(now = false) }
        assertTrue(one.bundle.appState.conversations.single().messages.any { it.eventIdHex == "two" })
        assertTrue(a.downloads < 8, "${a.downloads}")
    }

    /** B was away, so this phone counts far ahead of the list that the other one left there. */
    @Test
    fun aListFromAnotherPhoneIsReadBeforeItIsReplaced() {
        val one = phone(A, B)
        one.write(message("old", at = 1))
        one.sync()
        val two = restored(A, B)
        b.up = false
        for (n in 0..4) {
            one.write(message("on A $n", at = 10L + n))
            one.sync()
        }
        b.up = true
        two.use(B)
        two.write(message("on B", at = 20))
        two.sync()
        one.memory.serverRetryAtMs.clear()
        repeat(2) { one.sync(now = false) }
        assertEquals(setOf("old", "on B") + (0..4).map { "on A $it" }, restorable(b))
    }

    /** What each of the two servers has was only written while the other was away. */
    @Test
    fun aSecondRestoreKeepsWhatOnlyTheOtherServerHas() {
        for (olderApp in listOf(false, true)) for (moreOnA in 0..3) {
            servers.values.forEach { it.up = true; it.list = null; it.chunks.clear() }
            val first = phone(B)
            first.write(message("old", at = 1))
            first.sync()
            first.write(message("old 2", at = 2))
            first.sync()

            b.up = false
            val second = phone(A, B)
            second.commitBundle(second.bundle.withNothingRestoredYet())
            for (n in 0..moreOnA) {
                second.write(message("new $n", at = 10L + n))
                second.sync()
            }
            b.up = true
            if (olderApp) servers.values.forEach { it.listFromOlderApp() }
            val third = restored(A, B)
            repeat(2) { third.sync() }
            val all = setOf("old", "old 2") + (0..moreOnA).map { "new $it" }
            assertEquals(all, restorable(a), "$moreOnA")
            assertEquals(all, restorable(b), "$moreOnA")
            assertEquals(all, third.bundle.appState.conversations.single().messages.map { it.eventIdHex }.toSet())
        }
    }

    @Test
    fun whatWasHiddenDoesNotComeBackWithASecondRestoreEither() {
        val old = phone(A, B)
        old.write(message("hidden", at = 1), message("two", at = 2))
        old.sync()
        a.up = false
        old.hide("hidden")
        old.sync()
        val second = restored(A, B)
        second.write(message("three", at = 3))
        second.sync()
        a.up = true
        val third = restored(A, B)
        repeat(2) { third.sync() }
        assertEquals(setOf("two", "three"), restorable(a))
        assertEquals(setOf("two", "three"), restorable(b))
    }

    /** B has a full backup and comes back after the restore. Its oldest messages don't fit on the list at first. */
    @Test
    fun aFullBackupOnAServerThatWasAwayIsReadBeforeAnythingLeaves() {
        for (now in listOf(true, false)) {
            servers.values.forEach { it.up = true; it.list = null; it.chunks.clear(); it.broken.clear() }
            val old = phone(B)
            repeat(64) { old.write(big("m$it", it + 1L)) }
            old.sync()
            assertEquals(64, b.chunks.size)
            val chunks = b.chunks.toMap()
            val list = b.list
            val oldest = old.bundle.archivedChunkRefs.minBy { it.maxCreatedAtMs }.objectIdHex

            b.up = false
            val new = phone(A, B)
            new.commitBundle(new.bundle.withNothingRestoredYet())
            new.write(message("new", at = 100))
            new.sync()
            b.up = true
            b.broken += oldest
            fun messages() = new.bundle.appState.conversations.single().messages.map { it.eventIdHex.take(3).trimEnd('x') }.toSet()
            fun syncs(times: Int) = repeat(times) {
                // As if the app was closed each time.
                new.memory = BackupMemory()
                new.sync(now)
                new.write(message("later $it $now ${a.uploads}", at = 200L + a.uploads))
            }
            syncs(if (now) 2 else 12)
            assertEquals(chunks.keys, b.chunks.keys.intersect(chunks.keys), "nobody has read the oldest one")
            assertEquals(list, b.list, "and only this list names it")
            assertTrue(oldest in new.bundle.missingBackupChunks && new.bundle.appState.restoringMessages)

            // Another phone finds it too, should this one be lost now.
            b.broken.clear()
            val before = servers.values.map { Triple(it, it.list, it.chunks.toMap()) }
            val another = restored(A, B)
            repeat(3) { another.sync() }
            assertTrue(another.bundle.appState.conversations.single().messages.any { it.eventIdHex == "m0" })
            for ((server, itsList, itsChunks) in before) {
                server.list = itsList
                server.chunks.clear()
                server.chunks += itsChunks
            }

            val all = (0..63).map { "m$it" }.toSet() + "new"
            syncs(if (now) 2 else 12)
            assertTrue(messages().containsAll(all.map { it.take(3) }), "$now")
            assertTrue(new.bundle.missingBackupChunks.isEmpty() && new.bundle.chunksOverLimit.isEmpty())
            for (server in listOf(a, b)) assertTrue(restorable(server).containsAll(all), "$now")
            assertTrue(restored(A, B).bundle.appState.conversations.single().messages.map { it.eventIdHex }.containsAll(all))
        }
    }

    @Test
    fun aMessageIsAlsoHiddenInAChunkThatStillWaitsForRoom() {
        val old = phone(B)
        repeat(64) { old.write(big("m$it", it + 1_000L)) }
        old.sync()
        b.up = false
        val new = phone(A, B)
        new.commitBundle(new.bundle.withNothingRestoredYet())
        repeat(64) { new.write(big("n$it", it + 1L)) }
        new.sync()
        b.up = true
        fun waiting() = new.bundle.chunksOverLimit.filter { it.objectIdHex !in new.bundle.missingBackupChunks }
        var turns = 0
        // So many that the search through the list ends long before the last one gets its turn.
        while (waiting().size < 40 && turns++ < 60) {
            // As if the app was closed each time.
            new.memory = BackupMemory()
            new.sync(now = false)
        }
        assertTrue(waiting().size >= 40)
        val at = waiting().last().maxCreatedAtMs
        new.hide("m${at - 1_000}")
        repeat(150) { new.sync(now = false) }
        assertTrue(new.bundle.chunksOverLimit.isEmpty() && new.bundle.hiddenInBackup.isEmpty())
        for (server in listOf(a, b)) assertEquals((0..63).map { "m$it" }.toSet() - "m${at - 1_000}", restorable(server).filter { it.startsWith("m") }.toSet())
    }

    /** One old chunk that never comes must not keep new messages out of the backup for ever. */
    @Test
    fun afterADayTheBackupGoesOnWithoutAChunkThatFoundNoRoom() {
        val old = phone(B)
        repeat(64) { old.write(big("m$it", it + 1L)) }
        old.sync()
        val oldest = old.bundle.archivedChunkRefs.minBy { it.maxCreatedAtMs }.objectIdHex
        b.up = false
        val new = phone(A, B)
        new.commitBundle(new.bundle.withNothingRestoredYet())
        new.write(message("new", at = 100))
        new.sync()
        new.use(B)
        b.up = true
        b.broken += oldest
        repeat(2) { runCatching { new.sync() } }
        assertTrue(oldest in new.bundle.missingBackupChunks)
        assertFalse("new" in restorable(b), "its name is only on the old list")
        new.commitBundle(new.bundle.copy(missingBackupChunks = new.bundle.missingBackupChunks.mapValues { it.value - 25 * 60 * 60 * 1000L }))
        repeat(2) { new.sync() }
        assertTrue("new" in restorable(b))
        assertTrue(oldest in b.chunks && oldest in new.bundle.missingBackupChunks, "it stays all the same")
        b.broken.clear()
        repeat(2) { new.sync() }
        assertTrue(new.bundle.appState.conversations.single().messages.any { it.eventIdHex == "m0" })
    }

    /** The other server has the restored list, or a newer one with the same message in another chunk. */
    @Test
    fun whatIsHiddenAfterARestoreDoesNotComeBackFromAServerThatWasAway() {
        for (olderApp in listOf(false, true)) for (newerOnB in listOf(false, true)) {
            servers.values.forEach { it.up = true; it.list = null; it.chunks.clear() }
            val old = phone(A, B)
            old.write(message("hidden", at = 1), message("reply", at = 2).copy(replyToEventIdHex = "hidden", replyPreviewText = "hidden"))
            old.sync()
            if (newerOnB) {
                a.up = false
                old.write(message("only on B", at = 3))
                old.sync()
                a.up = true
            }
            if (olderApp) servers.values.forEach { it.listFromOlderApp() }
            b.up = false
            val new = restored(A, B)
            new.hide("hidden")
            new.sync()
            assertTrue(new.bundle.hiddenInBackup.isEmpty())
            assertEquals(setOf("reply"), restorable(a))

            b.up = true
            new.memory = BackupMemory()
            repeat(2) { new.sync() }
            val all = setOf("reply") + if (newerOnB) setOf("only on B") else emptySet()
            for (server in listOf(a, b)) {
                assertEquals(all, restorable(server), "$newerOnB")
                assertTrue(restorableMessages(server).all { it.replyPreviewText == null })
            }
            assertEquals(all, restored(A, B).bundle.appState.conversations.single().messages.map { it.eventIdHex }.toSet())
        }
    }

    /** The phone that hid it is lost before the other server is back. */
    @Test
    fun whatWasHiddenBetweenTwoRestoresDoesNotComeBack() {
        val old = phone(A, B)
        old.write(message("hidden", at = 1), message("two", at = 2))
        old.sync()
        b.up = false
        val second = restored(A, B)
        second.hide("hidden")
        second.sync()
        b.up = true
        val third = restored(A, B)
        repeat(2) { third.sync() }
        assertEquals(setOf("two"), restorable(a))
        assertEquals(setOf("two"), restorable(b))
    }

    private fun setting(on: Boolean, atMs: Long) = RecoveryDirectoryPayload(revision = 1, updatedAtMs = atMs, messageBackupEnabled = on)

    /** The app was closed before anything was restored, and A only knows that the backup was off once. */
    @Test
    fun anOlderSettingDoesNotDeleteTheBackup() {
        val now = PlatformCrypto.nowEpochMillis()
        val off = setting(on = false, atMs = now - 60_000L)
        val on = setting(on = true, atMs = now - 30_000L)
        // The last one is for a server whose contact list can't be read yet.
        for (found in listOf(listOf(off, on), listOf(on, off), listOf(off))) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            val old = phone(B)
            old.write(message("one"))
            old.sync()

            val new = phone(A, B)
            new.commitBundle(new.bundle.withNothingRestoredYet())
            found.forEach { new.commitBundle(new.bundle.withDirectory(it, late = true, now)) }
            repeat(2) { new.sync() }
            assertTrue(new.bundle.appState.messageBackupEnabled)
            assertEquals(listOf("one"), new.bundle.appState.conversations.single().messages.map { it.eventIdHex })
            assertEquals(setOf("one"), restorable(a))
            assertEquals(setOf("one"), restorable(b))
        }
    }

    /** The setting that was found is old. The newer backup says so, but its list arrives damaged at first. */
    @Test
    fun nothingIsDeletedWhileTheListCannotBeOpened() {
        val now = PlatformCrypto.nowEpochMillis()
        val old = phone(B)
        old.write(message("one"))
        old.sync()
        val list = b.list!!
        b.list = list.first to ByteArray(64)
        val chunks = b.chunks.keys.toSet()

        val new = phone(A, B)
        new.commitBundle(new.bundle.withNothingRestoredYet().withDirectory(setting(on = false, atMs = now - 60_000L), late = true, now))
        repeat(3) { new.sync() }
        assertTrue(b.list != null && b.chunks.keys == chunks)

        b.list = list
        repeat(2) { new.sync() }
        assertTrue(new.bundle.appState.messageBackupEnabled)
        assertEquals(listOf("one"), new.bundle.appState.conversations.single().messages.map { it.eventIdHex })
        assertEquals(setOf("one"), restorable(a))
    }

    /** Only A has the newest messages, and nobody could look at its list during the restore. */
    @Test
    fun aListThatARestoreHasNotSeenIsNotReplacedWhileItIsDamaged() {
        for (repaired in listOf(true, false)) {
            servers.values.forEach { it.up = true; it.list = null; it.chunks.clear() }
            val old = phone(A, B)
            old.write(message("one", at = 1))
            old.sync()
            b.up = false
            old.write(message("two", at = 2))
            old.sync()
            a.up = false
            b.up = true
            val new = restored(A, B)
            a.up = true
            val list = a.list!!
            val damaged = list.first to ByteArray(64)
            a.list = damaged
            for (n in 3..5) {
                new.write(message("$n", at = n.toLong()))
                new.sync()
            }
            assertEquals(damaged, a.list)
            assertEquals(setOf("one", "3", "4", "5"), restorable(b))
            new.memory = BackupMemory()
            if (repaired) a.list = list
            else new.commitBundle(new.bundle.copy(backupCopies = new.bundle.backupCopies.mapValues { it.value.copy(damagedSinceMs = 1) }))
            repeat(2) { new.sync() }
            for (server in listOf(a, b)) assertEquals(setOf("one", "3", "4", "5") + if (repaired) setOf("two") else emptySet(), restorable(server))
        }
    }

    @Test
    fun aBackupThatIsReallyOffIsDeletedAfterARestore() {
        val old = phone(A, B)
        old.write(message("one"))
        old.sync()
        val later = PlatformCrypto.nowEpochMillis() + 60_000L
        val new = phone(A, B)
        new.commitBundle(new.bundle.withNothingRestoredYet().withDirectory(setting(on = false, atMs = later), late = true, later))
        new.sync()
        assertFalse(new.bundle.appState.messageBackupEnabled)
        assertTrue(servers.values.all { it.list == null && it.chunks.isEmpty() } && new.bundle.backupCopies.isEmpty())

        // What the user chose here counts more than any list.
        val chosen = new.bundle.copy(backupSettingAtMs = CHOSEN_HERE)
        assertFalse(chosen.withDirectory(setting(on = true, atMs = later + 1), late = true, later).appState.messageBackupEnabled)
    }

    /** The restore ended before it knew the lists. Only they name the chunks. */
    @Test
    fun aBackupThatIsOffIsDeletedCompletelyAlsoWithARestartInBetween() {
        val old = phone(A)
        repeat(12) { old.write(big("m$it", it + 1L)) }
        old.sync()
        val later = PlatformCrypto.nowEpochMillis() + 60_000L
        val new = phone(A)
        new.commitBundle(new.bundle.withNothingRestoredYet().withDirectory(setting(on = false, atMs = later), late = true, later))
        new.waits = true
        repeat(15) {
            new.memory = BackupMemory()
            new.sync(now = false)
        }
        assertTrue(a.list == null && a.chunks.isEmpty() && new.bundle.backupCopies.isEmpty(), "${a.chunks.size} left")
    }

    @Test
    fun theListsOfARestoreAreReadAtTheSameTime() = kotlinx.coroutines.test.runTest {
        val answers = answersOf(listOf("a", "b", "c", "d")) {
            kotlinx.coroutines.delay(if (it == "a") 9_000 else 5_000)
            if (it == "b") throw IOException("down")
            it.takeIf { it != "c" }
        }
        assertEquals(9_000L, testScheduler.currentTime)
        assertEquals(listOf("a" to "a", "c" to null, "d" to "d"), answers.toList())
    }

    /** The server deletes the chunks after a year without use, but keeps the list. */
    @Test
    fun aPhoneThatWasAwayForAYearBacksUpAgain() {
        for (now in listOf(true, false)) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            val phone = phone(A, B)
            repeat(12) { phone.write(big("m$it", it + 1L)) }
            phone.sync()
            phone.sync()
            phone.commitBundle(
                phone.bundle.copy(backupCopies = phone.bundle.backupCopies.mapValues { (_, copy) -> copy.copy(seenAtMs = copy.seenAtMs - 366 * 24 * 3_600_000L) }),
            )
            phone.memory = BackupMemory()
            servers.values.forEach { it.chunks.clear() }
            repeat(if (now) 1 else 12) { phone.sync(now) }
            assertEquals(12, restorable(a).size)
            assertEquals(12, restorable(b).size)
        }
    }

    @Test
    fun aServerThatStillHasEverythingAfterAYearGetsNothingTwice() {
        val phone = phone(A)
        repeat(12) { phone.write(big("m$it", it + 1L)) }
        phone.sync()
        phone.sync()
        phone.commitBundle(phone.bundle.withBackupCopy(A) { it.copy(seenAtMs = 1L) })
        val uploads = a.uploads
        assertEquals(MessageBackupResult(0), phone.check())
        assertEquals(uploads to 12, a.uploads to restorable(a).size)
    }

    @Test
    fun whatAServerStillHasIsNotedTogether() {
        val phone = phone(A)
        repeat(16) { phone.write(big("m$it", it + 1L)) }
        phone.sync()
        phone.commitBundle(phone.bundle.withBackupCopy(A) { it.copy(chunks = emptySet(), unsure = it.chunks) })
        phone.saves = 0
        phone.sync()
        assertEquals(phone.listed(), phone.bundle.backupCopies.getValue(A).chunks)
        assertTrue(phone.saves < 8, "${phone.saves} saves for 16 chunks")
    }

    /** A restore reads each chunk from one server only. */
    @Test
    fun aServerWithTheSameBackupGetsOnlyWhatItLost() {
        for (lost in listOf(0, 1)) {
            servers.values.forEach { it.list = null; it.chunks.clear() }
            val phone = phone(A, B)
            repeat(12) { phone.write(big("m$it", it + 1L)) }
            phone.sync()
            phone.commitBundle(phone.bundle.copy(backupCopies = mapOf(A to BackupCopy(chunks = phone.listed()))))
            phone.memory = BackupMemory()
            b.chunks.keys.take(lost).forEach { b.chunks.remove(it) }
            servers.values.forEach { it.sent = 0 }
            repeat(3) { phone.sync() }
            assertEquals(0 to lost, a.sent to b.sent)
            assertEquals(12, restorable(b).size)
        }
    }

    @Test
    fun aServerThatWasAwayAlsoLosesTheLastMessageThatWasHidden() {
        val phone = phone(A, B)
        phone.write(message("one"))
        phone.sync()
        b.up = false
        phone.hide("one")
        phone.sync()
        assertEquals(setOf("one"), restorable(b))
        b.up = true
        phone.memory = BackupMemory()
        phone.sync(now = false)
        assertTrue(restorable(b).isEmpty() && b.chunks.isEmpty())
        val requests = b.requests
        phone.sync(now = false)
        assertEquals(requests, b.requests, "nothing left to do")
    }

    @Test
    fun aHiddenMessageIsNotQuotedInALaterChunk() {
        for (now in listOf(true, false)) {
            a.list = null
            a.chunks.clear()
            val phone = phone(A)
            phone.write(message("secret", at = 1), big("m1", 2))
            phone.sync()
            // Far enough after it that one search doesn't get there.
            repeat(12) { phone.write(big("m$it", 10L + it)) }
            phone.write(message("reply", at = 50).copy(replyToEventIdHex = "secret", replyPreviewText = "secret"))
            repeat(3) { phone.write(big("late $it", 60L + it)) }
            phone.sync()
            assertEquals("secret", restorableMessages(a).single { it.eventIdHex == "reply" }.replyPreviewText)
            val before = a.uploads
            phone.hide("secret")
            phone.memory = BackupMemory()
            repeat(if (now) 1 else 4) { phone.sync(now) }
            val kept = restorableMessages(a)
            assertNull(kept.single { it.eventIdHex == "reply" }.replyPreviewText)
            assertTrue(kept.none { it.eventIdHex == "secret" } && phone.bundle.hiddenInBackup.isEmpty())
            assertTrue(a.uploads - before <= 3, "the other chunks stay as they are: ${a.uploads - before}")
        }
    }

    /** Its sender's clock is ahead, so the message seems newer than the answer to it. */
    @Test
    fun aHiddenMessageIsNotQuotedInAnEarlierChunkEither() {
        val phone = phone(A)
        val at = 1_000_000_000L
        phone.write(message("reply", at = at - 5 * 60_000L).copy(replyToEventIdHex = "secret", replyPreviewText = "secret"), big("m1", at - 4 * 60_000L))
        phone.sync()
        phone.write(big("m2", at - 1), message("secret", at = at))
        phone.sync()
        phone.write(big("m3", at + 1))
        phone.sync()
        val replyIn = { restorableMessages(a).single { it.eventIdHex == "reply" }.replyPreviewText }
        assertEquals("secret", replyIn())
        phone.hide("secret")
        phone.memory = BackupMemory()
        phone.sync()
        assertNull(replyIn())
        assertTrue("secret" !in restorable(a))
    }

    /** The clock of whoever answered is two days behind, and the search for a hidden message doesn't go back that far. */
    @Test
    fun aQuoteThatCouldNotBeFoundLaterIsLeftOut() {
        val phone = phone(A)
        val at = 1_000_000_000L
        phone.write(message("secret", at = at), message("reply", at = at - 48 * 3_600_000L).copy(replyToEventIdHex = "secret", replyPreviewText = "secret"))
        phone.write(message("on time", at = at + 1).copy(replyToEventIdHex = "secret", replyPreviewText = "secret"))
        phone.sync()
        val quotes = restorableMessages(a).associate { it.eventIdHex to it.replyPreviewText }
        assertEquals(mapOf("secret" to null, "reply" to null, "on time" to "secret"), quotes)
    }

    @Test
    fun aMessageOfAnArchivedGroupWaitsUntilItIsKnownWhoGotIt() {
        val phone = phone(A)
        phone.write(message("m", mine = true).copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED, notSentTo = listOf("ada", "bob"), copiesWaiting = true))
        phone.sync()
        phone.change("m") { it.copy(delivery = BetaDeliveryStatus.SENT_TO_SOME, notSentTo = listOf("bob"), copiesWaiting = false) }
        phone.sync()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, restorableMessages(a).single().toMessage("").delivery)
    }

    @Test
    fun aCheckSaysThatACorrectionIsStillWaiting() {
        val phone = phone(A)
        phone.write(message("one", at = 1), message("two", at = 2))
        phone.sync()
        phone.hide("one")
        phone.memory = BackupMemory()
        a.broken += a.chunks.keys
        assertEquals(MessageBackupResult(0, changesWait = true), phone.check())
        a.broken.clear()
        assertEquals(MessageBackupResult(0), phone.check())
        assertEquals(setOf("two"), restorable(a))
    }

    @Test
    fun aChunkThatCannotBeReadDoesNotHoldUpTheSearch() {
        for (now in listOf(true, false)) {
            a.list = null
            a.chunks.clear()
            val phone = phone(A)
            phone.write(message("secret", at = 1), big("m1", 2))
            phone.sync()
            repeat(20) { phone.write(big("m$it", 10L + it)) }
            phone.write(message("reply", at = 50).copy(replyToEventIdHex = "secret", replyPreviewText = "secret"))
            repeat(3) { phone.write(big("late $it", 60L + it)) }
            phone.sync()
            phone.hide("secret")
            phone.memory = BackupMemory()
            val unreadable = phone.bundle.archivedChunkRefs.minBy { it.maxCreatedAtMs }.objectIdHex
            a.broken += unreadable
            repeat(if (now) 1 else 6) { assertTrue(phone.check(now).changesWait) }
            val reply = phone.bundle.archivedChunkRefs.filter { it.objectIdHex != unreadable }.flatMap { ref ->
                RecoveryBackupCrypto.openArchiveChunk(key, "aa".repeat(32), ref.objectIdHex, ref.sha256Hex, a.chunks.getValue(ref.objectIdHex)).messages
            }.single { it.eventIdHex == "reply" }
            assertNull(reply.replyPreviewText)
            // And the last part once it can be read again.
            a.broken.clear()
            phone.sync(now)
            assertTrue(phone.bundle.hiddenInBackup.isEmpty() && restorableMessages(a).none { it.eventIdHex == "secret" })
        }
    }

    @Test
    fun aBackupThatNoServerTakesIsNotedOnce() {
        val phone = phone(A)
        assertNull(phone.bundle.withBackupTried(ended = true, 5))
        val failing = phone.bundle.withBackupTried(ended = false, 5)!!
        assertEquals(5, failing.appState.messageBackupFailsSinceMs)
        assertNull(failing.withBackupTried(ended = false, 9))
        assertEquals(0, failing.withBackupTried(ended = true, 9)!!.appState.messageBackupFailsSinceMs)
        assertEquals(0, failing.withoutMessageBackup(listOf(A), 9).appState.messageBackupFailsSinceMs)
    }

    @Test
    fun aHiddenFileIsLookedForWhenAReplyQuotesItsName() {
        val phone = phone(A)
        phone.write(message("file"), message("other"), message("reply").copy(replyToEventIdHex = "file", replyPreviewText = "taxes.pdf"))
        val looks = { id: String -> phone.bundle.mayBeInBackup("c", id) }
        assertEquals(listOf(true, false, true), listOf(looks("file"), looks("other"), looks("an older one")))
        phone.write(message("file whose reply is in an older page").copy(text = null, fileName = "taxes.pdf"))
        assertTrue(looks("file whose reply is in an older page"))
        phone.commitBundle(phone.bundle.copy(appState = phone.bundle.appState.copy(messageBackupEnabled = false)))
        assertFalse(looks("file"))
    }

    @Test
    fun othersAreLetInBetweenTwoServersAndBetweenDeletions() {
        val phone = phone(A, B)
        repeat(4) { phone.write(big("m$it", it + 1L)) }
        phone.waits = true
        var most = 0
        phone.check { turn ->
            val before = listOf(a.uploads, b.uploads)
            turn()
            most = maxOf(most, minOf(a.uploads - before[0], b.uploads - before[1]))
        }
        assertEquals(0, most, "both servers in one turn")
        assertEquals(restorable(a), restorable(b))
        phone.commitBundle(phone.bundle.withoutMessageBackup(listOf(A, B), PlatformCrypto.nowEpochMillis()))
        val before = a.chunks.size
        phone.sync(now = false)
        assertEquals(before - 1, a.chunks.size)
        phone.waits = false
        phone.sync(now = false)
        assertTrue(a.chunks.isEmpty() && b.chunks.isEmpty())
    }

    /** Messages and calls wait for the lock, and what they change in between counts. */
    @Test
    fun missingMessagesAreFetchedAFewAtATime() {
        val old = phone(A)
        repeat(20) { old.write(big("m$it", it + 1L)) }
        old.sync()
        val refs = old.bundle.archivedChunkRefs
        assertTrue(refs.size > 16)
        // The first ones can't be read, and must not keep the others from being asked for.
        a.broken += refs.take(8).map { it.objectIdHex }
        val new = phone(A)
        new.commitBundle(
            new.bundle.copy(
                archivedChunkRefs = refs, archiveManifestRevision = old.bundle.archiveManifestRevision,
                missingBackupChunks = refs.associate { it.objectIdHex to PlatformCrypto.nowEpochMillis() },
            ),
        )
        new.waits = true
        new.check(now = false)
        assertTrue(new.memory.restoreAsked.size == 1, "somebody waits, so one is enough")
        new.waits = false
        new.check(now = false)
        assertEquals(9, new.memory.restoreAsked.size)
        repeat(3) { new.check(now = false) }
        assertEquals(refs.take(8).map { it.objectIdHex }.toSet(), new.bundle.missingBackupChunks.keys)
        a.broken.clear()
        new.sync()
        assertTrue(new.bundle.missingBackupChunks.isEmpty())
    }

    /** The search for a hidden message packs chunks again, and what is missing here would then be under another name. */
    @Test
    fun missingMessagesArriveBeforeTheirChunkIsPackedAgain() {
        val old = phone(A)
        repeat(20) { n -> old.write(big("m$n", n + 1L).copy(replyToEventIdHex = "hidden", replyPreviewText = "hidden")) }
        old.sync()
        val refs = old.bundle.archivedChunkRefs
        val new = phone(A)
        new.commitBundle(
            new.bundle.copy(
                archivedChunkRefs = refs, archiveManifestRevision = old.bundle.archiveManifestRevision,
                missingBackupChunks = refs.associate { it.objectIdHex to PlatformCrypto.nowEpochMillis() },
                hiddenInBackup = mapOf(backupId("c", "hidden") to 0L),
            ),
        )
        repeat(12) { new.sync(now = false) }
        assertEquals(20, new.bundle.appState.conversations.single().messages.size)
        assertEquals(20, restorable(a).size)
        assertTrue(new.bundle.hiddenInBackup.isEmpty() && restorableMessages(a).all { it.replyPreviewText == null })
    }

    @Test
    fun aLongBackupTakesManyTurns() {
        val phone = phone(A)
        repeat(20) { phone.write(big("m$it", it + 1L)) }
        phone.sync()
        // The second server needs everything.
        phone.use(A, B)
        repeat(20) { phone.write(big("n$it", it + 100L)) }
        var longest = 0
        var turns = 0
        phone.check { turn ->
            val before = a.requests + b.requests
            turn()
            longest = maxOf(longest, a.requests + b.requests - before)
            turns++
            if (turns == 5) phone.write(message("in between", at = 200))
        }
        val all = (0 until 20).flatMap { listOf("m$it", "n$it") }.toSet() + "in between"
        assertEquals(all, restorable(a))
        assertEquals(all, restorable(b))
        assertTrue(longest <= 2 * 8 + 2, "$longest requests in one of $turns turns")

        phone.commitBundle(phone.bundle.withoutMessageBackup(listOf(A, B), PlatformCrypto.nowEpochMillis()))
        longest = 0
        phone.check { turn ->
            val before = a.requests + b.requests
            turn()
            longest = maxOf(longest, a.requests + b.requests - before)
        }
        assertTrue(a.chunks.isEmpty() && b.chunks.isEmpty() && longest <= 10)
    }

    @Test
    fun aBackupThatIsTurnedOffInBetweenStops() {
        val phone = phone(A)
        repeat(20) { phone.write(big("m$it", it + 1L)) }
        var turns = 0
        assertFailsWith<IOException> {
            phone.check { turn ->
                if (turns++ == 4) phone.commitBundle(phone.bundle.withoutMessageBackup(listOf(A), PlatformCrypto.nowEpochMillis()))
                turn()
            }
        }
        phone.memory = BackupMemory()
        phone.sync()
        assertTrue(a.chunks.isEmpty() && a.list == null && phone.bundle.backupCopies.isEmpty())
    }

    @Test
    fun whatWasHiddenDoesNotComeBackFromAServerThatWasAway() {
        val old = phone(A, B)
        old.write(message("hidden", at = 1), message("two", at = 2))
        old.sync()
        a.up = false
        old.hide("hidden")
        old.sync()

        val new = restored(A, B)
        new.write(message("three", at = 3))
        new.sync()
        a.up = true
        new.memory = BackupMemory()
        repeat(2) { new.sync() }
        assertEquals(setOf("two", "three"), restorable(a))
        assertEquals(setOf("two", "three"), restorable(b))
        assertTrue(new.bundle.missingBackupChunks.isEmpty())
    }

    @Test
    fun aServerWithTheOnlyCopyIsNotEmptiedBeforeItWasRead() {
        val old = phone(A)
        repeat(3) { old.write(big("m$it", it.toLong())) }
        old.sync()
        val missing = old.bundle.archivedChunkRefs[1].objectIdHex
        a.broken += missing
        val longAgo = PlatformCrypto.nowEpochMillis() - 60 * 24 * 3_600_000L
        val new = restored(A)
        new.commitBundle(
            new.bundle.copy(archivedMessageEventIds = listOf("m0", "m2"), missingBackupChunks = mapOf(missing to longAgo))
                .withServersLeavingBackup(listOf(A), gone = emptySet(), nowMs = longAgo),
        )
        new.use(B)
        repeat(2) { new.sync() }
        assertTrue(missing in a.chunks)

        a.broken.clear()
        new.memory = BackupMemory()
        repeat(2) { new.sync() }
        assertEquals(setOf("m0", "m1", "m2"), restorable(b))
        assertTrue(a.chunks.isEmpty() && a.list == null, "now it can go")
    }

    @Test
    fun messagesFoundLaterThatCannotBeReadYetAreShownAsMissing() {
        val old = phone(A)
        old.write(message("before", at = 1))
        old.sync()
        a.broken += old.listed()
        val new = phone(A, B)
        new.commitBundle(new.bundle.copy(backupUnchecked = listOf(A)))
        runCatching { new.sync() }
        assertTrue(new.bundle.appState.restoringMessages)
        a.broken.clear()
        new.memory = BackupMemory()
        new.sync()
        assertFalse(new.bundle.appState.restoringMessages)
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
    fun aPageThatIsWrittenAgainInBetweenIsBackedUpOnce() {
        for (duringTheUpload in listOf(true, false)) {
            a.list = null
            a.chunks.clear()
            val phone = phone(A)
            phone.write(big("early", 1))
            phone.sync()
            // It moves to a page together with one that isn't in the backup yet.
            phone.pages["p"] = listOf(big("early", 1), big("old", 2))
            phone.commitBundle(
                phone.bundle.copy(
                    localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("p", 2)))),
                    appState = phone.bundle.appState.copy(conversations = phone.bundle.appState.conversations.map { it.copy(messages = listOf(big("new", 3))) }),
                ),
            )
            val reactions = mapOf("c" to (List(MAX_REACTIONS_APART + 1) { "other $it" } + "old").associateWith { mapOf("bb" to "x") })
            if (duringTheUpload) phone.bundle = phone.bundle.copy(reactionIndex = reactions)
            else {
                a.takesList = false
                assertFailsWith<IOException> { phone.sync() }
                phone.commitBundle(phone.bundle.copy(reactionIndex = reactions))
                a.takesList = true
            }
            repeat(2) { phone.sync() }
            val page = phone.bundle.localHistory.getValue("c").pages.single()
            assertTrue(page.file != "p" && page.inBackup)
            assertEquals(listOf("early", "new", "old"), restorableMessages(a).map { it.eventIdHex }.sorted(), "none is lost, none is there twice")
            val uploads = a.uploads
            phone.write(message("last", at = 4))
            phone.sync()
            assertEquals(uploads + 1, a.uploads)
            assertEquals(4, restorableMessages(a).size)
        }
    }

    @Test
    fun aPageThatCannotBeReadIsBackedUpLater() {
        val phone = phone(A)
        phone.commitBundle(phone.bundle.copy(localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("p", 2))))))
        phone.write(message("new", at = 3))
        assertEquals(MessageBackupResult(1, unreadHistory = true), phone.check())
        assertFalse(phone.bundle.localHistory.getValue("c").pages.single().inBackup)
        phone.pages["p"] = listOf(message("old", at = 1))
        assertEquals(MessageBackupResult(1), phone.check())
        assertEquals(setOf("old", "new"), restorable(a))
    }

    /** The state only has the newest 500. The SDK keeps the rest, which the user may never scroll to. */
    @Test
    fun olderMessagesOfAPrivateChatAreBackedUpBitByBit() {
        val phone = phone(A)
        val all = (1..2_000).map { message("m$it", at = it.toLong()) }
        phone.sdk = all
        phone.commitBundle(
            phone.bundle.copy(
                conversationMeta = mapOf("c" to ConversationCryptoMeta("c", true, "", "", "bb", messageCursor = 2_000, enrollmentComplete = true)),
                archivedMessageEventIds = List(5_000) { "long gone $it" },
            ),
        )
        phone.write(*all.takeLast(500).toTypedArray())
        phone.sdkWorks = false
        phone.sync(now = false)
        assertEquals(500, restorable(a).size)
        assertTrue(phone.bundle.archivedMessageEventIds.size > 5_000, "nothing is forgotten while some couldn't be read")

        phone.sdkWorks = true
        phone.sync(now = false)
        assertTrue(phone.sdkReads <= 8 && restorable(a).size < 1_000, "one sync only does a part")
        repeat(8) { phone.sync(now = false) }
        assertEquals(all.map { it.eventIdHex }.toSet(), restorable(a))
        assertEquals(2_000, restorableMessages(a).size, "none twice")
        assertTrue(phone.bundle.archivedMessageEventIds.size <= 500, "the list of what is in the backup stays short")
        phone.sdkReads = 0
        assertEquals(0, phone.sync())
        assertEquals(0, phone.sdkReads)
    }

    /** A page is only looked at once, and the SDK has the same messages. */
    @Test
    fun whatAPageHadDoesNotComeAgainFromTheSdk() {
        val phone = phone(A)
        val all = (1..400).map { message("m$it", at = it.toLong()) }
        phone.sdk = all
        fun read(count: Int, inPages: Int, sdkUpTo: Long) = phone.commitBundle(
            phone.bundle.copy(
                conversationMeta = mapOf("c" to ConversationCryptoMeta("c", true, "", "", "bb", messageCursor = count.toLong(), enrollmentComplete = true)),
                localHistory = mapOf("c" to (phone.bundle.localHistory["c"] ?: LocalHistory(listOf(HistoryPage("p", inPages.toLong())), sdkUpTo = sdkUpTo))),
                appState = phone.bundle.appState.copy(conversations = phone.bundle.appState.conversations.map { it.copy(messages = all.subList(inPages, count)) }),
            ),
        )
        // An earlier version left the first 20 only in the SDK.
        phone.pages["p"] = all.subList(20, 80)
        read(100, inPages = 80, sdkUpTo = 20)
        repeat(3) { phone.sync(now = false) }
        // So the first chunk is full, and nobody opens it again.
        for (id in listOf("large", "larger")) {
            phone.write(big(id, 1_000))
            phone.sync()
        }
        read(400, inPages = 80, sdkUpTo = 20)
        repeat(12) { phone.sync(now = false) }
        assertEquals((all.map { it.eventIdHex } + "large" + "larger").sorted(), restorableMessages(a).map { it.eventIdHex }.sorted(), "none is lost, none is there twice")
    }

    @Test
    fun theSdkHelpsWithADamagedPage() {
        val phone = phone(A)
        val all = (1..400).map { message("m$it", at = it.toLong()) }
        phone.sdk = all
        phone.commitBundle(
            phone.bundle.copy(
                conversationMeta = mapOf("c" to ConversationCryptoMeta("c", true, "", "", "bb", messageCursor = 400, enrollmentComplete = true)),
                localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("damaged", 100)))),
            ),
        )
        phone.write(*all.drop(100).toTypedArray())
        repeat(12) { phone.sync(now = false) }
        assertEquals(all.map { it.eventIdHex }.sorted(), restorableMessages(a).map { it.eventIdHex }.sorted())
    }

    @Test
    fun olderMessagesThatCannotBeReadAreNoted() {
        val phone = phone(A)
        fun sinceMs() = phone.bundle.appState.olderMessagesUnreadSinceMs
        phone.commitBundle(phone.bundle.copy(localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("p", 2))))))
        phone.write(message("new", at = 3))
        phone.sync(now = false)
        val noted = sinceMs()
        assertTrue(noted > 0L)
        assertEquals(0L, phone.bundle.appState.messageBackupFailsSinceMs, "the rest is in the backup")
        phone.memory = BackupMemory()
        phone.sync(now = false)
        phone.check(now = false, rested = false)
        assertEquals(noted, sinceMs(), "also while nobody looks, and after a restart")
        phone.pages["p"] = listOf(message("old", at = 1))
        phone.sync(now = false)
        assertEquals(0L, sinceMs())
    }

    @Test
    fun chatsThatCannotBeReadDoNotHoldUpTheOthers() {
        val phone = phone(A)
        val chats = List(9) { "chat $it" }
        phone.sdk = (1..300).map { message("m$it", at = it.toLong()) }
        phone.sdkFailsFor += chats.take(8)
        phone.commitBundle(
            phone.bundle.copy(
                conversationMeta = chats.associateWith { ConversationCryptoMeta(it, true, "", "", "bb", messageCursor = 300, enrollmentComplete = true) },
                appState = phone.bundle.appState.copy(conversations = chats.map { BetaConversation(it, it, it, "bb".repeat(32)) }),
            ),
        )
        assertEquals(MessageBackupResult(0, unreadHistory = true), phone.check(), "it ends")
        phone.sync(now = false)
        assertTrue(restorableMessages(a).isNotEmpty() && restorableMessages(a).all { it.conversationId == chats.last() })
        phone.sdkFailsFor.clear()
        repeat(9) { phone.sync(now = false) }
        assertEquals(chats.toSet(), restorableMessages(a).map { it.conversationId }.toSet())
    }

    @Test
    fun theLongestMessagesFitIntoAChunk() {
        val phone = phone(A)
        val half = HaydnEvent.MAX_TEXT_BODY_BYTES / 2
        phone.write(message("quotes", text = "\"\n".repeat(half), at = 1), message("invisible", text = "\u0001".repeat(half) + "\"".repeat(half), at = 2))
        repeat(3) { phone.sync(now = false) }
        assertEquals(mapOf("quotes" to "\"\n".repeat(half), "invisible" to "\"".repeat(half)), restorableMessages(a).associate { it.eventIdHex to it.text })
        assertEquals(MessageBackupResult(0), phone.check())
    }

    @Test
    fun uploadsThatAreCutOffDoNotFillUpTheServer() {
        val phone = phone(A)
        phone.write(big("first", 1))
        phone.sync()
        a.room = 8
        phone.write(*Array(3) { big("m$it", it + 2L) })
        repeat(5) {
            a.takesMore = 2
            assertFailsWith<IOException> { phone.sync(now = false) }
            phone.memory = BackupMemory()
        }
        a.takesMore = Int.MAX_VALUE
        phone.sync(now = false)
        assertEquals(setOf("first", "m0", "m1", "m2"), restorable(a))
    }

    @Test
    fun checkingNowSaysWhichServersWereNotReached() {
        val phone = phone(A, B)
        phone.write(message("one"))
        assertEquals(MessageBackupResult(1, 0), phone.check())
        b.up = false
        assertEquals(MessageBackupResult(0, 1), phone.check())
        a.up = false
        assertFailsWith<IOException> { phone.check() }
    }

    @Test
    fun aGroupMessageThatEveryoneHasByNowIsCorrected() {
        val phone = phone(A)
        phone.write(message("one", at = 1), message("two", at = 2, mine = true).copy(delivery = BetaDeliveryStatus.SENT_TO_SOME))
        phone.sync()
        assertTrue(restorableMessages(a).single { it.eventIdHex == "two" }.sentToSome)
        phone.change("two") { it.copy(delivery = BetaDeliveryStatus.SENT_TO_RELAY) }
        phone.sync()
        assertEquals(listOf("one" to false, "two" to false), restorableMessages(a).map { it.eventIdHex to it.sentToSome })
        assertTrue(phone.bundle.partlySentInBackup.isEmpty())
        val uploads = a.uploads
        phone.sync()
        assertEquals(uploads, a.uploads, "nothing left to do")
    }

    @Test
    fun anEditedOrDeletedMessageIsChangedInTheBackupToo() {
        val phone = phone(A)
        phone.write(message("one", at = 1), message("two", at = 2, mine = true).copy(delivery = BetaDeliveryStatus.SENT_TO_SOME), message("three", at = 3))
        phone.sync()
        fun change(change: MessageChange) = phone.commitBundle(phone.bundle.withWaitingChange("c", change).withChangesMade("c"))
        change(MessageChange("one", atMs = 10, text = "better"))
        change(MessageChange("two", mine = true, atMs = 11, text = "also better"))
        phone.sync()
        assertEquals(listOf("better" to 10L, "also better" to 11L, "three" to null), restorableMessages(a).sortedBy { it.createdAtMs }.map { it.text to it.editedAtMs })
        assertTrue(phone.bundle.partlySentInBackup.isEmpty())
        change(MessageChange("one", atMs = 12))
        repeat(2) { phone.sync() }
        assertEquals(setOf("two", "three"), restorableMessages(a).map { it.eventIdHex }.toSet())
        val uploads = a.uploads
        phone.sync()
        assertEquals(uploads, a.uploads, "nothing left to do")
    }

    /** Nothing else changes once the server is back, so the backup has to remember it. */
    @Test
    fun aCorrectionThatCouldNotBeMadeIsTriedAgain() {
        fun corrected(change: (Phone) -> Unit): List<Pair<String, Boolean>> {
            a.list = null
            a.chunks.clear()
            val phone = phone(A)
            phone.write(message("one", at = 1), message("two", at = 2, mine = true).copy(delivery = BetaDeliveryStatus.SENT_TO_SOME))
            phone.sync()
            phone.memory = BackupMemory()
            change(phone)
            a.broken += a.chunks.keys
            repeat(2) { phone.check(now = false) }
            a.broken.clear()
            phone.check(now = false)
            val revision = a.list!!.first
            repeat(2) { phone.check(now = false) }
            assertEquals(revision, a.list!!.first, "nothing left to do")
            return restorableMessages(a).map { it.eventIdHex to it.sentToSome }
        }
        assertEquals(listOf("one" to false, "two" to false), corrected { it.change("two") { m -> m.copy(delivery = BetaDeliveryStatus.SENT_TO_RELAY) } })
        assertEquals(listOf("two" to true), corrected {
            it.change("one") { m -> m.copy(hiddenLocally = true) }
            it.commitBundle(it.bundle.copy(hiddenInBackup = mapOf("one" to 1L)))
        })
    }

    /** By the time its chunk can be read again, the message has moved to an older page. */
    @Test
    fun aCorrectionWaitsInAnOlderPageToo() {
        val phone = phone(A)
        phone.write(message("one", at = 1), message("two", at = 2, mine = true).copy(delivery = BetaDeliveryStatus.SENT_TO_SOME))
        phone.sync()
        phone.pages["p"] = listOf(message("one", at = 1), message("two", at = 2, mine = true))
        phone.commitBundle(
            phone.bundle.copy(
                localHistory = mapOf("c" to LocalHistory(listOf(HistoryPage("p", 2)))),
                appState = phone.bundle.appState.copy(conversations = phone.bundle.appState.conversations.map { it.copy(messages = emptyList()) }),
            ),
        )
        a.broken += a.chunks.keys
        for (n in 3..5) {
            phone.memory = BackupMemory()
            phone.write(message("$n", at = n.toLong()))
            phone.check(now = false)
        }
        a.broken.clear()
        repeat(2) { phone.check(now = false) }
        assertEquals(listOf("3", "4", "5", "one", "two"), restorableMessages(a).map { it.eventIdHex }.sorted(), "none is there twice")
        assertTrue(restorableMessages(a).none { it.sentToSome })
        assertTrue(phone.bundle.localHistory.getValue("c").pages.single().inBackup && phone.bundle.partlySentInBackup.isEmpty())
    }

    @Test
    fun aQuoteThatDisappearsStaysOutOfTheBackup() {
        val reply = message("reply").copy(replyToEventIdHex = "gone", replyPreviewText = "secret", replyExpiresAtMs = 5)
        assertNull(reply.toArchive("c", emptySet())!!.replyPreviewText)
        assertEquals("secret", reply.copy(replyExpiresAtMs = null).toArchive("c", emptySet())!!.replyPreviewText)
    }

    @Test
    fun missingMessagesAreOnlyGivenUpByTheUser() {
        val old = phone(A)
        repeat(3) { old.write(big("m$it", it.toLong())) }
        old.sync()
        val refs = old.bundle.archivedChunkRefs
        val missing = refs[1].objectIdHex
        a.broken += missing
        val new = phone(A)
        new.commitBundle(
            new.bundle.copy(
                archivedChunkRefs = refs, archiveManifestRevision = old.bundle.archiveManifestRevision, archivedMessageEventIds = listOf("m0", "m2"),
                missingBackupChunks = mapOf(missing to PlatformCrypto.nowEpochMillis() - 60 * 24 * 3_600_000L),
                appState = new.bundle.appState.copy(restoringMessages = true),
            ),
        )
        new.sync()
        assertTrue(new.bundle.appState.restoringMessages, "even after two months")
        assertTrue(missing in new.listed())

        new.commitBundle(new.bundle.withoutMissingChunks())
        new.sync()
        assertFalse(new.bundle.appState.restoringMessages)
        assertEquals(setOf("m0", "m2"), restorable(a))
    }

    @Test
    fun aBackupThatWasTurnedOffIsDeletedHoweverLongTheServerWasAway() {
        val phone = phone(A)
        phone.write(message("one"))
        phone.sync()
        val year = 365 * 24 * 3_600_000L
        phone.commitBundle(phone.bundle.withoutMessageBackup(listOf(A, B), PlatformCrypto.nowEpochMillis() - 2 * year))
        phone.use(A)
        a.up = false
        b.up = false
        phone.sync(now = false)
        assertEquals(setOf(A), phone.bundle.backupCopies.keys, "B isn't used any more and has deleted it itself by now")
        a.up = true
        phone.memory = BackupMemory()
        phone.sync(now = false)
        assertTrue(a.chunks.isEmpty() && a.list == null && phone.bundle.backupCopies.isEmpty())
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
