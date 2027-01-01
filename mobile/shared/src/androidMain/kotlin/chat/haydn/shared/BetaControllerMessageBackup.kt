package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Chunks to copy, search or delete in one go, so messages and calls never wait long. */
private const val CHUNKS_PER_SYNC = 8
/** New text in one round. Each round ends with a list on a server, so one that is cut off costs little. */
private const val ROUND_BYTES = 4 * RecoveryBackupCrypto.ARCHIVE_CHUNK_BUCKET_BYTES
private const val SDK_PAGE = 32
private const val SDK_PAGES_PER_ROUND = 8
private const val COMPACT_ARCHIVE_AT = 48
private const val SMALL_ARCHIVE_CHUNK = 16
private const val SERVER_RETRY_MS = 60_000L
/** Between two rounds while there is more to do, and on a slow connection for longer. */
private const val ROUND_PAUSE_MS = 60_000L
private const val LONGEST_ROUND_PAUSE_MS = 10 * 60_000L
private const val FIRST_RESTORE_RETRY_MS = 30_000L
private const val LONGEST_RESTORE_RETRY_MS = 3_600_000L
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS
/** In the background, each chunk comes up once in so many days. */
internal const val CHECK_CHUNKS_IN_DAYS = 40
/** A server that was restored from its own backup can miss what it once confirmed. */
private const val LOOK_AGAIN_MS = DAY_MS
private const val DELETE_DAILY_AFTER_MS = 30 * DAY_MS
/** By then, a server that isn't used any more has deleted the chunks itself. */
private const val CHUNKS_EXPIRE_MS = 366 * DAY_MS

private fun clean(url: String) = url.trim().trimEnd('/')

/** Only kept while the app runs: when to ask a server again, and what the last chunk holds, so adding to it needs no download. */
internal class BackupMemory {
    /** Held while the user waits for a whole backup, which takes many turns. Taken before [AndroidHaydnBetaController.txMutex]. */
    val wholeBackup = Mutex()
    val serverRetryAtMs = mutableMapOf<String, Long>()
    val listReadAtMs = mutableMapOf<String, Long>()
    /** By server, the revision of the list it had last. */
    val listOn = mutableMapOf<String, Long>()
    /** By server, the chunks it took or gave back since its list was read. */
    val chunksSeen = mutableMapOf<String, MutableSet<String>>()
    /** When to ask a server again for chunks that it didn't give back. */
    val chunksRetryAtMs = mutableMapOf<String, Long>()
    /** The same as [serverRetryAtMs] for the contact list. */
    val directoryRetryAtMs = mutableMapOf<String, Long>()
    /** The fingerprint of the contact list, and everything it was made from. */
    var directoryHash: Pair<List<Any>, DirectoryHashes>? = null
    var restoreRetryAtMs = 0L
    var restorePauseMs = FIRST_RESTORE_RETRY_MS
    /** The missing chunks that this round has asked for, over as many syncs as it takes. */
    val restoreAsked = mutableSetOf<String>()
    var lastChunk: Pair<String, List<ArchivedTextMessage>>? = null
    /** Chunks that were just made, for as long as a server still needs them. */
    val fresh = mutableMapOf<String, ByteArray>()
    /** The last round had more to back up than fits into one. */
    var moreWaits = false
    var nextRoundAtMs = 0L
    /** What the last round looked at without finding anything new. */
    var nothingNewIn: List<Any>? = null
    /** The [DraftBackup] that this app signed, and the last chunk with it. Null after the app was started. */
    var signed: AheadBackup? = null
    /** The chat whose older history comes first in the next round. */
    var historyFrom: String? = null
    /** For each hidden message, the chunks that were searched and don't have it. */
    val searchedFor = mutableMapOf<String, Set<String>>()
    /** The messages in each chunk, while a repair goes through all of them. */
    val messagesIn = mutableMapOf<String, List<String>>()
    /** How often each chunk couldn't be read. Those come last in a search, so they don't hold up the others. */
    val unreadable = mutableMapOf<String, Int>()
    /** The last round had new messages, but no room for them, because a part of the backup couldn't be read. */
    var newMessagesWait = false
    /** Servers that had no room for a chunk, until their leftovers are deleted. */
    val full: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Call it before anything else looks at the backup. */
    fun settleDraft(phone: BackupPhone) {
        val draft = phone.bundle.draftBackup ?: return
        val ahead = signed
        signed = null
        when {
            ahead == null -> Unit
            ahead.drop() -> {
                fresh.keys.removeAll(draft.pending.chunks.ids() - phone.bundle.backupList.ids())
                phone.commitBundle(phone.bundle.withoutDraft(neverSent = true))
            }
            ahead.savedOn.isNotEmpty() -> {
                phone.commitBundle(phone.bundle.withDraftSent())
                lastChunk = ahead.lastChunk
            }
            // The servers' lists say what is there.
            else -> listReadAtMs.clear()
        }
    }

    /** Doesn't jump when the user sets the clock. */
    fun nowMs() = System.nanoTime() / 1_000_000L
}

private class DamagedListException(val revision: Long) : IOException("The list of the message backup can’t be opened")

/** One server's side of the message backup. Every call fails when the server doesn't answer. */
internal interface BackupServer {
    suspend fun list(): Pair<Long, ByteArray>?
    /** False if the server already has this list or a newer one. */
    suspend fun putList(revision: Long, sealed: ByteArray): Boolean
    suspend fun deleteList()
    suspend fun chunk(id: String): ByteArray?
    /** False if the server has something else under this name. It never replaces a chunk. */
    suspend fun putChunk(id: String, sealed: ByteArray): Boolean
    /** It took this chunk from a save that was signed ahead. */
    fun took(id: String): Boolean = false
    suspend fun deleteChunk(id: String)
}

/** What the message backup needs from the rest of the app. */
internal interface BackupPhone {
    val bundle: PersistedBetaBundle
    fun commitBundle(next: PersistedBetaBundle)
    fun server(address: String): BackupServer
    /** A page of a chat's own history. Null when it can't be read. */
    fun historyPage(conversationId: String, file: String): List<BetaMessage>?
    /** Up to [limit] messages from the SDK's history after [after], and up to where they go. */
    fun sdkHistory(conversationId: String, after: Long, limit: Int): Pair<List<BetaMessage>, Long>
    fun timeLabel(ms: Long): String
    /** Whether new messages wait for the next save, see [SavePace]. */
    val waits: Boolean
    /** Somebody waits for this turn to end. */
    fun someoneWaits(): Boolean = false
    /** The same, also in the background. */
    fun othersWait(): Boolean = someoneWaits()
    /** No server is asked now. It is only noted what to ask and send later, see [AheadBackup]. */
    val isAhead: Boolean get() = false
    /** What is noted from now on only counts once it is sent, see [DraftBackup]. */
    fun beginsDraft() = Unit
}

private class ControllerPhone(private val app: AndroidHaydnBetaController, private val slotId: String, private val givesWay: Boolean) : BackupPhone {
    private val servers = mutableMapOf<String, BackupServer>()
    private var route = emptyList<Any?>()
    override val bundle get() = app.bundle
    override fun commitBundle(next: PersistedBetaBundle) = app.commitBundle(next)
    override fun server(address: String): BackupServer {
        // Between two turns, the user can change how servers are reached.
        val current = app.bundle.appState.run { listOf(relayUrls, socks5ProxyAddress) }
        if (current != route) servers.clear()
        route = current
        return servers.getOrPut(address) { RelayBackupServer(app, address, slotId, givesWay) }
    }
    override fun historyPage(conversationId: String, file: String) = app.stateStore.readHistoryPage(conversationId, file)
    override fun sdkHistory(conversationId: String, after: Long, limit: Int) = app.fetchCanonicalMessagesRange(
        app.bundle.conversationMeta.getValue(conversationId), app.bundle.appState.conversations.first { it.id == conversationId }, after, limit,
    )
    override fun timeLabel(ms: Long) = app.formatTime(ms)
    override val waits get() = app.laterMs() > 0
    /** In the background, slow requests are cut off instead. */
    override fun someoneWaits() = !givesWay && othersWait()
    override fun othersWait() = app.waitingTurns.get() > 0
}

private class RelayBackupServer(
    private val app: AndroidHaydnBetaController,
    private val server: String,
    private val slotId: String,
    givesWay: Boolean,
) : BackupServer {
    // Only this server is asked, but the request still goes through another one of the user's.
    private val relay = app.relayClientFor(listOf(server), through = app.bundle.appState.relayUrls.ifEmpty { listOf(server) }, givesWay)
    private val slot = "/v1/backup/slots/$slotId"
    private fun chunkPath(id: String) = "/v1/backup/chunks/$id"
    private fun unreachable(): Nothing = throw IOException("The backup server didn’t answer")

    override suspend fun list(): Pair<Long, ByteArray>? {
        var answered = true
        val list = relay.getBackupSlotCandidates(slotId, app.proofSigner("GET", slot), onUnreachable = { answered = false }).firstOrNull()
        return if (answered) list else unreachable()
    }

    override suspend fun putList(revision: Long, sealed: ByteArray): Boolean = try {
        app.aheadMemory.noted(server, slotId, revision, sealed) { relay.putBackupSlot(slotId, revision, sealed, app.proofSigner("PUT", slot, sealed)) }
        true
    } catch (e: IllegalStateException) {
        if (e is CancellationException) throw e
        false
    }

    override suspend fun deleteList() {
        if (!relay.deleteBackupSlot(slotId, app.proofSigner("DELETE", slot))) unreachable()
    }

    override suspend fun chunk(id: String): ByteArray? {
        var answered = true
        val sealed = relay.getBackupChunk(id, app.proofSigner("GET", chunkPath(id)), onUnreachable = { answered = false })
        return if (answered) sealed else unreachable()
    }

    override suspend fun putChunk(id: String, sealed: ByteArray): Boolean = try {
        relay.putBackupChunk(id, sealed, app.proofSigner("PUT", chunkPath(id), sealed))
        true
    } catch (e: IllegalStateException) {
        if (e is CancellationException || e is NotDoneException) throw e
        false
    }

    override suspend fun deleteChunk(id: String) {
        if (!relay.deleteBackupChunk(id, app.proofSigner("DELETE", chunkPath(id)))) unreachable()
    }
}

internal suspend fun AndroidHaydnBetaController.setMessageBackupEnabledLocked(enabled: Boolean) {
    val app = bundle.appState
    require(app.isOnboarded && app.storageInitState == StorageInitState.READY) {
        "Finish setting up your account first."
    }
    if (!enabled) {
        // The servers are asked to delete it after this, or with a later sync.
        commitBundle(bundle.withoutMessageBackup(app.relayUrls.map(::clean), PlatformCrypto.nowEpochMillis()).copy(backupSettingAtMs = CHOSEN_HERE))
        backupMemory.lastChunk = null
        runCatching { syncRecoveryDirectoryLocked(force = false) }
        return
    }
    commitBundle(bundle.copy(backupSettingAtMs = CHOSEN_HERE, appState = bundle.appState.copy(messageBackupEnabled = true)))
    backupMemory.serverRetryAtMs.clear()
    backupMemory.nextRoundAtMs = 0L
    runCatching { syncRecoveryDirectoryLocked(force = false) }
    runCatching { syncMessageArchiveLocked(isSave = true) }
}

/** A part of the message backup, in the background. Without [isSave] it only goes on with what was begun. */
internal suspend fun AndroidHaydnBetaController.syncMessageArchiveLocked(isSave: Boolean = false): MessageBackupResult =
    if (backupMemory.wholeBackup.isLocked) MessageBackupResult(0) else syncMessageArchive(now = false, isSave) { it() }

/** Something of the message backup that can't wait for the next save: a restore, a backup to delete, or more than fits into one. */
internal fun AndroidHaydnBetaController.isBackupBusy(): Boolean = with(bundle) {
    missingBackupChunks.isNotEmpty() || backupMemory.moreWaits || backupCopies.any { (server, copy) ->
        copy.wipe || appState.messageBackupEnabled && appState.relayUrls.none { clean(it) == server }
    }
}

/** The user is waiting for it, so everything is checked and done. Messages and calls go in between, so don't call it while holding the lock. */
internal suspend fun AndroidHaydnBetaController.syncMessageArchiveNow(): MessageBackupResult = withContext(singleWriter) {
    backupMemory.wholeBackup.withLock { syncMessageArchive(now = true) { step -> serializedTx { step() } } }
}

private suspend fun AndroidHaydnBetaController.syncMessageArchive(now: Boolean, isSave: Boolean = false, inTurn: suspend (suspend () -> Unit) -> Unit): MessageBackupResult {
    val app = bundle.appState
    if (!app.isOnboarded || !app.relayConnected) return MessageBackupResult(0)
    if (!app.messageBackupEnabled && bundle.backupCopies.isEmpty()) return MessageBackupResult(0)
    val (dirKey, archiveKey) = checkNotNull(stateStore.readBackupSubkeys(app.meAccountIdHex)) { "The backup keys are missing." }
    dirKey.fill(0)
    try {
        val slotId = bundle.archiveManifestSlotIdHex.ifEmpty { archiveListSlotId(archiveKey) }
        val phone = ControllerPhone(this, slotId, givesWay = !now)
        inTurn { backupMemory.settleDraft(phone) }
        val sync = ArchiveSync(phone, archiveKey, slotId, backupMemory, now, isSave, inTurn)
        sync.deleteOldBackups()
        if (!bundle.appState.messageBackupEnabled) return MessageBackupResult(0)
        return sync.runNoted()
    } finally {
        archiveKey.fill(0)
    }
}

/** A whole save of the message backup, for a time when the phone can be locked. */
internal suspend fun AndroidHaydnBetaController.prepareMessageBackup(): AheadBackup? {
    if (!bundle.appState.messageBackupEnabled || backupMemory.wholeBackup.isLocked) return null
    val (dirKey, archiveKey) = stateStore.readBackupSubkeys(bundle.appState.meAccountIdHex) ?: return null
    dirKey.fill(0)
    return try {
        val slotId = bundle.archiveManifestSlotIdHex.ifEmpty { archiveListSlotId(archiveKey) }
        AheadBackup(ControllerPhone(this, slotId, givesWay = false), slotId, backupMemory, aheadMemory).also { it.prepare(archiveKey) }
    } finally {
        archiveKey.fill(0)
    }
}

internal fun PersistedBetaBundle.unusedChunksOn(server: String): Set<String> =
    if (isBackupCurrentOn(server)) leftoversOn(server) else emptySet()

private fun archiveListSlotId(archiveKey: ByteArray) =
    RecoveryBackupCrypto.hmacSha256(archiveKey, "haydn.archive.manifest.slot.v1".encodeToByteArray()).toHexLower()

/**
 * One round of the message backup: catch up with the servers, fetch what a restore missed, then add new messages.
 * [now] does all of it. Each step is one turn with the lock, so the next one can't rely on what the last one saw.
 *
 * [isSave] is one at the pace of [SavePace]. It always looks the same: without anything new, the last chunk is packed again.
 */
internal class ArchiveSync(
    private val app: BackupPhone,
    private val archiveKey: ByteArray,
    private val slotId: String,
    private val memory: BackupMemory,
    private val now: Boolean,
    private val isSave: Boolean = false,
    private val inTurn: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val account = app.bundle.appState.meAccountIdHex
    private val own get() = app.bundle.appState.relayUrls.map(::clean).distinct()
    /** False while it only deletes old backups. */
    private var adds = false
    private var chunksLeft = CHUNKS_PER_SYNC
    private val failures = mutableMapOf<String, Int>()
    private val fresh get() = memory.fresh
    /** Some older messages on this phone couldn't be read, so they aren't in the backup. */
    private var unreadHistory = false
    /** Something in the backup has to change, but that part of it can't be reached now. */
    private var changesWait = false
    /** A server had no room for new messages. */
    private var noRoom: NotDoneException? = null
    /** A server has the list of the backup, but doesn't give back all of its parts. */
    private var chunksUnchecked = false
    /** A repair stopped to let others in. */
    private var repairGoesOn = false

    private fun time() = PlatformCrypto.nowEpochMillis()

    private suspend fun step(work: suspend () -> Unit) = inTurn {
        val state = app.bundle.appState
        if (state.meAccountIdHex != account || (adds && !state.messageBackupEnabled)) throw IOException("The message backup was turned off")
        work()
    }

    /** Deletes a backup that was turned off, or that other servers have by now. */
    suspend fun deleteOldBackups() {
        for (server in app.bundle.backupCopies.keys) {
            do {
                var more = false
                step { more = deleteOldBackup(server) }
                // In the background all of it is one turn, so the next sync does the rest.
            } while (more && (now || !app.othersWait()))
        }
    }

    /** True if it goes on right away. */
    private suspend fun deleteOldBackup(server: String): Boolean {
        val copy = app.bundle.backupCopies[server] ?: return false
        if (!copy.wipe || (server in own && app.bundle.appState.messageBackupEnabled)) return false
        var all = copy.chunks + copy.unsure
        val left = all.toMutableSet()
        var tried = false
        var answered = false
        atServer(server) {
            tried = true
            val unchecked = server in own && server in app.bundle.backupUnchecked
            val list = try { openList(server) } catch (e: DamagedListException) { if (unchecked) throw e else null }
            if (unchecked) {
                // Only a contact list said that the backup is off. A newer backup means that it was turned on again. While the
                // list can't be opened, nobody knows, so everything stays.
                val writtenAtMs = list?.updatedAtMs ?: 0L
                if (writtenAtMs > app.bundle.backupSettingAtMs) {
                    app.commitBundle(app.bundle.copy(backupSettingAtMs = writtenAtMs, appState = app.bundle.appState.copy(messageBackupEnabled = true)))
                    return@atServer
                }
            }
            // A restore that was cut off, or another phone, leaves some that only the list names.
            val named = list?.chunks.orEmpty().ids() - all
            if (named.isNotEmpty()) {
                all += named
                left += named
                app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(unsure = it.unsure + named) })
            }
            app.server(server).deleteList()
            for (id in all.take(CHUNKS_PER_SYNC)) {
                app.server(server).deleteChunk(id)
                left -= id
                if (app.othersWait()) break
            }
            answered = true
        }
        if (server in own && app.bundle.appState.messageBackupEnabled) return false
        val ageMs = time() - copy.sinceMs
        if (if (answered) left.isEmpty() else server !in own && ageMs > CHUNKS_EXPIRE_MS) {
            app.commitBundle(app.bundle.copy(backupCopies = app.bundle.backupCopies - server).withBackupChecked(server))
            return false
        }
        if (left.size < all.size) app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = left, unsure = emptySet()) })
        if (tried && !answered && ageMs > DELETE_DAILY_AFTER_MS) memory.serverRetryAtMs[server] = memory.nowMs() + DAY_MS
        return answered
    }

    /** [run], with a note since when it fails. */
    suspend fun runNoted(): MessageBackupResult {
        val result = runCatching { run() }
        val failure = result.exceptionOrNull()
        if (failure !is CancellationException && failure !is GaveWayException) inTurn {
            val next = app.bundle.withBackupTried(ended = failure == null && !memory.newMessagesWait, time())
            if (next != null) app.commitBundle(next)
        }
        return result.getOrThrow()
    }

    suspend fun run(): MessageBackupResult {
        adds = true
        for (server in own) step {
            if (app.bundle.backupCopies[server]?.wipe == true) {
                // Turned on again before everything was deleted.
                app.commitBundle(app.bundle.withBackupCopy(server) { BackupCopy(unsure = it.chunks + it.unsure) })
            }
            val readAtMs = memory.listReadAtMs[server]
            if (now || readAtMs == null || memory.nowMs() - readAtMs > LOOK_AGAIN_MS || app.bundle.backupCopies[server]?.revision == null) {
                atServer(server) { readList(server) }
            }
        }
        for (server in own) {
            if (now) checkChunks(server) else checkChunksOfToday(server)
        }
        fetchMissing()
        val wasPending = app.bundle.pendingBackup != null
        var added = publish()
        // The save that was signed before went through.
        if (app.isAhead && wasPending && app.bundle.pendingBackup == null) step {
            app.bundle.withBackupTried(ended = true, time())?.let(app::commitBundle)
            fresh.keys.retainAll(own.flatMapTo(HashSet()) { app.bundle.chunksMissingOn(it).ids() })
        }
        // What an upload that was cut off left behind would fill up the server.
        deleteUnused()
        val knowsLists = !app.isAhead || own.any { it in memory.listReadAtMs }
        val hasNew = (!app.waits || memory.moreWaits) && memory.nowMs() >= memory.nextRoundAtMs && app.bundle.backupSources() != memory.nothingNewIn
        if (now || knowsLists && (isSave || hasNew)) {
            val startMs = memory.nowMs()
            do {
                var hasMore = false
                var stuck = false
                step {
                    val sources = app.bundle.backupSources()
                    if (app.bundle.pendingBackup == null) {
                        // No list that could be read has it.
                        if (app.bundle.draftBackup != null) app.commitBundle(app.bundle.withoutDraft())
                        app.beginsDraft()
                        hasMore = addNew()
                    }
                    memory.moreWaits = hasMore
                    if (app.bundle.pendingBackup != null) return@step
                    // The next round would look at the same messages again.
                    stuck = hasMore && app.bundle.backupSources() == sources
                    if (stuck) unreadHistory = true
                    if (unreadHistory || changesWait) memory.nextRoundAtMs = memory.nowMs() + ROUND_PAUSE_MS
                    else if (!hasMore) memory.nothingNewIn = app.bundle.backupSources()
                }
                if (app.bundle.pendingBackup != null) {
                    added += publish()
                    // Kept only as long as a server still needs them.
                    fresh.keys.retainAll(own.flatMapTo(HashSet()) { app.bundle.chunksMissingOn(it).ids() })
                    if (now) deleteUnused()
                    val tookMs = memory.nowMs() - startMs
                    memory.nextRoundAtMs = memory.nowMs() +
                        if (hasMore) 2 * tookMs else (20 * tookMs).coerceIn(ROUND_PAUSE_MS, LONGEST_ROUND_PAUSE_MS)
                }
                // There was nothing to send, and the user wants to know that.
                if (now && !hasMore && app.bundle.pendingBackup == null && !unreadHistory && !changesWait) step {
                    app.commitBundle(app.bundle.copy(appState = app.bundle.appState.copy(messagesSavedUpToMs = time())))
                }
            } while (now && hasMore && !stuck)
        }
        if (app.bundle.pendingBackup != null) throw noRoom ?: IOException("No server has the whole message backup yet")
        deleteUnused()
        leaveOldServers()
        val notReached = own.count { it in memory.serverRetryAtMs }
        if (now && notReached == own.size) throw IOException("No backup server answered")
        return MessageBackupResult(added, notReached, unreadHistory || chunksUnchecked && !changesWait, changesWait)
    }

    /** Everything that decides whether there is something new to back up. */
    private fun PersistedBetaBundle.backupSources(): List<Any> = listOf(
        appState.conversations, localHistory, hiddenInBackup, partlySentInBackup, archivedMessageEventIds, historyInBackup,
        // A search that goes on past a chunk that can't be read.
        memory.searchedFor.values.sumOf { it.size },
        chunksOverLimit, missingBackupChunks.keys, backupKeepsSince, conversationMeta.mapValues { (_, meta) -> meta.messageCursor to meta.enrollmentComplete },
    )

    /** A server that fails is left alone for a minute. The others go on. */
    private suspend fun atServer(server: String, work: suspend () -> Unit) {
        val leaveAlone = if (now) (failures[server] ?: 0) >= 2 else memory.nowMs() < (memory.serverRetryAtMs[server] ?: 0L)
        if (leaveAlone) return
        try {
            work()
            memory.serverRetryAtMs.remove(server)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GaveWayException) {
            // Messages and calls go first. This isn't the server's fault, but the others would take as long.
            own.forEach { memory.serverRetryAtMs[it] = memory.nowMs() + SERVER_RETRY_MS }
            throw e
        } catch (e: Exception) {
            failures[server] = (failures[server] ?: 0) + 1
            var pauseMs = if (e is DamagedListException || e is NotDoneException) HOUR_MS else SERVER_RETRY_MS
            if (e is NotDoneException) {
                noRoom = e
                memory.full += server
                // The next turn makes room first, see [makeRoom].
                if (!app.bundle.isBackupCurrentOn(server) && app.bundle.isTightOn(server, isFull = true) && isAnotherCurrent(server)) {
                    repairGoesOn = true
                    pauseMs = SERVER_RETRY_MS
                }
            }
            memory.serverRetryAtMs[server] = memory.nowMs() + pauseMs
        }
    }

    /** Null when [server] has none. */
    private suspend fun openList(server: String) = app.server(server).list()?.let { (revision, sealed) ->
        runCatching { RecoveryBackupCrypto.openArchiveManifest(archiveKey, account, slotId, revision, sealed) }
            .getOrElse { throw DamagedListException(revision) }
    }

    /** Returns how many messages turn out to be safe, because the answer to the last upload got lost. */
    private suspend fun readList(server: String): Int {
        val pending = app.bundle.pendingBackup
        var damaged = 0L
        val stored = try {
            openList(server)
        } catch (e: DamagedListException) {
            // What a restore hasn't seen yet can be the only copy, so it is only replaced once it couldn't be opened for a day.
            if (server in app.bundle.backupUnchecked) {
                val sinceMs = app.bundle.backupCopies[server]?.damagedSinceMs?.takeIf { it > 0L } ?: time()
                app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(damagedSinceMs = sinceMs) })
                if (time() - sinceMs < DAY_MS) throw e
                // Its number can be higher than any that this phone would use.
                app.server(server).deleteList()
            } else if (e.revision <= (app.bundle.pendingBackup?.revision ?: app.bundle.archiveManifestRevision)) {
                // This phone knows what was in it, and the server takes no other list with the same number.
                app.server(server).deleteList()
            } else damaged = e.revision
            // That number is only true if the list opens. A server could make up one that leaves no room for the next.
            null
        }
        val next = app.bundle.withStoredList(server, stored, time())
            .withServerSeen(server, time())
        // Usually nothing is new, and every save writes the whole state.
        if (next != app.bundle) app.commitBundle(next)
        memory.listReadAtMs[server] = memory.nowMs()
        memory.listOn[server] = stored?.revision ?: damaged
        memory.chunksSeen.remove(server)
        return if (pending != null && app.bundle.pendingBackup == null) pending.messageIds.size else 0
    }

    /** Whether [server] still has the list that was there last, or another phone replaced it in between. */
    private suspend fun hasSameList(server: String) = memory.listOn[server] == (app.server(server).list()?.first ?: 0L)

    private fun seenOn(server: String) = memory.chunksSeen.getOrPut(server) { mutableSetOf() }

    private suspend fun upload(server: String, id: String, sealed: ByteArray) {
        val there = app.server(server)
        if (!there.putChunk(id, sealed)) {
            // Its copy is damaged, and this one isn't.
            there.deleteChunk(id)
            if (!there.putChunk(id, sealed)) throw IOException("The server didn’t replace a damaged part of the backup")
        }
        seenOn(server) += id
    }

    /** Chunks that [server] is said to have, but that nobody saw there lately. */
    private fun chunksToCheck(server: String) = app.bundle.backupList.filter {
        it.objectIdHex in app.bundle.backupCopies[server]?.chunks.orEmpty() && it.objectIdHex !in seenOn(server)
    }

    /** Reads them, or [some] of them, back, because a server can lose some and still have the list. The next [publish] copies what is missing. */
    private suspend fun checkChunks(server: String, some: List<ArchiveChunkRef>? = null) {
        val unanswered = mutableSetOf<String>()
        // Each could take until the time is up.
        fun next() = if (unanswered.size >= 3 || memory.nowMs() < (memory.serverRetryAtMs[server] ?: 0L)) emptyList()
            else chunksToCheck(server).filter { it.objectIdHex !in unanswered && (some == null || it in some) }.take(CHUNKS_PER_SYNC)
        while (next().isNotEmpty()) {
            step {
                val lost = mutableSetOf<String>()
                for (ref in next()) {
                    val id = ref.objectIdHex
                    val answer = runCatching { app.server(server).chunk(id) }.onFailure { if (it is CancellationException) throw it }
                    if (answer.isFailure) unanswered += id
                    else if (answer.getOrNull()?.let { ref.matches(it) } == true) seenOn(server) += id
                    else lost += id
                    if (unanswered.size >= 3 || app.othersWait()) break
                }
                if (lost.isNotEmpty()) app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks - lost) })
            }
            if (unanswered.isNotEmpty()) {
                chunksUnchecked = true
                memory.chunksRetryAtMs[server] = memory.nowMs() + HOUR_MS
            }
            // In the background all of it is one turn, so the next sync does the rest.
            if (!now) return
        }
    }

    /** In the background, some other chunks each day. The day is saved, because Android can end the app after every sync. */
    private suspend fun checkChunksOfToday(server: String) {
        val today = time() / DAY_MS
        val some = app.bundle.backupList.filterIndexed { i, _ -> (i - today) % CHECK_CHUNKS_IN_DAYS == 0L }
        if (some.isEmpty() || app.bundle.backupCopies[server]?.checkedOnDay == today) return
        if (server in memory.serverRetryAtMs || memory.nowMs() < (memory.chunksRetryAtMs[server] ?: 0L)) return
        checkChunks(server, some)
        if (chunksToCheck(server).none { it in some }) step { app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(checkedOnDay = today) }) }
    }

    private fun ArchiveChunkRef.matches(bytes: ByteArray) = PlatformCrypto.sha256(bytes).toHexLower().equals(sha256Hex, ignoreCase = true)

    /** [gone] means that every server was asked and none has it. */
    private class Found(val bytes: ByteArray?, val gone: Boolean)

    private suspend fun isOn(server: String, ref: ArchiveChunkRef): Boolean {
        val answer = runCatching { app.server(server).chunk(ref.objectIdHex) }.onFailure { if (it is CancellationException) throw it }
        return (answer.getOrNull()?.let { ref.matches(it) } == true).also { if (it) seenOn(server) += ref.objectIdHex }
    }

    /** Looks for a chunk on the user's servers and the ones that are being left. */
    private suspend fun find(ref: ArchiveChunkRef): Found {
        val id = ref.objectIdHex
        val copies = app.bundle.backupCopies
        val sources = (own + copies.keys.filter { it !in own && copies.getValue(it).wipe.not() })
            .sortedByDescending { id in copies[it]?.chunks.orEmpty() }
        var gone = true
        for (server in sources) {
            val answer = runCatching { app.server(server).chunk(id) }.onFailure { if (it is CancellationException) throw it }
            val bytes = answer.getOrNull()
            if (bytes != null && ref.matches(bytes)) {
                if (id !in copies[server]?.chunks.orEmpty()) {
                    app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks + id, unsure = it.unsure - id) })
                }
                return Found(bytes, gone = false)
            }
            if (answer.isFailure && !isGivenUp(server)) gone = false
            if (answer.isSuccess && id in app.bundle.backupCopies[server]?.chunks.orEmpty()) {
                app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks - id) })
            }
        }
        return Found(null, gone)
    }

    private fun isGivenUp(server: String): Boolean {
        val since = if (server in own) app.bundle.serversDownSinceMs[server] else app.bundle.backupCopies[server]?.sinceMs
        return since != null && time() - since > DAY_MS
    }

    private fun open(ref: ArchiveChunkRef, bytes: ByteArray) =
        RecoveryBackupCrypto.openArchiveChunk(archiveKey, account, ref.objectIdHex, ref.sha256Hex, bytes).messages

    /** Gets the messages that a restore couldn't get, however often the app was closed in between. */
    private suspend fun fetchMissing() {
        val missing = app.bundle.missingBackupChunks
        if (missing.isEmpty() || (!now && memory.nowMs() < memory.restoreRetryAtMs)) return
        if (now) memory.restoreAsked.clear()
        for ((asked, id) in (missing.keys - memory.restoreAsked).withIndex()) {
            // In the background all of it is one turn, so the next sync does the rest.
            if (!now && asked > 0 && (asked >= CHUNKS_PER_SYNC || app.othersWait())) return
            memory.restoreAsked += id
            step { fetchMissing(id) }
        }
        memory.restoreAsked.clear()
        val left = app.bundle.missingBackupChunks.isNotEmpty()
        memory.restorePauseMs = if (left) (memory.restorePauseMs * 2).coerceAtMost(LONGEST_RESTORE_RETRY_MS) else FIRST_RESTORE_RETRY_MS
        memory.restoreRetryAtMs = memory.nowMs() + memory.restorePauseMs
    }

    private suspend fun fetchMissing(id: String) {
        if (id !in app.bundle.missingBackupChunks) return
        val ref = (app.bundle.backupList + app.bundle.chunksOverLimit).firstOrNull { it.objectIdHex == id }
        val found = ref?.let { find(it) }
        val messages = found?.bytes?.let { bytes -> runCatching { open(ref, bytes) }.getOrNull() }
        if (messages == null && ref != null) {
            if (found?.gone == true && id in app.bundle.chunksFromOthers) app.commitBundle(app.bundle.withoutMissingChunks(setOf(id)))
            return
        }
        app.commitBundle(app.bundle.withLateMessages(id, messages.orEmpty(), inPages(messages.orEmpty())) { app.timeLabel(it) })
    }

    /** Which of [messages] this phone moved to its history already. */
    private fun inPages(messages: List<ArchivedTextMessage>): Set<Pair<String, String>> =
        messages.groupBy { it.conversationId }.flatMapTo(HashSet()) { (chat, list) ->
            val ids = list.mapTo(HashSet()) { it.eventIdHex }
            val now = app.bundle.chatNamed(chat)
            app.bundle.localHistory[now]?.pages.orEmpty()
                .filter { page -> page.newestAtMs >= list.minOf { it.createdAtMs } }
                .flatMap { app.historyPage(now, it.file).orEmpty() }
                .mapNotNull { message -> (chat to message.eventIdHex).takeIf { message.eventIdHex in ids } }
        }

    /** Brings every server up to date, and returns how many messages are safe because of it. */
    private suspend fun publish(): Int {
        // A list that became empty counts too: another server may still have what the user hid.
        if (app.bundle.backupList.isEmpty() && app.bundle.pendingBackup == null && app.bundle.archiveManifestRevision == 0L) return 0
        var added = 0
        // Twice, because a server can answer with a newer list that has to be merged first.
        repeat(2) {
            // One without enough room comes last, because it needs another one that is up to date.
            for (server in own.sortedWith(compareBy<String>({ keepsItsList(it) }, { app.bundle.isTightOn(it, it in memory.full) }))) {
                if (app.bundle.isBackupCurrentOn(server)) continue
                do {
                    repairGoesOn = false
                    val before = app.bundle.chunksMissingOn(server).size
                    step {
                        if (app.bundle.isBackupCurrentOn(server)) return@step
                        atServer(server) {
                            if (app.bundle.backupCopies[server]?.revision == null || !hasSameList(server)) added += readList(server)
                            if (keepsItsList(server)) {
                                chunksUnchecked = true
                                return@atServer
                            }
                            if (!makeRoom(server)) return@atServer
                            if (!copyChunksTo(server) || app.bundle.isBackupCurrentOn(server)) return@atServer
                            added += putList(server)
                        }
                    }
                    val left = app.bundle.chunksMissingOn(server).size
                } while (now && (repairGoesOn || left != 0 && left != before))
            }
            if (app.bundle.pendingBackup == null) return added
        }
        return added
    }

    private fun isAnotherCurrent(server: String) = own.any { it != server && app.bundle.isBackupCurrentOn(it) }

    /** Whether another of the user's servers has everything, and says right now that it has the newest list. */
    private suspend fun isSafeWithout(server: String) = own.any { other ->
        other != server && app.bundle.isBackupCurrentOn(other) &&
            runCatching { app.server(other).list()?.first }
                .onFailure { if (it is CancellationException || it is GaveWayException) throw it }
                .getOrNull() == app.bundle.archiveManifestRevision
    }

    private fun nextFor(server: String) = app.bundle.chunksMissingOn(server).take(if (now) CHUNKS_PER_SYNC else chunksLeft)

    /**
     * A server that was away for long may not have room for the old backup and the new one. Then it gets the new list first and
     * lets go of what isn't on it, and [copyChunksTo] brings the rest. Until then only another server has all of it, so nothing
     * leaves unless that one is up to date. False if it goes on with another turn.
     */
    private suspend fun makeRoom(server: String): Boolean {
        if (!app.bundle.isTightOn(server, server in memory.full) || !isSafeWithout(server)) return true
        if (app.bundle.backupCopies[server]?.revision != app.bundle.archiveManifestRevision) {
            // [AheadBackup.prepare] does it with the list that is still to come.
            if (app.isAhead) return true
            putList(server)
            // Another phone was faster, and both lists become one first.
            if (app.bundle.pendingBackup != null || app.bundle.backupCopies[server]?.revision != app.bundle.archiveManifestRevision) return false
        }
        return freeRoom(server, nextFor(server).ids(), atLeast = CHUNKS_PER_SYNC).also { if (!it) repairGoesOn = true }
    }

    /** Deletes leftovers until the [coming] chunks fit. While the user waits, a few in each turn. False if more have to go. */
    private suspend fun freeRoom(server: String, coming: Set<String>, atLeast: Int = 0): Boolean {
        val leftovers = app.bundle.leftoversOn(server, coming)
        // Ahead, they are gone by now or only noted.
        val needed = if (app.isAhead || server in memory.full) leftovers.size
            else app.bundle.tooManyOn(server, coming).coerceIn(0, leftovers.size)
        val count = maxOf(needed, atLeast)
        val deleted = deleteChunks(server, leftovers.take(if (now) minOf(count, CHUNKS_PER_SYNC) else count))
        if (deleted < needed) return false
        memory.full -= server
        return true
    }

    /** What is gone is noted even if this is cut off, or the next turn would begin with the same ones. */
    private suspend fun deleteChunks(server: String, ids: List<String>): Int {
        val deleted = mutableSetOf<String>()
        try {
            for (id in ids) {
                app.server(server).deleteChunk(id)
                deleted += id
                if (app.someoneWaits()) break
            }
        } finally {
            if (deleted.isNotEmpty()) app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks - deleted, unsure = it.unsure - deleted) })
        }
        return deleted.size
    }

    /**
     * Only the list on [server] names some chunks that found no room yet. It stays until they are read, and also until they
     * are packed if another server has the new one. After a day without an answer new messages matter more. The chunks stay
     * there even then.
     */
    private fun keepsItsList(server: String): Boolean {
        val copy = app.bundle.backupCopies[server] ?: return false
        val missing = app.bundle.missingBackupChunks
        val named = app.bundle.chunksOverLimit.ids().filter {
            (it in copy.chunks || it in copy.unsure) && time() - (missing[it] ?: time()) < DAY_MS
        }
        if (named.isEmpty()) return false
        return named.any { it in missing } || own.any { it != server && app.bundle.isBackupCurrentOn(it) }
    }

    /** True once [server] has every chunk on the list. */
    private suspend fun copyChunksTo(server: String): Boolean {
        val lost = mutableSetOf<String>()
        val copied = mutableSetOf<String>()
        // Ahead, some arrived while the phone was locked.
        val arrived = app.bundle.chunksMissingOn(server).ids().filterTo(mutableSetOf()) { app.server(server).took(it) }
        if (arrived.isNotEmpty()) {
            seenOn(server) += arrived
            app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks + arrived, unsure = it.unsure - arrived) })
        }
        val wanted = nextFor(server)
        // Noted once before and once after, not for each chunk, because every save writes the whole state.
        val noted = app.bundle.backupCopies[server]?.unsure.orEmpty()
        if (!noted.containsAll(wanted.ids())) app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(unsure = it.unsure + wanted.ids()) })
        if (!now) chunksLeft -= wanted.size
        var later: IOException? = null
        try {
            for (ref in wanted) try {
                val id = ref.objectIdHex
                if (id in noted && id !in fresh && isOn(server, ref)) {
                    copied += id
                    continue
                }
                val bytes = fresh[id] ?: find(ref).let { found ->
                    if (found.gone) lost += id
                    found.bytes
                } ?: if (id in lost) continue else throw IOException("A part of the backup can’t be reached")
                if (id in app.bundle.backupCopies[server]?.chunks.orEmpty()) continue
                upload(server, id, bytes)
                copied += id
                if (app.someoneWaits()) break
            } catch (e: IOException) {
                // Ahead, it was only noted, and the others can be as well.
                if (!app.isAhead) throw e
                later = e
            }
        } finally {
            if (copied.isNotEmpty()) app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks + copied, unsure = it.unsure - copied) })
        }
        later?.let { throw it }
        if (lost.isNotEmpty()) {
            // The messages that are still on this phone go into the backup again. That takes a look at every chunk, so all that are gone are noted at once.
            val failsSinceMs = app.bundle.appState.messageBackupFailsSinceMs
            val all = app.bundle.backupList + app.bundle.chunksOverLimit
            var read = 0
            for (ref in all.sortedByDescending { memory.unreadable[it.objectIdHex] ?: 0 }) {
                val id = ref.objectIdHex
                if (id in lost || id in memory.messagesIn) continue
                if (read > 0 && app.othersWait()) {
                    repairGoesOn = true
                    return false
                }
                val found = find(ref)
                if (found.bytes != null) {
                    read++
                    memory.unreadable -= id
                    memory.messagesIn[id] = runCatching { open(ref, found.bytes) }.getOrNull().orEmpty().map { it.backupId }
                } else if (id !in app.bundle.missingBackupChunks) {
                    if (found.gone) lost += id
                    else {
                        memory.unreadable[id] = (memory.unreadable[id] ?: 0) + 1
                        // Nobody knows what is in it, so its messages would go into the backup twice. That is better than none for days.
                        if (failsSinceMs == 0L || time() - failsSinceMs < DAY_MS) throw IOException("A part of the backup can’t be reached")
                    }
                }
            }
            app.commitBundle(app.bundle.withoutLostChunks(lost, (all.ids() - lost).flatMap { memory.messagesIn[it].orEmpty() }))
            memory.messagesIn.clear()
        }
        return app.bundle.chunksMissingOn(server).isEmpty()
    }

    /** The list for [server] as if all of its chunks had arrived already, to sign it together with them. Null if it keeps its own. */
    fun listAhead(server: String): Pair<Long, ByteArray>? = if (keepsItsList(server)) null else sealList()

    private fun sealList(): Pair<Long, ByteArray> {
        val revision = app.bundle.pendingBackup?.revision ?: app.bundle.archiveManifestRevision
        val complete = app.bundle.backupUnchecked.isEmpty() && app.bundle.chunksOverLimit.isEmpty()
        // Saved first, so this phone always knows its own lists.
        val writer = app.bundle.directoryWriter.ifEmpty { newWriter().also { app.commitBundle(app.bundle.copy(directoryWriter = it)) } }
        // While some chunks find no room, it doesn't stand for the lists that they are from.
        val seen = if (app.bundle.chunksOverLimit.isEmpty()) app.bundle.archiveSeen else emptyMap()
        val sealed = RecoveryBackupCrypto.sealArchiveManifest(
            archiveKey, account, slotId,
            ArchiveManifestPayload(
                revision = revision, updatedAtMs = time(), chunks = app.bundle.backupList, complete = complete,
                completeUpTo = if (complete) 0L else app.bundle.restoredBackupRevision,
                writer = writer, seen = seen.withNewest(mapOf(writer to revision)),
                // The last ones find room first. A single message must not push out a whole chat.
                hidden = (app.bundle.hiddenFromBackup + app.bundle.hiddenInBackup.keys).sortedBy(::isWholeChat),
                replaced = app.bundle.replacedChunks,
            ),
        )
        return revision to sealed
    }

    private suspend fun putList(server: String): Int {
        val pending = app.bundle.pendingBackup
        val (revision, sealed) = sealList()
        if (!app.server(server).putList(revision, sealed)) {
            // It has a newer list, or this one already and the answer got lost.
            return readList(server)
        }
        memory.listOn[server] = revision
        app.commitBundle(app.bundle.withListOn(server).copy(archiveManifestSlotIdHex = slotId))
        return pending?.messageIds?.size ?: 0
    }

    /**
     * Packs the messages. When the backup is full, the chats of whoever has the most let go of their oldest messages first, so
     * nobody can push out what others wrote. Also returns up to when messages had to leave, by chat. Null when a chunk that
     * has to make room can't be read right now: nothing else leaves in its place.
     */
    private suspend fun pack(
        refs: List<ArchiveChunkRef>,
        opened: List<Pair<ArchiveChunkRef, List<ArchivedTextMessage>>>,
        new: List<ArchivedTextMessage>,
        hidden: Set<String>,
        again: ArchiveChunkRef?,
    ): Pair<ChunkPlan, Map<String, Long>>? {
        val reopened = opened.toMutableList()
        val leaving = HashSet<Pair<String, String>>()
        val until = mutableMapOf<String, Long>()
        val texts = app.bundle.backupChunkText.toMutableMap()
        val people = HashMap<String, String>()
        fun whoFills(chat: String) = people.getOrPut(chat) { app.bundle.whoFills(chat) }
        while (true) {
            val plan = planChunks(refs, reopened, new, hidden, leaving, again)
            // A new account has nothing to pack yet, and shouldn't show that.
            if (isSave && plan.batches.isEmpty() && plan.kept.size < MAX_ARCHIVE_CHUNKS) return ChunkPlan(plan.kept, listOf(emptyList())) to until
            if (!plan.isTooBig) return plan to until
            val chunk = plan.oldestOfLargest(texts, ::whoFills)
            if (chunk == null) {
                val (rest, untilMs) = plan.withoutOldest(unread = app.bundle.missingBackupChunks.keys) ?: return null
                return rest to until + (EVERY_CHAT to untilMs)
            }
            val ref = chunk.ref
            // What others wrote in that chunk is packed again.
            val messages = chunk.messages ?: reopened.firstOrNull { it.first == ref }?.second
                ?: find(ref!!).bytes?.let { bytes -> runCatching { open(ref, bytes) }.getOrNull() }?.also { reopened += ref to it }
                ?: return null
            val gone = messages.filter { whoFills(it.conversationId) == chunk.person }
            if (gone.isEmpty()) {
                texts -= ref!!.objectIdHex
                continue
            }
            leaving += gone.map { it.conversationId to it.eventIdHex }
            for (message in gone) until[message.conversationId] = maxOf(until[message.conversationId] ?: 0L, message.createdAtMs)
        }
    }

    /**
     * The smallest chunks that fit into one together. Any two of the others are more than one, so nothing is read twice in vain.
     * The size of a chunk from another phone is only known once it was read.
     */
    private fun toMerge(refs: List<ArchiveChunkRef>): List<ArchiveChunkRef> {
        val bytes = app.bundle.backupChunkBytes
        val readable = refs.filter { it.objectIdHex !in app.bundle.missingBackupChunks && it.objectIdHex !in memory.unreadable }
        val unknown = readable.filter { it.objectIdHex !in bytes && it.messageCount < SMALL_ARCHIVE_CHUNK }
        if (unknown.isNotEmpty()) return unknown.take(CHUNKS_PER_SYNC)
        var room = RecoveryBackupCrypto.ARCHIVE_CHUNK_ROOM
        return readable.filter { it.objectIdHex in bytes }.sortedBy { bytes.getValue(it.objectIdHex) }.take(CHUNKS_PER_SYNC)
            .takeWhile { room -= bytes.getValue(it.objectIdHex); room >= 0 }.takeIf { it.size > 1 }.orEmpty()
    }

    /** Uploads one round of new messages. They count once [publish] put them on a list. True if there are more. */
    private suspend fun addNew(): Boolean {
        changesWait = false
        memory.newMessagesWait = false
        val lookedAtMs = time()
        val found = collectNew()
        noteUnread(lookedAtAll = !found.hasMore)
        val hidden = app.bundle.hiddenInBackup
        val missing = app.bundle.missingBackupChunks
        val (unread, arrived) = app.bundle.chunksOverLimit.partition { it.objectIdHex in missing }
        // A few at a time, so that small chunks are put together before anything has to leave.
        val added = arrived.take((MAX_ARCHIVE_CHUNKS - app.bundle.archivedChunkRefs.size).coerceAtLeast(1))
        if (!isSave && found.messages.isEmpty() && hidden.isEmpty() && found.changed.isEmpty() && added.isEmpty()) {
            if (found.pages.isNotEmpty() || found.history.isNotEmpty() || app.bundle.archivedMessageEventIds.size > 2 * found.ids.size + 1_000) {
                app.commitBundle(app.bundle.withHistoryInBackup(found.pages.keys.toList(), found.history).copy(archivedMessageEventIds = found.ids))
            }
            return found.hasMore
        }
        // The list of chunks has a fixed size, so fill up the last chunk instead of adding one per sync.
        val refs = added + app.bundle.archivedChunkRefs
        val toFill = ((if (refs.size >= COMPACT_ARCHIVE_AT) toMerge(refs) else emptyList()) + refs.takeLast(1)).distinct()
        val withChanges = refs.filter { ref -> found.changed.any { it.createdAtMs in ref.minCreatedAtMs..ref.maxCreatedAtMs } }
        // Every chunk from then on can have the hidden message, or a reply that quotes it.
        memory.searchedFor.keys.retainAll(hidden.keys)
        memory.unreadable.keys.retainAll(refs.ids().toSet())
        fun mayHave(ref: ArchiveChunkRef, id: String, fromMs: Long) =
            ref.maxCreatedAtMs >= fromMs && ref.objectIdHex !in memory.searchedFor[id].orEmpty()
        val toSearch = (unread + refs).filter { ref -> hidden.any { (id, fromMs) -> mayHave(ref, id, fromMs) } }
            .sortedWith(compareBy({ memory.unreadable[it.objectIdHex] ?: 0 }, { it.maxCreatedAtMs }))
        // Packed again before [fetchMissing] had it, a chunk's messages would never show up on this phone.
        val searched = toSearch.filter { it.objectIdHex !in missing }.take(CHUNKS_PER_SYNC)
        val asked = (toFill + withChanges).filter { it.objectIdHex !in missing }.plus(searched).distinct()
        val read = asked.mapNotNull { ref ->
            memory.lastChunk?.takeIf { it.first == ref.objectIdHex }?.let { ref to it.second }
                ?: find(ref).bytes?.let { bytes -> runCatching { ref to open(ref, bytes) }.getOrNull() }
        }
        // It comes later, and then the new messages fit in there.
        if (app.isAhead && read.size < asked.size) throw IOException("A part of the backup is asked for later")
        val opened = read.map { it.first }.toSet()
        for (ref in asked) {
            if (ref in opened) memory.unreadable -= ref.objectIdHex
            else memory.unreadable[ref.objectIdHex] = (memory.unreadable[ref.objectIdHex] ?: 0) + 1
        }
        val reopened = read.filter { (ref, messages) -> ref in toFill || ref in withChanges || messages.hasAny(hidden.keys) }
        fun outOfReach(at: Long) = withChanges.any { it !in opened && at in it.minCreatedAtMs..it.maxCreatedAtMs }
        val corrected = found.changed.filterNot { outOfReach(it.createdAtMs) }
        // A page is read again until all of its corrections are made.
        val pages = found.pages.filterValues { changed -> changed.none { outOfReach(it.createdAtMs) } }.keys.toList()
        val packed = pack(refs, reopened, found.messages + corrected, hidden.keys, again = refs.lastOrNull()?.takeIf { isSave })
        if (packed == null) {
            unreadHistory = true
            memory.newMessagesWait = found.messages.isNotEmpty()
            changesWait = memory.newMessagesWait || hidden.isNotEmpty() || found.changed.isNotEmpty()
            return false
        }
        val (plan, until) = packed
        val notOpened = toSearch.filter { it !in opened }
        // The next search goes on where this one ended, also after a restart.
        val stillHidden = buildMap {
            // Those that still wait for room are searched once they are on the list.
            val later = (notOpened + arrived.drop(added.size)).sortedBy { it.maxCreatedAtMs }
            for ((id, fromMs) in hidden) later.firstOrNull { mayHave(it, id, fromMs) }?.let { put(id, it.maxCreatedAtMs) }
        }
        val searchedNow = (opened - reopened.map { it.first }.toSet()).map { it.objectIdHex }
        for (id in stillHidden.keys) memory.searchedFor[id] = memory.searchedFor[id].orEmpty() + searchedNow
        val hiddenFromBackup = app.bundle.hiddenFromBackup + (hidden.keys - stillHidden.keys)
        val hasMore = found.hasMore || added.size < arrived.size || notOpened.any { it !in searched && it.objectIdHex !in memory.unreadable && it.objectIdHex !in missing }
        changesWait = stillHidden.isNotEmpty() || corrected.size < found.changed.size
        val settled = corrected.ids() + corrected.map { it.eventIdHex }
        val partlySent = found.partlySent - settled - found.messages.ids()
        val sizes = app.bundle.backupChunkBytes + read.associate { (ref, messages) -> ref.objectIdHex to RecoveryBackupCrypto.messageBytes(messages) }
        if (added.isEmpty() && plan.kept == refs && plan.batches.isEmpty()) {
            val next = app.bundle.withHistoryInBackup(pages, found.history).withMessagesLeaving(until)
                // Messages that are too long for a chunk don't come up again.
                .copy(
                    hiddenInBackup = stillHidden, hiddenFromBackup = hiddenFromBackup, partlySentInBackup = partlySent,
                    archivedMessageEventIds = found.ids + found.messages.ids(), backupChunkBytes = sizes,
                )
            // While a chunk can't be read, this comes back every minute with nothing new.
            if (next != app.bundle) app.commitBundle(next)
            return hasMore
        }
        val new = plan.batches.map { batch ->
            val id = PlatformCrypto.randomBytes(32).toHexLower()
            val (sealed, sha) = RecoveryBackupCrypto.sealArchiveChunk(archiveKey, account, id, ArchiveChunkPayload(messages = batch))
            fresh[id] = sealed
            ArchiveChunkRef(id, sha, batch.size, batch.minOfOrNull { it.createdAtMs } ?: 0L, batch.maxOfOrNull { it.createdAtMs } ?: 0L)
        }
        // Noted before the upload, so nothing is left behind when it is cut off.
        app.commitBundle(own.fold(app.bundle) { next, server -> next.withBackupCopy(server) { it.copy(unsure = it.unsure + new.ids()) } })
        val placed = new.ids().associateWith { mutableSetOf<String>() }
        // Ahead, [publish] sends them once they are on the list that is still to come.
        for (server in own) {
            if (app.isAhead) break
            // One server is enough to go on. The others get it in turns of their own.
            if (app.someoneWaits() && placed.values.none { it.isEmpty() }) break
            val isCurrent = app.bundle.isBackupCurrentOn(server)
            // [publish] brings them, after it made room for the rest as well.
            val needs = app.bundle.chunksMissingOn(server).ids() + new.ids()
            if (!isCurrent && app.bundle.tooManyOn(server, needs) > 0 && isAnotherCurrent(server)) continue
            atServer(server) {
                if (isCurrent) freeRoom(server, new.ids())
                for ((id, servers) in placed) {
                    val sealed = fresh.getValue(id)
                    upload(server, id, sealed)
                    servers += server
                }
            }
        }
        val uploaded = own.fold(app.bundle) { next, server ->
            val here = placed.filterValues { server in it }.keys
            next.withBackupCopy(server) { it.copy(chunks = it.chunks + here, unsure = it.unsure - here) }
        }
        if (!app.isAhead && placed.values.any { it.isEmpty() }) {
            app.commitBundle(uploaded)
            throw IOException("Failed to upload encrypted archive chunk")
        }
        val kept = plan.kept.ids()
        val over = app.bundle.chunksOverLimit.ids()
        val chunkText = plan.batches.zip(new) { batch, ref -> ref.objectIdHex to batch.textByChat() }
        val chunkBytes = plan.batches.zip(new) { batch, ref -> ref.objectIdHex to RecoveryBackupCrypto.messageBytes(batch) }
        // In a full backup, some of the new ones can be among the oldest, which have to leave.
        val packedIds = plan.batches.flatMapTo(HashSet()) { batch -> batch.map { it.backupId } }
        val (stay, leave) = found.messages.map { it.backupId }.partition { it in packedIds }
        app.commitBundle(
            uploaded.withMessagesLeaving(until).withReplaced(refs.ids() - kept).copy(
                pendingBackup = PendingBackup(
                    revision = app.bundle.archiveManifestRevision + 1,
                    chunks = plan.kept + new,
                    messageIds = stay,
                    pages = pages,
                    history = found.history,
                    // Older ones that couldn't be read, or that come with the next round, aren't in it.
                    upToMs = if (hasMore || unreadHistory || changesWait) 0L else lookedAtMs,
                ),
                archivedMessageEventIds = found.ids + leave,
                hiddenInBackup = stillHidden,
                hiddenFromBackup = hiddenFromBackup,
                partlySentInBackup = partlySent,
                chunksOverLimit = app.bundle.chunksOverLimit - added.toSet(),
                backupChunkText = uploaded.backupChunkText.filterKeys { it in kept || it in over } + chunkText,
                backupChunkBytes = sizes.filterKeys { it in kept || it in over } + chunkBytes,
            ),
        )
        new.lastOrNull()?.let { memory.lastChunk = it.objectIdHex to plan.batches.last() }
        return hasMore
    }

    /** Whether [collectNew] couldn't read something. After one that didn't get to everything, nobody knows if the rest is fine again. */
    private fun noteUnread(lookedAtAll: Boolean) {
        val state = app.bundle.appState
        val before = state.olderMessagesUnreadSinceMs
        val sinceMs = if (unreadHistory) before.takeIf { it > 0L } ?: time() else if (lookedAtAll) 0L else before
        if (sinceMs != before) app.commitBundle(app.bundle.copy(appState = state.copy(olderMessagesUnreadSinceMs = sinceMs)))
    }

    private fun List<ArchivedTextMessage>.ids() = map { it.backupId }.toSet()

    private class NewMessages(
        val messages: List<ArchivedTextMessage>,
        /** Group messages that some members got only after they were backed up. */
        val changed: List<ArchivedTextMessage>,
        /** The pages that were read, by [HistoryPage.name], each with what is [changed] in it. */
        val pages: Map<String, List<ArchivedTextMessage>>,
        val history: Map<String, Long>,
        /** The parts of [PersistedBetaBundle.archivedMessageEventIds] and partlySentInBackup that are still needed. */
        val ids: List<String>,
        val partlySent: Set<String>,
        val hasMore: Boolean,
    )

    /** Text that isn't in the backup yet, up to [ROUND_BYTES]: from the state, then from older pages, then from the SDK. */
    private fun collectNew(): NewMessages {
        val bundle = app.bundle
        val archived = bundle.archivedMessageEventIds.toHashSet()
        val changed = mutableListOf<ArchivedTextMessage>()
        val found = LinkedHashMap<Pair<String, String>, ArchivedTextMessage>()
        val pages = mutableMapOf<String, List<ArchivedTextMessage>>()
        /** Messages that the next rounds will come across again. */
        val stillRead = HashSet<String>()
        val history = mutableMapOf<String, Long>()
        val chats = bundle.appState.conversations
        val left = bundle.backupKeepsSince
        // Also what another phone hid.
        val takenOut = (bundle.hiddenFromBackup + bundle.hiddenInBackup.keys).groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
        unreadHistory = false
        var room = ROUND_BYTES
        var hasMore = false
        var allRead = true
        val withDamagedPage = HashSet<String>()

        fun add(chat: BetaConversation, messages: List<BetaMessage>, cut: Boolean = false) {
            val name = bundle.nameOf(chat.id)
            val tag = backupChat(name)
            val hidden = bundle.hiddenMessageIds(chat.id) + takenOut[tag].orEmpty()
            // What a full backup let go of doesn't come back.
            val leftUntilMs = maxOf(left[EVERY_CHAT] ?: 0L, left[name] ?: 0L).takeIf { it > 0 } ?: Long.MIN_VALUE
            // Nothing that disappears or is hidden goes into the backup, not even as a quote.
            val unquotable = messages.filter { it.expiresAtMs != null || it.hiddenLocally }.mapTo(HashSet(hidden)) { it.eventIdHex }
            val times = (chat.messages + messages).associate { it.eventIdHex to it.createdAtMs }
            for (message in messages) {
                val id = message.eventIdHex
                if (id in hidden || (chat.id to id) in found || message.createdAtMs <= leftUntilMs) continue
                val backupId = "$tag:$id"
                val isArchived = backupId in archived || id in archived
                if (isArchived && backupId !in bundle.partlySentInBackup && id !in bundle.partlySentInBackup) continue
                val entry = message.toArchive(name, unquotable)?.let { entry ->
                    // The clock of its sender is so wrong that hiding the original later wouldn't find the quote.
                    val farBehind = entry.replyToEventIdHex?.let { times[it] }?.let { entry.createdAtMs < hiddenFrom(it) } == true
                    if (farBehind) entry.copy(replyPreviewText = null) else entry
                } ?: continue
                if (isArchived) {
                    changed += entry
                    continue
                }
                if (cut && room <= 0) {
                    hasMore = true
                    return
                }
                found[chat.id to id] = entry
                room -= entry.text.length + 300
            }
        }

        for (chat in chats) add(chat, chat.messages, cut = true)
        for (chat in chats) for (page in bundle.localHistory[chat.id]?.pages.orEmpty()) {
            if (page.inBackup) continue
            if (room <= 0) {
                hasMore = true
                break
            }
            val messages = app.historyPage(chat.id, page.file)
            if (messages == null) {
                allRead = false
                unreadHistory = true
                withDamagedPage += chat.id
            } else {
                val before = changed.size
                add(chat, messages)
                pages[page.name] = changed.drop(before)
                if (changed.size > before) for (message in messages) {
                    stillRead += message.eventIdHex
                    stillRead += backupId(bundle.nameOf(chat.id), message.eventIdHex)
                }
            }
        }
        var reads = SDK_PAGES_PER_ROUND
        // Goes on where the last round stopped, so chats that can't be read don't keep the others waiting.
        val first = chats.indexOfFirst { it.id == memory.historyFrom }.coerceAtLeast(0)
        // Everything is in the state or in a page, so it was looked at above. Only from a damaged page, the SDK may have it.
        history@ for (chat in (chats.drop(first) + chats.take(first)).filter { it.id in withDamagedPage }) {
            val meta = bundle.conversationMeta[chat.id]?.takeIf { it.enrollmentComplete } ?: continue
            // Backed up once they are sent, so the reading waits in front of them.
            val underway = chat.messages.filter { it.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || it.delivery == BetaDeliveryStatus.SENDING }
                .mapTo(HashSet()) { it.eventIdHex }
            val inState = chat.messages.mapTo(HashSet()) { it.eventIdHex }
            var at = bundle.historyInBackup[chat.id] ?: 0L
            while (at < meta.messageCursor) {
                if (room <= 0 || reads-- <= 0) {
                    hasMore = true
                    memory.historyFrom = chat.id
                    break@history
                }
                val (messages, next) = try {
                    app.sdkHistory(chat.id, at, SDK_PAGE)
                } catch (_: Exception) {
                    allRead = false
                    unreadHistory = true
                    break
                }
                if (messages.any { it.eventIdHex in underway }) {
                    allRead = false
                    break
                }
                if (next <= at) break
                add(chat, messages.filterNot { it.eventIdHex in inState })
                at = next
                history[chat.id] = at
            }
        }
        for (chat in chats) {
            val tag = backupChat(bundle.nameOf(chat.id))
            for (message in chat.messages) {
                stillRead += message.eventIdHex
                stillRead += "$tag:${message.eventIdHex}"
            }
        }
        fun needed(id: String) = hasMore || !allRead || id in stillRead
        return NewMessages(
            found.values.toList(), changed, pages, history,
            bundle.archivedMessageEventIds.filter(::needed), bundle.partlySentInBackup.filterTo(HashSet(), ::needed), hasMore,
        )
    }

    private suspend fun deleteUnused() {
        for (server in own) {
            do {
                var more = false
                step { more = deleteUnusedOn(server) }
            } while (now && more)
        }
    }

    /** True if it can go on. */
    private suspend fun deleteUnusedOn(server: String): Boolean {
        val unused = app.bundle.unusedChunksOn(server)
        if (unused.isEmpty()) return false
        var deleted = 0
        atServer(server) { deleted = deleteChunks(server, unused.take(CHUNKS_PER_SYNC)) }
        return deleted in 1 until unused.size
    }

    /** Once everything is on the user's own servers, the ones they left can go. */
    private suspend fun leaveOldServers() {
        fun left() = app.bundle.backupCopies.filter { (server, copy) -> server !in own && !copy.wipe }.keys
        fun hasAll(server: String) = app.bundle.isBackupCurrentOn(server) && chunksToCheck(server).isEmpty()
        // One of them may have the only copy of what is missing. They stay until it is found, or until the user stops waiting.
        fun needed() = app.bundle.missingBackupChunks.isNotEmpty() || app.bundle.chunksOverLimit.isNotEmpty()
        if (left().isEmpty() || needed()) return
        for (server in own) {
            if (own.any(::hasAll)) break
            if (app.bundle.isBackupCurrentOn(server)) checkChunks(server)
        }
        step {
            if (needed() || own.none(::hasAll)) return@step
            val listed = app.bundle.archivedChunkRefs.ids()
            app.commitBundle(
                left().fold(app.bundle) { next, server ->
                    next.withBackupCopy(server) { BackupCopy(chunks = it.chunks + it.unsure + listed, wipe = true, sinceMs = time()) }
                },
            )
        }
    }
}

/** Null for a message that isn't backed up: files, notices, and what is hidden, disappearing or still being sent. */
internal fun BetaMessage.toArchive(conversationId: String, disappearing: Set<String>): ArchivedTextMessage? {
    // Disappearing messages never leave this phone in a backup, not even as a quote.
    if (hiddenLocally || isNotice || viewOnce || expiresAtMs != null) return null
    if (fromMe && (delivery == BetaDeliveryStatus.QUEUED_OFFLINE || delivery == BetaDeliveryStatus.SENDING)) return null
    return ArchivedTextMessage(
        conversationId = conversationId,
        eventIdHex = eventIdHex,
        fromMe = fromMe,
        senderName = senderName,
        // Written out, each invisible control character takes six, and the longest message has to fit into a chunk.
        text = text?.filterNot { it < ' ' && it !in "\n\r\t" }?.takeIf { it.isNotBlank() } ?: return null,
        replyToEventIdHex = replyToEventIdHex,
        replyPreviewText = replyPreviewText.takeUnless { replyToEventIdHex in disappearing || replyExpiresAtMs != null },
        createdAtMs = createdAtMs,
        notSent = fromMe && (delivery == BetaDeliveryStatus.FAILED || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED),
        editedAtMs = editedAtMs,
    )
}

internal fun ArchivedTextMessage.toMessage(timeLabel: String) = BetaMessage(
    eventIdHex = eventIdHex,
    fromMe = fromMe,
    senderName = senderName,
    text = text,
    replyToEventIdHex = replyToEventIdHex,
    replyPreviewText = replyPreviewText,
    createdAtMs = createdAtMs,
    timeLabel = timeLabel,
    editedAtMs = editedAtMs,
    delivery = when {
        !fromMe -> null
        notSent -> BetaDeliveryStatus.FAILED
        else -> BetaDeliveryStatus.SENT_TO_RELAY
    },
)

private fun List<BetaMessage>.lastEdited() = sortedByDescending { it.editedAtMs ?: 0L }.distinctBy { it.eventIdHex }

/** Puts messages from the backup into restored chats. Another chat has its own history, unless it [wentOn] after a restore. */
internal fun List<BetaConversation>.withArchived(messages: List<BetaMessage>, conversationId: String, wentOn: Boolean = false): List<BetaConversation> {
    if (conversationId == NOTES_CHAT) {
        // It goes on here, and has nobody who could send it again.
        val notes = firstOrNull { it.isNotes } ?: notesChat()
        val merged = notes.copy(messages = (notes.messages + messages).lastEdited().sortedBy { it.createdAtMs })
        return if (notes in this) map { if (it.isNotes) merged else it } else this + merged
    }
    val known = firstOrNull { it.id == conversationId }
    if (known != null) {
        if (!wentOn && (!known.isReadOnlyArchive || known.isLocalCoppiceBacked)) return this
        val merged = known.copy(messages = (known.messages + messages).lastEdited().sortedBy { it.createdAtMs })
        return map { if (it.id == conversationId) merged else it }
    }
    val sorted = messages.lastEdited().sortedBy { it.createdAtMs }
    return this + BetaConversation(
        id = conversationId,
        title = sorted.firstOrNull { !it.fromMe && !it.senderName.isNullOrBlank() }?.senderName ?: "Restored chat",
        coppiceGroupIdHex = conversationId,
        peerAccountIdHex = "",
        messages = sorted,
        isLocalCoppiceBacked = false,
        isReadOnlyArchive = true,
    )
}

/** The missing chunk [id] arrived with [messages], or it isn't on the list any more and there are none. Those [inPages] are here already. */
internal fun PersistedBetaBundle.withLateMessages(
    id: String,
    messages: List<ArchivedTextMessage>,
    inPages: Set<Pair<String, String>> = emptySet(),
    timeLabel: (Long) -> String,
): PersistedBetaBundle {
    val archived = archivedMessageEventIds.toSet()
    val new = messages.without(hiddenInBackup.keys + hiddenFromBackup).filter {
        it.eventIdHex !in archived && it.backupId !in archived && it.conversationId to it.eventIdHex !in inPages
    }
    val next = notMissing(setOf(id))
    return next.copy(
        archivedMessageEventIds = archivedMessageEventIds + new.map { it.backupId },
        backupChunkText = backupChunkText + (id to messages.textByChat()),
        backupChunkBytes = backupChunkBytes + (id to RecoveryBackupCrypto.messageBytes(messages)),
        appState = appState.copy(
            conversations = new.groupBy { it.conversationId }.entries.fold(appState.conversations) { chats, (chat, list) ->
                val now = chatNamed(chat)
                chats.withArchived(list.map { it.toMessage(timeLabel(it.createdAtMs)) }, now, wentOn = now in firstIds || now in smallGroups)
            },
            restoringMessages = next.missingBackupChunks.isNotEmpty(),
        ),
    )
}
