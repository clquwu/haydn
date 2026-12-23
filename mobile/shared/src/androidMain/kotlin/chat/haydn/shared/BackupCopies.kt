package chat.haydn.shared

import kotlinx.serialization.Serializable

/*
 * The message backup is a list of encrypted chunks. Each server can only give back what it holds itself, so the app
 * remembers which server has which chunk, and a server only gets the list once it has every chunk on it.
 */

/** The list of chunks has a fixed size and holds about 67. */
internal const val MAX_ARCHIVE_CHUNKS = 64

@Serializable
data class BackupCopy(
    /** Chunks the server said it has. */
    val chunks: Set<String> = emptySet(),
    /** Chunks it may have: an upload that was cut off, or ones only an older list names. */
    val unsure: Set<String> = emptySet(),
    /** The list it has. 0 is none or an older one, null means it has to be asked first. */
    val revision: Long? = null,
    /** The backup was turned off or moved away, so everything there is to be deleted. */
    val wipe: Boolean = false,
    /** When the user took the server off the list, or when the deletion began. */
    val sinceMs: Long = 0L,
)

/** A new list that no server has confirmed yet. Until then the old one counts. */
@Serializable
data class PendingBackup(
    val revision: Long,
    val chunks: List<ArchiveChunkRef>,
    val messageIds: List<String> = emptyList(),
    /** Files of [LocalHistory] that are in the backup with this list. */
    val pages: List<String> = emptyList(),
    /** By chat, up to which SDK message its older history is in the backup with this list. */
    val history: Map<String, Long> = emptyMap(),
)

internal val PersistedBetaBundle.backupList: List<ArchiveChunkRef>
    get() = pendingBackup?.chunks ?: archivedChunkRefs

internal fun List<ArchiveChunkRef>.ids(): Set<String> = mapTo(LinkedHashSet()) { it.objectIdHex }

internal fun PersistedBetaBundle.withBackupCopy(server: String, change: (BackupCopy) -> BackupCopy) =
    copy(backupCopies = backupCopies + (server to change(backupCopies[server] ?: BackupCopy())))

/** Chunks on the list that [server] still needs. One that a restore couldn't get anywhere yet doesn't hold it up. */
internal fun PersistedBetaBundle.chunksMissingOn(server: String): List<ArchiveChunkRef> {
    val there = backupCopies[server]?.chunks.orEmpty()
    return backupList.filter { it.objectIdHex !in there && it.objectIdHex !in missingBackupChunks }
}

internal fun PersistedBetaBundle.isBackupCurrentOn(server: String): Boolean =
    pendingBackup == null && backupCopies[server]?.let { it.revision == archiveManifestRevision && !it.wipe } == true &&
        chunksMissingOn(server).isEmpty()

/** [server] has the newest list and everything on it. The first one to say so makes the new list count. */
internal fun PersistedBetaBundle.withListOn(server: String): PersistedBetaBundle {
    val pending = pendingBackup
    val current = if (pending == null) this else copy(
        archivedChunkRefs = pending.chunks,
        archiveManifestRevision = pending.revision,
        archivedMessageEventIds = (archivedMessageEventIds + pending.messageIds).distinct(),
        pendingBackup = null,
    ).withHistoryInBackup(pending.pages, pending.history)
    return current.withBackupCopy(server) { it.copy(revision = current.archiveManifestRevision) }
        .copy(backupUnchecked = backupUnchecked - server)
}

internal fun PersistedBetaBundle.withHistoryInBackup(files: List<String>, history: Map<String, Long>) = copy(
    localHistory = localHistory.mapValues { (_, chat) ->
        chat.copy(pages = chat.pages.map { if (it.file in files) it.copy(inBackup = true) else it })
    },
    historyInBackup = historyInBackup + history,
)

/** The user no longer waits for the messages that a restore couldn't get. */
internal fun PersistedBetaBundle.withoutMissingChunks(): PersistedBetaBundle {
    val next = pendingBackup ?: PendingBackup(archiveManifestRevision, archivedChunkRefs)
    return copy(
        pendingBackup = next.copy(revision = next.revision + 1, chunks = next.chunks.filterNot { it.objectIdHex in missingBackupChunks }),
        missingBackupChunks = emptyMap(),
        appState = appState.copy(restoringMessages = false),
    )
}

/**
 * What [server] said about its own list. Chunks this phone has never heard of matter if the list is newer, or if the
 * server couldn't be reached during the restore: then they are fetched, and both lists become one.
 */
internal fun PersistedBetaBundle.withStoredList(
    server: String,
    revision: Long,
    stored: List<ArchiveChunkRef>,
    nowMs: Long,
): PersistedBetaBundle {
    val list = backupList
    val mine = pendingBackup?.revision ?: archiveManifestRevision
    if (revision == mine && stored.isNotEmpty() && stored.ids() == list.ids()) return withListOn(server)
    val known = list.ids() + backupCopies.values.flatMap { it.chunks + it.unsure }
    val unknown = stored.filter { it.objectIdHex !in known }
    val adopt = unknown.isNotEmpty() && (server in backupUnchecked || revision > archiveManifestRevision)
    // It had a newer list before, so it went back to an older state. Only what its list names is surely there.
    val wentBack = revision < (backupCopies[server]?.revision ?: 0L)
    val next = withBackupCopy(server) {
        val there = if (wentBack) it.chunks intersect stored.ids() else it.chunks
        it.copy(revision = 0L, chunks = there, unsure = it.unsure + it.chunks + stored.ids() - there)
    }
        .copy(backupUnchecked = backupUnchecked - server)
    val merged = if (adopt) newestChunks(unknown + list) else list
    return when {
        merged.isEmpty() -> next.copy(archiveManifestRevision = maxOf(mine, revision))
        !adopt && revision < mine -> next
        else -> next.copy(
            pendingBackup = (pendingBackup ?: PendingBackup(0L, merged)).copy(revision = maxOf(mine, revision) + 1, chunks = merged),
            missingBackupChunks = if (adopt) missingBackupChunks + unknown.associate { it.objectIdHex to nowMs } else missingBackupChunks,
        )
    }
}

/** Takes chunks off the list that no server has any more. [archivedIds] are the messages in the ones that are left. */
internal fun PersistedBetaBundle.withoutLostChunks(lost: Set<String>, archivedIds: List<String>): PersistedBetaBundle = copy(
    pendingBackup = PendingBackup(
        revision = maxOf(pendingBackup?.revision ?: 0L, archiveManifestRevision) + 1,
        chunks = backupList.filterNot { it.objectIdHex in lost },
    ),
    archivedMessageEventIds = archivedIds,
    localHistory = localHistory.withPagesToBackUp(),
    historyInBackup = emptyMap(),
)

private fun Map<String, LocalHistory>.withPagesToBackUp() =
    mapValues { (_, chat) -> chat.copy(pages = chat.pages.map { it.copy(inBackup = false) }) }

/** A removed server keeps its chunks until the others have them. One that is [gone] isn't waited for. */
internal fun PersistedBetaBundle.withServersLeavingBackup(removed: List<String>, gone: Set<String>, nowMs: Long): PersistedBetaBundle =
    if (!appState.messageBackupEnabled || backupList.isEmpty()) this
    else removed.fold(this) { next, server -> next.withBackupCopy(server) { it.copy(sinceMs = if (server in gone) 0L else nowMs) } }

/** Forgets the backup here at once and keeps a note of everything to delete on the servers. */
internal fun PersistedBetaBundle.withoutMessageBackup(servers: List<String>, nowMs: Long): PersistedBetaBundle {
    val listed = archivedChunkRefs.ids() + backupList.ids()
    return copy(
        backupCopies = (servers + backupUnchecked + backupCopies.keys).distinct().associateWith { server ->
            val old = backupCopies[server] ?: BackupCopy()
            BackupCopy(chunks = old.chunks + old.unsure + listed, wipe = true, sinceMs = nowMs)
        },
        archivedChunkRefs = emptyList(),
        archivedMessageEventIds = emptyList(),
        historyInBackup = emptyMap(),
        partlySentInBackup = emptySet(),
        hiddenInBackup = emptyMap(),
        pendingBackup = null,
        missingBackupChunks = emptyMap(),
        backupUnchecked = emptyList(),
        localHistory = localHistory.withPagesToBackUp(),
        appState = appState.copy(messageBackupEnabled = false, messageBackupKeepsSinceMs = 0L, restoringMessages = false),
    )
}

/** The chunks with the newest messages, in the order they had. */
internal fun newestChunks(chunks: List<ArchiveChunkRef>): List<ArchiveChunkRef> {
    val dropped = chunks.sortedBy { it.maxCreatedAtMs }.dropLast(MAX_ARCHIVE_CHUNKS).ids()
    return chunks.filterNot { it.objectIdHex in dropped }
}

private fun List<ArchivedTextMessage>.without(hidden: Set<String>) =
    if (hidden.isEmpty()) this
    else filterNot { it.eventIdHex in hidden }.map { if (it.replyToEventIdHex in hidden) it.copy(replyPreviewText = null) else it }

/** What to do with new messages: which chunks stay, which are packed again, and what goes into new ones. */
internal class ChunkPlan(
    val kept: List<ArchiveChunkRef>,
    val batches: List<List<ArchivedTextMessage>>,
    /** Messages up to here didn't fit into the backup any more. 0 if everything did. */
    val droppedUntilMs: Long,
)

/**
 * Fills up the [reopened] chunks and starts new ones. A [new] message replaces an older copy in them. A chunk that
 * would come out as it was is left alone. When the backup is full, the oldest chunks make room.
 */
internal fun planChunks(
    refs: List<ArchiveChunkRef>,
    reopened: List<Pair<ArchiveChunkRef, List<ArchivedTextMessage>>>,
    new: List<ArchivedTextMessage>,
    /** Messages that leave the backup, with what others quote of them. */
    hidden: Set<String> = emptySet(),
): ChunkPlan {
    val newIds = new.mapTo(HashSet()) { it.eventIdHex }
    val packed = RecoveryBackupCrypto.batchMessagesForChunks(
        (reopened.flatMap { it.second.without(hidden) }.filterNot { it.eventIdHex in newIds } + new.sortedBy { it.createdAtMs })
            .distinctBy { it.eventIdHex },
    )
    val unchanged = reopened.filter { (_, messages) -> messages in packed }
    val kept = refs - (reopened - unchanged.toSet()).map { it.first }.toSet()
    val batches = packed - unchanged.map { it.second }.toSet()
    val newestIn = kept.map { ref -> ref.maxCreatedAtMs to ref } + batches.map { batch -> batch.maxOf { it.createdAtMs } to batch }
    val dropped = newestIn.sortedBy { it.first }.dropLast(MAX_ARCHIVE_CHUNKS)
    val droppedChunks = dropped.map { it.second }
    return ChunkPlan(
        kept = kept.filterNot { it in droppedChunks },
        batches = batches.filterNot { it in droppedChunks },
        droppedUntilMs = dropped.maxOfOrNull { it.first } ?: 0L,
    )
}
