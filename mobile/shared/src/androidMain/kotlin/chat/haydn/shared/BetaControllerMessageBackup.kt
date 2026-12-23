package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException

/** Chunks to copy or check in one background sync, so messages and calls never wait long. */
private const val CHUNKS_PER_SYNC = 8
private const val COMPACT_ARCHIVE_AT = 48
private const val SMALL_ARCHIVE_CHUNK = 16
private const val SERVER_RETRY_MS = 60_000L
private const val FIRST_RESTORE_RETRY_MS = 30_000L
private const val LONGEST_RESTORE_RETRY_MS = 3_600_000L
private const val DAY_MS = 24 * 3_600_000L
/** A server that was restored from its own backup can miss what it once confirmed. */
private const val LOOK_AGAIN_MS = DAY_MS
/** After this long, a chunk that is still nowhere is given up, and so is deleting from a server that never answers. */
private const val GIVE_UP_RESTORE_MS = 14 * DAY_MS
private const val GIVE_UP_DELETING_MS = 30 * DAY_MS

private fun clean(url: String) = url.trim().trimEnd('/')

/** Only kept while the app runs: when to ask a server again, and what the last chunk holds, so adding to it needs no download. */
internal class BackupMemory {
    val serverRetryAtMs = mutableMapOf<String, Long>()
    val listReadAtMs = mutableMapOf<String, Long>()
    var restoreRetryAtMs = 0L
    var restorePauseMs = FIRST_RESTORE_RETRY_MS
    var lastChunk: Pair<String, List<ArchivedTextMessage>>? = null

    /** Doesn't jump when the user sets the clock. */
    fun nowMs() = System.nanoTime() / 1_000_000L
}

/** One server's side of the message backup. Every call fails when the server doesn't answer. */
internal interface BackupServer {
    suspend fun list(): Pair<Long, ByteArray>?
    /** False if the server already has this list or a newer one. */
    suspend fun putList(revision: Long, sealed: ByteArray): Boolean
    suspend fun deleteList()
    suspend fun chunk(id: String): ByteArray?
    suspend fun putChunk(id: String, sealed: ByteArray)
    suspend fun deleteChunk(id: String)
}

/** What the message backup needs from the rest of the app. */
internal interface BackupPhone {
    val bundle: PersistedBetaBundle
    fun commitBundle(next: PersistedBetaBundle)
    fun server(address: String): BackupServer
    /** Older messages of a chat that aren't in the saved state: a page of its own history, and what the user scrolled to. */
    fun historyPage(conversationId: String, file: String): List<BetaMessage>
    fun loadedOlder(conversationId: String): List<BetaMessage>
    fun timeLabel(ms: Long): String
}

private class ControllerPhone(private val app: AndroidHaydnBetaController, private val slotId: String) : BackupPhone {
    private val servers = mutableMapOf<String, BackupServer>()
    override val bundle get() = app.bundle
    override fun commitBundle(next: PersistedBetaBundle) = app.commitBundle(next)
    override fun server(address: String) = servers.getOrPut(address) { RelayBackupServer(app, address, slotId) }
    override fun historyPage(conversationId: String, file: String) = app.stateStore.readHistoryPage(conversationId, file).orEmpty()
    override fun loadedOlder(conversationId: String) = app.hydratedOlderMessages[conversationId].orEmpty()
    override fun timeLabel(ms: Long) = app.formatTime(ms)
}

private class RelayBackupServer(private val app: AndroidHaydnBetaController, address: String, private val slotId: String) : BackupServer {
    // Only this server is asked, but the request still goes through another one of the user's.
    private val relay = app.relayClientFor(listOf(address), through = app.bundle.appState.relayUrls.ifEmpty { listOf(address) })
    private val slot = "/v1/backup/slots/$slotId"
    private fun chunkPath(id: String) = "/v1/backup/chunks/$id"
    private fun unreachable(): Nothing = throw IOException("The backup server didn’t answer")

    override suspend fun list(): Pair<Long, ByteArray>? {
        var answered = true
        val list = relay.getBackupSlotCandidates(slotId, app.proofSigner("GET", slot), onUnreachable = { answered = false }).firstOrNull()
        return if (answered) list else unreachable()
    }

    override suspend fun putList(revision: Long, sealed: ByteArray): Boolean = try {
        relay.putBackupSlot(slotId, revision, sealed, app.proofSigner("PUT", slot, sealed))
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

    override suspend fun putChunk(id: String, sealed: ByteArray) {
        relay.putBackupChunk(id, sealed, app.proofSigner("PUT", chunkPath(id), sealed))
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
        // Saved first. What can't be deleted now is deleted with a later sync.
        commitBundle(bundle.withoutMessageBackup(app.relayUrls.map(::clean), PlatformCrypto.nowEpochMillis()))
        backupMemory.lastChunk = null
        runCatching { syncRecoveryDirectoryLocked(force = false) }
        runCatching { syncMessageArchiveLocked(now = true) }
        return
    }
    commitBundle(bundle.copy(appState = bundle.appState.copy(messageBackupEnabled = true)))
    runCatching { syncRecoveryDirectoryLocked(force = false) }
    runCatching { syncMessageArchiveLocked() }
}

/** Returns how many messages are newly in the backup. [now] means the user is waiting for it, so everything is done at once. */
internal suspend fun AndroidHaydnBetaController.syncMessageArchiveLocked(now: Boolean = false): Int {
    val app = bundle.appState
    if (!app.isOnboarded || !app.relayConnected) return 0
    if (!app.messageBackupEnabled && bundle.backupCopies.isEmpty()) return 0
    val (dirKey, archiveKey) = checkNotNull(stateStore.readBackupSubkeys(app.meAccountIdHex)) { "The backup keys are missing." }
    dirKey.fill(0)
    try {
        val slotId = bundle.archiveManifestSlotIdHex.ifEmpty { archiveListSlotId(archiveKey) }
        val sync = ArchiveSync(ControllerPhone(this, slotId), archiveKey, slotId, backupMemory, now)
        sync.deleteOldBackups()
        return if (app.messageBackupEnabled) sync.run() else 0
    } finally {
        archiveKey.fill(0)
    }
}

private fun archiveListSlotId(archiveKey: ByteArray) =
    RecoveryBackupCrypto.hmacSha256(archiveKey, "haydn.archive.manifest.slot.v1".encodeToByteArray()).toHexLower()

/** One round of the message backup: catch up with the servers, fetch what a restore missed, then add new messages. */
internal class ArchiveSync(
    private val app: BackupPhone,
    private val archiveKey: ByteArray,
    private val slotId: String,
    private val memory: BackupMemory,
    private val now: Boolean,
) {
    private val account = app.bundle.appState.meAccountIdHex
    private val own = app.bundle.appState.relayUrls.map(::clean).distinct()
    private var chunksLeft = if (now) Int.MAX_VALUE else CHUNKS_PER_SYNC
    /** Chunks that were just made. */
    private val fresh = mutableMapOf<String, ByteArray>()

    private fun time() = PlatformCrypto.nowEpochMillis()

    /** Deletes a backup that was turned off, or that other servers have by now. */
    suspend fun deleteOldBackups() {
        for ((server, copy) in app.bundle.backupCopies) {
            if (!copy.wipe || (server in own && app.bundle.appState.messageBackupEnabled)) continue
            val left = (copy.chunks + copy.unsure).toMutableSet()
            var done = false
            atServer(server) {
                app.server(server).deleteList()
                for (id in left.toList()) {
                    app.server(server).deleteChunk(id)
                    left -= id
                }
                done = true
            }
            if (done || time() - copy.sinceMs > GIVE_UP_DELETING_MS) app.commitBundle(app.bundle.copy(backupCopies = app.bundle.backupCopies - server))
            else if (left.size < copy.chunks.size) app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = left) })
        }
    }

    suspend fun run(): Int {
        for (server in own) if (app.bundle.backupCopies[server]?.wipe == true) {
            // Turned on again before everything was deleted.
            app.commitBundle(app.bundle.withBackupCopy(server) { BackupCopy(unsure = it.chunks) })
        }
        for (server in own) {
            val readAtMs = memory.listReadAtMs[server]
            if (readAtMs == null || memory.nowMs() - readAtMs > LOOK_AGAIN_MS || app.bundle.backupCopies[server]?.revision == null) {
                atServer(server) { readList(server) }
            }
        }
        fetchMissing()
        var added = publish()
        if (app.bundle.pendingBackup == null) added += addNew()
        if (app.bundle.pendingBackup != null) throw IOException("No server has the whole message backup yet")
        tidyUp()
        return added
    }

    /** A server that fails is left alone for a minute. The others go on. */
    private suspend fun atServer(server: String, work: suspend () -> Unit) {
        if (!now && memory.nowMs() < (memory.serverRetryAtMs[server] ?: 0L)) return
        try {
            work()
            memory.serverRetryAtMs.remove(server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            memory.serverRetryAtMs[server] = memory.nowMs() + SERVER_RETRY_MS
        }
    }

    private suspend fun readList(server: String) {
        // The number is only true if the list opens. A server could make up one that leaves no room for the next.
        val stored = app.server(server).list()?.let { (revision, sealed) ->
            runCatching { RecoveryBackupCrypto.openArchiveManifest(archiveKey, account, slotId, revision, sealed) }.getOrNull()
        }
        app.commitBundle(app.bundle.withStoredList(server, stored?.revision ?: 0L, stored?.chunks.orEmpty(), time()))
        memory.listReadAtMs[server] = memory.nowMs()
    }

    /** [gone] means that every server was asked and none has it. */
    private class Found(val bytes: ByteArray?, val gone: Boolean)

    /** Looks for a chunk on [first], then on the user's servers and the ones that are being left. */
    private suspend fun find(ref: ArchiveChunkRef, first: String? = null): Found {
        val id = ref.objectIdHex
        val copies = app.bundle.backupCopies
        val sources = (own + copies.keys.filter { it !in own && copies.getValue(it).wipe.not() })
            .sortedByDescending { id in copies[it]?.chunks.orEmpty() }
        var gone = true
        for (server in (listOfNotNull(first) + sources).distinct()) {
            val answer = runCatching { app.server(server).chunk(id) }.onFailure { if (it is CancellationException) throw it }
            val bytes = answer.getOrNull()
            if (bytes != null && PlatformCrypto.sha256(bytes).toHexLower().equals(ref.sha256Hex, ignoreCase = true)) {
                app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks + id, unsure = it.unsure - id) })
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
        for ((id, sinceMs) in missing) {
            val ref = app.bundle.backupList.firstOrNull { it.objectIdHex == id }
            val found = ref?.let { find(it) }
            val messages = found?.bytes?.let { bytes -> runCatching { open(ref, bytes) }.getOrNull() }
            if (messages == null && ref != null && time() - sinceMs < GIVE_UP_RESTORE_MS) continue
            app.commitBundle(app.bundle.withLateMessages(id, messages.orEmpty()) { app.timeLabel(it) })
        }
        val left = app.bundle.missingBackupChunks.isNotEmpty()
        memory.restorePauseMs = if (left) (memory.restorePauseMs * 2).coerceAtMost(LONGEST_RESTORE_RETRY_MS) else FIRST_RESTORE_RETRY_MS
        memory.restoreRetryAtMs = memory.nowMs() + memory.restorePauseMs
    }

    /** Brings every server up to date, and returns how many messages are safe because of it. */
    private suspend fun publish(): Int {
        if (app.bundle.backupList.isEmpty() && app.bundle.pendingBackup == null) return 0
        var added = 0
        // Twice, because a server can answer with a newer list that has to be merged first.
        repeat(2) {
            for (server in own) {
                if (app.bundle.isBackupCurrentOn(server)) continue
                atServer(server) {
                    if (app.bundle.backupCopies[server]?.revision == null) readList(server)
                    if (!copyChunksTo(server) || app.bundle.isBackupCurrentOn(server)) return@atServer
                    added += putList(server)
                }
            }
            if (app.bundle.pendingBackup == null) return added
        }
        return added
    }

    /** True once [server] has every chunk on the list. */
    private suspend fun copyChunksTo(server: String): Boolean {
        val lost = mutableSetOf<String>()
        for (ref in app.bundle.chunksMissingOn(server)) {
            if (chunksLeft-- <= 0) break
            val id = ref.objectIdHex
            val bytes = fresh[id] ?: find(ref, first = server).let { found ->
                if (found.gone) lost += id
                found.bytes
            } ?: if (id in lost) continue else throw IOException("A part of the backup can’t be reached")
            if (id in app.bundle.backupCopies[server]?.chunks.orEmpty()) continue
            app.server(server).putChunk(id, bytes)
            app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks + id, unsure = it.unsure - id) })
        }
        if (lost.isNotEmpty()) {
            // The messages that are still on this phone go into the backup again.
            val left = app.bundle.backupList.filterNot { it.objectIdHex in lost }
            val ids = left.flatMap { ref -> find(ref).bytes?.let { runCatching { open(ref, it) }.getOrNull() }.orEmpty() }
            app.commitBundle(app.bundle.withoutLostChunks(lost, ids.map { it.eventIdHex }))
        }
        return app.bundle.chunksMissingOn(server).isEmpty()
    }

    private suspend fun putList(server: String): Int {
        val pending = app.bundle.pendingBackup
        val revision = pending?.revision ?: app.bundle.archiveManifestRevision
        val sealed = RecoveryBackupCrypto.sealArchiveManifest(
            archiveKey, account, slotId, ArchiveManifestPayload(revision = revision, updatedAtMs = time(), chunks = app.bundle.backupList),
        )
        if (!app.server(server).putList(revision, sealed)) {
            // It has a newer list, or this one already and the answer got lost.
            readList(server)
            return if (pending != null && app.bundle.pendingBackup == null) pending.messageIds.size else 0
        }
        app.commitBundle(app.bundle.withListOn(server).copy(archiveManifestSlotIdHex = slotId))
        return pending?.messageIds?.size ?: 0
    }

    private suspend fun addNew(): Int {
        val (messages, pages) = unarchivedMessages()
        val hidden = app.bundle.hiddenInBackup
        if (messages.isEmpty() && hidden.isEmpty()) {
            if (pages.isNotEmpty()) app.commitBundle(app.bundle.withPagesInBackup(pages))
            return 0
        }
        // The list of chunks has a fixed size, so fill up the last chunk instead of adding one per sync.
        val refs = app.bundle.archivedChunkRefs
        val toFill = if (refs.size >= COMPACT_ARCHIVE_AT) (refs.filter { it.messageCount < SMALL_ARCHIVE_CHUNK } + refs.last()).distinct()
            else refs.takeLast(1)
        val withHidden = refs.filter { ref -> hidden.values.any { it in ref.minCreatedAtMs..ref.maxCreatedAtMs } }
        val reopened = (toFill + withHidden).distinct().mapNotNull { ref ->
            memory.lastChunk?.takeIf { it.first == ref.objectIdHex }?.let { ref to it.second }
                ?: find(ref).bytes?.let { bytes -> runCatching { ref to open(ref, bytes) }.getOrNull() }
        }
        val plan = planChunks(refs, reopened, messages, hidden.keys)
        val opened = reopened.map { it.first }.toSet()
        val stillHidden = hidden.filterValues { at -> withHidden.any { it !in opened && at in it.minCreatedAtMs..it.maxCreatedAtMs } }
        if (plan.kept == refs && plan.batches.isEmpty()) {
            app.commitBundle(app.bundle.withPagesInBackup(pages).copy(hiddenInBackup = stillHidden))
            return 0
        }
        val new = plan.batches.map { batch ->
            val id = PlatformCrypto.randomBytes(32).toHexLower()
            val (sealed, sha) = RecoveryBackupCrypto.sealArchiveChunk(archiveKey, account, id, ArchiveChunkPayload(messages = batch))
            fresh[id] = sealed
            ArchiveChunkRef(id, sha, batch.size, batch.minOf { it.createdAtMs }, batch.maxOf { it.createdAtMs })
        }
        // Noted before the upload, so nothing is left behind when it is cut off.
        app.commitBundle(own.fold(app.bundle) { next, server -> next.withBackupCopy(server) { it.copy(unsure = it.unsure + new.ids()) } })
        val placed = new.ids().associateWith { mutableSetOf<String>() }
        for (server in own) atServer(server) {
            for ((id, servers) in placed) {
                val sealed = fresh.getValue(id)
                app.server(server).putChunk(id, sealed)
                servers += server
            }
        }
        val uploaded = own.fold(app.bundle) { next, server ->
            val here = placed.filterValues { server in it }.keys
            next.withBackupCopy(server) { it.copy(chunks = it.chunks + here, unsure = it.unsure - here) }
        }
        if (placed.values.any { it.isEmpty() }) {
            app.commitBundle(uploaded)
            throw IOException("Failed to upload encrypted archive chunk")
        }
        app.commitBundle(
            uploaded.copy(
                pendingBackup = PendingBackup(
                    revision = app.bundle.archiveManifestRevision + 1,
                    chunks = plan.kept + new,
                    messageIds = messages.map { it.eventIdHex },
                    pages = pages,
                ),
                hiddenInBackup = stillHidden,
                appState = uploaded.appState.copy(
                    messageBackupKeepsSinceMs = maxOf(uploaded.appState.messageBackupKeepsSinceMs, plan.droppedUntilMs),
                ),
            ),
        )
        new.lastOrNull()?.let { memory.lastChunk = it.objectIdHex to plan.batches.last() }
        return publish()
    }

    private fun unarchivedMessages(): Pair<List<ArchivedTextMessage>, List<String>> {
        val archived = app.bundle.archivedMessageEventIds.toSet()
        val pages = mutableListOf<String>()
        val messages = app.bundle.appState.conversations.filterNot { it.groupOnly }.flatMap { chat ->
            val hidden = app.bundle.hiddenMessageIds(chat.id)
            val older = app.bundle.localHistory[chat.id]?.pages.orEmpty().filterNot { it.inBackup }.flatMap { page ->
                pages += page.file
                app.historyPage(chat.id, page.file)
            }
            val all = (older + app.loadedOlder(chat.id) + chat.messages).distinctBy { it.eventIdHex }
            val disappearing = all.filter { it.expiresAtMs != null }.map { it.eventIdHex }.toSet()
            all.filter { it.eventIdHex !in archived && it.eventIdHex !in hidden }.mapNotNull { it.toArchive(chat.id, disappearing) }
        }
        return messages to pages
    }

    private suspend fun tidyUp() {
        for (server in own) {
            if (!app.bundle.isBackupCurrentOn(server)) continue
            val copy = app.bundle.backupCopies.getValue(server)
            val unused = (copy.chunks + copy.unsure - app.bundle.archivedChunkRefs.ids()).take(if (now) Int.MAX_VALUE else CHUNKS_PER_SYNC)
            if (unused.isEmpty()) continue
            val deleted = mutableSetOf<String>()
            atServer(server) {
                for (id in unused) {
                    app.server(server).deleteChunk(id)
                    deleted += id
                }
            }
            if (deleted.isNotEmpty()) {
                app.commitBundle(app.bundle.withBackupCopy(server) { it.copy(chunks = it.chunks - deleted, unsure = it.unsure - deleted) })
            }
        }
        // Everything is on the user's own servers, so the ones they left can go. A chunk that is still missing may be there.
        if (app.bundle.missingBackupChunks.isNotEmpty() || own.none { app.bundle.isBackupCurrentOn(it) }) return
        val left = app.bundle.backupCopies.filter { (server, copy) -> server !in own && !copy.wipe }
        if (left.isEmpty()) return
        val listed = app.bundle.archivedChunkRefs.ids()
        app.commitBundle(
            left.keys.fold(app.bundle) { next, server ->
                next.withBackupCopy(server) { BackupCopy(chunks = it.chunks + it.unsure + listed, wipe = true, sinceMs = time()) }
            },
        )
    }
}

/** Null for a message that isn't backed up: files, notices, and what is hidden, disappearing or still being sent. */
internal fun BetaMessage.toArchive(conversationId: String, disappearing: Set<String>): ArchivedTextMessage? {
    // Disappearing messages never leave this phone in a backup, not even as a quote.
    if (hiddenLocally || isNotice || expiresAtMs != null) return null
    if (fromMe && (delivery == BetaDeliveryStatus.QUEUED_OFFLINE || delivery == BetaDeliveryStatus.SENDING)) return null
    return ArchivedTextMessage(
        conversationId = conversationId,
        eventIdHex = eventIdHex,
        fromMe = fromMe,
        senderName = senderName,
        text = text?.takeIf { it.isNotBlank() } ?: return null,
        replyToEventIdHex = replyToEventIdHex,
        replyPreviewText = replyPreviewText.takeUnless { replyToEventIdHex in disappearing },
        createdAtMs = createdAtMs,
        notSent = fromMe && (delivery == BetaDeliveryStatus.FAILED || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED),
        sentToSome = fromMe && delivery == BetaDeliveryStatus.SENT_TO_SOME,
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
    delivery = when {
        !fromMe -> null
        notSent -> BetaDeliveryStatus.FAILED
        sentToSome -> BetaDeliveryStatus.SENT_TO_SOME
        else -> BetaDeliveryStatus.SENT_TO_RELAY
    },
)

private fun PersistedBetaBundle.withPagesInBackup(files: List<String>) = copy(
    localHistory = localHistory.mapValues { (_, chat) ->
        chat.copy(pages = chat.pages.map { if (it.file in files) it.copy(inBackup = true) else it })
    },
)

/** Puts messages from the backup into restored chats. A chat that goes on here has its own history. */
internal fun List<BetaConversation>.withArchived(messages: List<BetaMessage>, conversationId: String): List<BetaConversation> {
    val known = firstOrNull { it.id == conversationId }
    if (known != null) {
        if (!known.isReadOnlyArchive || known.isLocalCoppiceBacked) return this
        val merged = known.copy(messages = (known.messages + messages).distinctBy { it.eventIdHex }.sortedBy { it.createdAtMs })
        return map { if (it.id == conversationId) merged else it }
    }
    val sorted = messages.distinctBy { it.eventIdHex }.sortedBy { it.createdAtMs }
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

/** The missing chunk [id] arrived with [messages], or it was given up and there are none. */
internal fun PersistedBetaBundle.withLateMessages(
    id: String,
    messages: List<ArchivedTextMessage>,
    timeLabel: (Long) -> String,
): PersistedBetaBundle {
    val archived = archivedMessageEventIds.toSet()
    val new = messages.filter { it.eventIdHex !in archived }
    val missing = missingBackupChunks - id
    return copy(
        missingBackupChunks = missing,
        archivedMessageEventIds = archivedMessageEventIds + new.map { it.eventIdHex },
        appState = appState.copy(
            conversations = new.groupBy { it.conversationId }.entries.fold(appState.conversations) { chats, (chat, list) ->
                chats.withArchived(list.map { it.toMessage(timeLabel(it.createdAtMs)) }, chat)
            },
            restoringMessages = missing.isNotEmpty(),
        ),
    )
}
