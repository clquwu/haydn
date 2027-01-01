package chat.haydn.shared

import kotlin.math.abs
import kotlinx.serialization.Serializable

/*
 * The message backup is a list of encrypted chunks. Each server can only give back what it holds itself, so the app
 * remembers which server has which chunk. A server normally gets the list last; [ArchiveSync.makeRoom] is the exception.
 */

/** The app keeps up to 256 chunks (16 MB); the server allows 320 so new chunks can be uploaded before old ones are deleted. */
internal const val MAX_ARCHIVE_CHUNKS = 256
/** What a server takes at most: a whole backup, and 64 more to replace parts of it. */
internal const val MAX_SERVER_CHUNKS = 320

private const val MAX_REPLACED_CHUNKS = 64
private const val MAX_DRAFT_CHUNKS = 16

private const val MONTH_MS = 30 * 24 * 3_600_000L
/** A server deletes the chunks of an account that wasn't used for a year, but not the list. A month less, because of [BackupCopy.seenAtMs]. */
private const val CHUNKS_MAY_BE_GONE_MS = 11 * MONTH_MS

/** For [PersistedBetaBundle.backupSettingAtMs]. */
internal const val CHOSEN_HERE = Long.MAX_VALUE

/** A phone whose time zone is wrong is off by hours. */
private const val CLOCKS_DIFFER_MS = 24 * 3_600_000L

/** Whoever has more than this part of the text makes room before the others do. */
private const val FAIR_SHARE = 8

internal const val EVERY_CHAT = ""

/** What the backup, the contact list, older pages and files call this chat, on both phones. It never changes. */
internal fun PersistedBetaBundle.nameOf(chat: String): String = firstIds[chat] ?: chat

/** The chat that is called this now. */
internal fun PersistedBetaBundle.chatNamed(name: String): String = firstIds.entries.firstOrNull { it.value == name }?.key ?: name

/** Stands for a chat in [backupId]. The whole ID would make the saved state much larger. */
internal fun backupChat(conversationId: String): String = PlatformCrypto.sha256(conversationId.encodeToByteArray()).toHexLower().take(16)

/** The name of a message in the notes about the backup. Its sender picks the ID, so two chats can have the same one. */
internal fun backupId(conversationId: String, eventIdHex: String): String = "${backupChat(conversationId)}:$eventIdHex"

/** Stands for every message of a chat up to then, in the same lists as the name of a single one. */
internal fun wholeChat(conversationId: String, untilMs: Long): String = "${backupChat(conversationId)}:*$untilMs"

internal fun isWholeChat(hidden: String): Boolean = ":*" in hidden

/** Up to when chats were deleted, by [backupChat]. */
internal fun Collection<String>.wholeChats(): Map<String, Long> = filter(::isWholeChat).groupBy({ it.substringBefore(':') }, { it.substringAfter(":*").toLongOrNull() ?: 0L })
    .mapValues { (_, times) -> times.max() }

internal val ArchivedTextMessage.backupId: String get() = backupId(conversationId, eventIdHex)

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
    /** When it was last used, give or take a month. */
    val seenAtMs: Long = 0L,
    /** Since when the list can't be opened, for a server in [PersistedBetaBundle.backupUnchecked]. */
    val damagedSinceMs: Long = 0L,
    /** The day whose chunks were all checked in the background. */
    val checkedOnDay: Long = 0L,
)

/** A new list that no server has confirmed yet. Until then the old one counts. */
@Serializable
data class PendingBackup(
    val revision: Long,
    val chunks: List<ArchiveChunkRef>,
    val messageIds: List<String> = emptyList(),
    /** Pages of [LocalHistory] that are in the backup with this list, by [HistoryPage.name]. */
    val pages: List<String> = emptyList(),
    /** By chat, up to which SDK message its older history is in the backup with this list. */
    val history: Map<String, Long> = emptyMap(),
    /** It has every message up to then, as far as they belong into a backup. 0 if some are missing. */
    val upToMs: Long = 0L,
)

/**
 * A save of the message backup that was packed and signed, and goes out later, see [SavePace]. It only counts once a server has its
 * list. Until then the phone goes on with the backup as it was, and the next use packs another one instead.
 */
@Serializable
data class DraftBackup(
    val pending: PendingBackup,
    /** Messages for which a full backup had no room. */
    val left: List<String> = emptyList(),
    /** Up to when messages had to leave, by chat. */
    val until: Map<String, Long> = emptyMap(),
    /** Messages that aren't in it any more, and those that are still looked for. */
    val hiddenGone: Set<String> = emptySet(),
    val hiddenLeft: Map<String, Long> = emptyMap(),
    /** Messages with a new text. */
    val corrected: Set<String> = emptySet(),
    val replaced: List<String> = emptyList(),
    val overLimit: List<ArchiveChunkRef> = emptyList(),
    val chunkText: Map<String, Map<String, Int>> = emptyMap(),
    val chunkBytes: Map<String, Int> = emptyMap(),
)

/** What packing changed from [before] to [after]. */
internal fun draftOf(before: PersistedBetaBundle, after: PersistedBetaBundle): DraftBackup? = after.pendingBackup?.let { pending ->
    DraftBackup(
        pending,
        left = after.archivedMessageEventIds - before.archivedMessageEventIds.toSet(),
        until = after.backupKeepsSince.filter { (chat, ms) -> before.backupKeepsSince[chat] != ms },
        hiddenGone = before.hiddenInBackup.keys - after.hiddenInBackup.keys,
        hiddenLeft = after.hiddenInBackup,
        corrected = before.partlySentInBackup - after.partlySentInBackup,
        replaced = before.archivedChunkRefs.ids().minus(pending.chunks.ids()).toList(),
        overLimit = after.chunksOverLimit,
        chunkText = after.backupChunkText,
        chunkBytes = after.backupChunkBytes,
    )
}

/** Whether the backup is still the one that the draft was made from. */
private fun PersistedBetaBundle.fits(draft: DraftBackup) = pendingBackup == null && archiveManifestRevision + 1 == draft.pending.revision

/** Any of the user's servers may have got these. */
private fun PersistedBetaBundle.withUnsure(chunks: Set<String>) =
    appState.relayUrls.map { it.trim().trimEnd('/') }.distinct().fold(this) { all, server ->
        all.withBackupCopy(server) { it.copy(unsure = it.unsure + (chunks - it.chunks)) }
    }

/** A server has it. */
internal fun PersistedBetaBundle.withDraftSent(): PersistedBetaBundle {
    val draft = draftBackup ?: return this
    if (!fits(draft)) return withoutDraft()
    // Also for a server that is behind: once they leave the list, they have to be deleted there.
    val new = draft.pending.chunks.ids() - backupList.ids()
    return withUnsure(new).withMessagesLeaving(draft.until).withReplaced(draft.replaced).copy(
        draftBackup = null,
        pendingBackup = draft.pending,
        archivedMessageEventIds = (archivedMessageEventIds + draft.left).distinct(),
        // Also what somebody deleted meanwhile.
        hiddenInBackup = hiddenInBackup - draft.hiddenGone + draft.hiddenLeft,
        hiddenFromBackup = hiddenFromBackup + draft.hiddenGone,
        chunksOverLimit = draft.overLimit,
        backupChunkText = draft.chunkText,
        backupChunkBytes = draft.chunkBytes,
    )
}

/** It never went out, or at least its list didn't. Some server may still have a part of it, or answer later that it has all, unless [neverSent]. */
internal fun PersistedBetaBundle.withoutDraft(neverSent: Boolean = false): PersistedBetaBundle {
    val draft = draftBackup ?: return this
    val new = draft.pending.chunks.ids() - backupList.ids()
    val notThere = draft.pending.messageIds.toSet() - archivedMessageEventIds.toSet()
    val next = copy(
        draftBackup = null, partlySentInBackup = partlySentInBackup + draft.corrected,
        hiddenInBackup = if (neverSent) hiddenInBackup.filterKeys { it !in notThere } else hiddenInBackup,
    )
    if (neverSent) return next
    return appState.relayUrls.map { it.trim().trimEnd('/') }.distinct().fold(next) { all, server -> all.withBackupCopy(server) { it.copy(unsure = it.unsure + new) } }
        .copy(draftChunks = (draftChunks + new).takeLast(MAX_DRAFT_CHUNKS))
}

/** The messages that are in the backup, or in a save that may be on its way there. */
internal fun PersistedBetaBundle.isNotedInBackup(backupId: String): Boolean =
    backupId in archivedMessageEventIds || backupId in pendingBackup?.messageIds.orEmpty() || backupId in draftBackup?.pending?.messageIds.orEmpty()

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

/** Chunks that [server] may have and that the list doesn't name. [coming] ones are only on their way. */
internal fun PersistedBetaBundle.leftoversOn(server: String, coming: Set<String> = emptySet()): Set<String> {
    val copy = backupCopies[server] ?: return emptySet()
    return copy.chunks + copy.unsure - coming - backupList.ids() - chunksOverLimit.ids() - missingBackupChunks.keys
}

/** How many have to go before the [coming] ones fit. Counts everything that may be there. */
internal fun PersistedBetaBundle.tooManyOn(server: String, coming: Set<String>): Int {
    val copy = backupCopies[server] ?: return 0
    return (copy.chunks + copy.unsure + coming).size - MAX_SERVER_CHUNKS
}

/** Whether the rest of the list doesn't fit next to what is there. [isFull] if the server said so: a nearly full one gives less. */
internal fun PersistedBetaBundle.isTightOn(server: String, isFull: Boolean): Boolean =
    tooManyOn(server, chunksMissingOn(server).ids()) > 0 || isFull && leftoversOn(server).isNotEmpty()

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
        appState = if (pending.upToMs == 0L) appState else appState.copy(messagesSavedUpToMs = pending.upToMs),
    ).withHistoryInBackup(pending.pages, pending.history)
    return current.withBackupCopy(server) { it.copy(revision = current.archiveManifestRevision) }.withBackupChecked(server)
}

internal fun PersistedBetaBundle.withBackupChecked(server: String) = copy(backupUnchecked = backupUnchecked - server)

internal fun PersistedBetaBundle.withHistoryInBackup(pages: List<String>, history: Map<String, Long>) = copy(
    localHistory = localHistory.mapValues { (_, chat) ->
        chat.copy(pages = chat.pages.map { if (it.name in pages) it.copy(inBackup = true) else it })
    },
    historyInBackup = historyInBackup + history,
)

/** [server] was just used. After a very long time without that, its chunks have to be looked for again. */
internal fun PersistedBetaBundle.withServerSeen(server: String, nowMs: Long): PersistedBetaBundle {
    val seenAtMs = backupCopies[server]?.seenAtMs ?: return this
    // Without the sign, because a phone that was off for long can start with a date in the past.
    val awayMs = abs(nowMs - seenAtMs)
    if (awayMs < MONTH_MS) return this
    return withBackupCopy(server) {
        if (seenAtMs == 0L || awayMs < CHUNKS_MAY_BE_GONE_MS) it.copy(seenAtMs = nowMs)
        else it.copy(chunks = emptySet(), unsure = it.unsure + it.chunks, seenAtMs = nowMs)
    }
}

/** What a restore found on the [own] servers. [answers] has null for a server without a list, and nothing for one that didn't answer. */
internal class RestoredLists(own: List<String>, answers: Map<String, ArchiveManifestPayload?>) {
    val newest: ArchiveManifestPayload? = answers.values.filterNotNull().maxByOrNull { it.revision }
    val completeUpTo: Long = newest?.let { list ->
        // Two phones can have used the same number for different lists.
        val another = answers.values.any { it?.revision == list.revision && it.chunks.ids() != list.chunks.ids() }
        if (!list.complete) list.completeUpTo else if (another) list.revision - 1 else list.revision
    } ?: 0L
    /** Servers that may have messages which aren't in the [newest] list. */
    val unchecked: List<String> = own.filter { server ->
        server !in answers || !newest?.chunks.orEmpty().ids().containsAll(answers[server]?.chunks.orEmpty().ids())
    }
    val hidden: Set<String> = answers.values.flatMapTo(LinkedHashSet()) { it?.hidden.orEmpty() }
}

/** The backup goes on from the newest of the [lists]. These are the [messages] in its chunks, except in the [missing] ones. */
internal fun PersistedBetaBundle.withRestoredList(lists: RestoredLists, messages: List<ArchivedTextMessage>, missing: Map<String, Long>) = copy(
    archiveManifestRevision = lists.newest?.revision ?: 0L,
    archivedChunkRefs = lists.newest?.chunks.orEmpty(),
    archivedMessageEventIds = messages.map { it.backupId }.distinct(),
    restoredBackupRevision = lists.completeUpTo,
    missingBackupChunks = missing,
    backupUnchecked = lists.unchecked,
    archiveSeen = lists.newest?.seen.orEmpty(),
    replacedChunks = lists.newest?.replaced.orEmpty(),
    hiddenFromBackup = lists.hidden,
    // Its phone may not have got to every chunk.
    hiddenInBackup = if (missing.isNotEmpty() || messages.hasAny(lists.hidden)) lists.hidden.associateWith { 0L } else emptyMap(),
)

/**
 * [ended] without a failure, which can also mean that a part of the backup is out of reach and no server has all of it. Null
 * when that says nothing new, so it isn't saved each time.
 */
internal fun PersistedBetaBundle.withBackupTried(ended: Boolean, nowMs: Long): PersistedBetaBundle? {
    val worked = ended && (backupList.isEmpty() || appState.relayUrls.any { isBackupCurrentOn(it.trim().trimEnd('/')) })
    val sinceMs = appState.messageBackupFailsSinceMs
    if (!appState.messageBackupEnabled || worked == (sinceMs == 0L)) return null
    return copy(appState = appState.copy(messageBackupFailsSinceMs = if (worked) 0L else nowMs))
}

/** The user no longer waits for the messages that a restore couldn't get, or [gone] ones were replaced by another phone. */
internal fun PersistedBetaBundle.withoutMissingChunks(gone: Set<String> = missingBackupChunks.keys): PersistedBetaBundle {
    val next = pendingBackup ?: PendingBackup(archiveManifestRevision, archivedChunkRefs)
    return copy(
        pendingBackup = next.copy(revision = next.revision + 1, chunks = next.chunks.filterNot { it.objectIdHex in gone }),
        chunksOverLimit = chunksOverLimit.filterNot { it.objectIdHex in gone },
    ).notMissing(gone)
}

internal fun PersistedBetaBundle.notMissing(chunks: Set<String>): PersistedBetaBundle {
    val missing = missingBackupChunks - chunks
    return copy(
        missingBackupChunks = missing, chunksFromOthers = chunksFromOthers - chunks,
        appState = appState.copy(restoringMessages = missing.isNotEmpty()),
    )
}

/** The newest are last. Others can still have older ones on their lists, but then they notice that those are gone. */
internal fun PersistedBetaBundle.withReplaced(chunks: Collection<String>) =
    copy(replacedChunks = (replacedChunks - chunks.toSet() + chunks).takeLast(MAX_REPLACED_CHUNKS))

/** What another phone hid leaves this backup too, and later lists say that [list] is a part of them. */
private fun PersistedBetaBundle.withPartsOf(list: ArchiveManifestPayload?): PersistedBetaBundle {
    if (list == null) return this
    val hidden = list.hidden - hiddenFromBackup - hiddenInBackup.keys
    return copy(archiveSeen = archiveSeen.withNewest(list.seen - directoryWriter), hiddenInBackup = hiddenInBackup + hidden.associateWith { 0L })
}

/**
 * What [server] said about its own list. Chunks this phone has never heard of matter if the list isn't a part of its own
 * yet: then they are fetched, and both lists become one.
 */
internal fun PersistedBetaBundle.withStoredList(server: String, found: ArchiveManifestPayload?, nowMs: Long): PersistedBetaBundle {
    val revision = found?.revision ?: 0L
    val stored = found?.chunks.orEmpty()
    // It went out, and then the app was ended or the answer got lost.
    if (draftBackup?.pending?.let { it.revision == revision && it.chunks.ids() == stored.ids() } == true) {
        val sent = withDraftSent()
        if (sent.pendingBackup != null) return sent.withStoredList(server, found, nowMs)
    }
    val mine = pendingBackup?.revision ?: archiveManifestRevision
    // No list at all has the number 0, but there can be one without chunks.
    if (revision == mine && revision > 0 && stored.ids() == backupList.ids()) {
        // It should have them all, so it is asked before anything is uploaded again.
        return withPartsOf(found).withReplaced(found!!.replaced).withListOn(server).withBackupCopy(server) { it.copy(unsure = it.unsure + (stored.ids() - it.chunks)) }
    }
    val known = backupList.ids() + chunksOverLimit.ids() + replacedChunks + backupCopies.values.flatMap { it.chunks + it.unsure } -
        // A list can name one that this phone gave up on, and then it has something that nobody noted here.
        (draftChunks.toSet() - backupList.ids())
    val unknown = stored.filter { it.objectIdHex !in known }
    // Each phone goes on counting by itself, so only its own number says anything.
    val adopt = unknown.isNotEmpty() && revision > if (found!!.writer == directoryWriter) mine else archiveSeen[found.writer] ?: 0L
    // Only when what they were replaced with is on this list as well, or their messages would be missing.
    val replaced = found?.replaced.orEmpty().toSet().takeIf { replaced ->
        val left = backupList.count { it.objectIdHex !in replaced }
        if (unknown.isEmpty()) left > 0 else adopt && unknown.size <= MAX_ARCHIVE_CHUNKS - left
    }.orEmpty()
    val list = backupList.filterNot { it.objectIdHex in replaced }
    // It had a newer list before, so it went back to an older state. Only what its list names is surely there.
    val wentBack = revision < (backupCopies[server]?.revision ?: 0L)
    val next = withPartsOf(found).withBackupCopy(server) {
        val there = if (wentBack) it.chunks intersect stored.ids() else it.chunks
        it.copy(revision = 0L, chunks = there, unsure = it.unsure + it.chunks + stored.ids() - there)
    }.withBackupChecked(server).withReplaced(replaced).notMissing(replaced)
    // Nobody has read the unknown ones here, so what doesn't fit waits until there is room. See [ArchiveSync.pack].
    val fitting = if (adopt) unknown.sortedByDescending { it.maxCreatedAtMs }.take((MAX_ARCHIVE_CHUNKS - list.size).coerceAtLeast(0)).toSet() else emptySet()
    val merged = unknown.filter { it in fitting } + list
    return when {
        merged.isEmpty() -> next.copy(
            archiveManifestRevision = maxOf(mine, revision),
            // Its list still names something, so an empty one with a higher number has to replace it.
            pendingBackup = if (revision >= mine && (pendingBackup != null || stored.isNotEmpty())) {
                (pendingBackup ?: PendingBackup(0L, emptyList())).copy(revision = revision + 1)
            } else pendingBackup,
        )
        !adopt && revision < mine && list.size == backupList.size -> next
        else -> next.copy(
            pendingBackup = (pendingBackup ?: PendingBackup(0L, merged)).copy(revision = maxOf(mine, revision) + 1, chunks = merged),
            chunksOverLimit = (if (adopt) chunksOverLimit + (unknown - fitting) else chunksOverLimit).filterNot { it.objectIdHex in replaced },
            missingBackupChunks = if (adopt) next.missingBackupChunks + unknown.associate { it.objectIdHex to nowMs } else next.missingBackupChunks,
            // What only a server that a restore couldn't ask has is waited for.
            chunksFromOthers = if (adopt && server !in backupUnchecked && found!!.writer != directoryWriter) next.chunksFromOthers + unknown.ids() else next.chunksFromOthers,
            // They can also have what was hidden in the meantime.
            hiddenInBackup = if (adopt) next.hiddenInBackup.searchedFrom(unknown.minOf { it.maxCreatedAtMs }, hiddenFromBackup) else next.hiddenInBackup,
            appState = if (adopt) appState.copy(restoringMessages = true) else next.appState,
        )
    }
}

/** Looks for these and for what is [hidden] already in every chunk with something from [atMs] or later. */
private fun Map<String, Long>.searchedFrom(atMs: Long, hidden: Set<String>) =
    mapValues { (_, fromMs) -> minOf(fromMs, atMs) } + (hidden - keys).associateWith { atMs }

/** Takes chunks off the list that no server has any more. [archivedIds] are the messages in the ones that are left. */
internal fun PersistedBetaBundle.withoutLostChunks(lost: Set<String>, archivedIds: List<String>): PersistedBetaBundle = copy(
    pendingBackup = PendingBackup(
        revision = maxOf(pendingBackup?.revision ?: 0L, archiveManifestRevision) + 1,
        chunks = backupList.filterNot { it.objectIdHex in lost },
    ),
    chunksOverLimit = chunksOverLimit.filterNot { it.objectIdHex in lost },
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
    val listed = archivedChunkRefs.ids() + backupList.ids() + draftBackup?.pending?.chunks.orEmpty().ids()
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
        backupKeepsSince = emptyMap(),
        backupChunkText = emptyMap(),
        backupChunkBytes = emptyMap(),
        restoredBackupRevision = 0L,
        pendingBackup = null,
        draftBackup = null,
        draftChunks = emptyList(),
        missingBackupChunks = emptyMap(),
        chunksOverLimit = emptyList(),
        replacedChunks = emptyList(),
        chunksFromOthers = emptySet(),
        backupUnchecked = emptyList(),
        hiddenFromBackup = hiddenFromBackup + hiddenInBackup.keys,
        localHistory = localHistory.withPagesToBackUp(),
        appState = appState.copy(messageBackupEnabled = false, messageBackupKeepsSinceMs = 0L, messagesSavedUpToMs = 0L, messageBackupFailsSinceMs = 0L, olderMessagesUnreadSinceMs = 0L, restoringMessages = false),
    )
}

/**
 * The same because of what a restore found. A server that wasn't asked yet can have a newer backup from after it was turned
 * on again, so it stays unchecked until then.
 */
internal fun PersistedBetaBundle.withBackupFoundOff(servers: List<String>, nowMs: Long): PersistedBetaBundle =
    withoutMessageBackup(servers, nowMs).copy(backupUnchecked = backupUnchecked, restoredBackupRevision = restoredBackupRevision)

internal fun List<ArchivedTextMessage>.without(hidden: Set<String>): List<ArchivedTextMessage> {
    if (hidden.isEmpty()) return this
    val deleted = hidden.wholeChats()
    fun isHidden(chat: String, id: String) = id in hidden || backupId(chat, id) in hidden
    return filterNot { isHidden(it.conversationId, it.eventIdHex) || deleted.isNotEmpty() && it.createdAtMs <= (deleted[backupChat(it.conversationId)] ?: -1L) }
        .map { m -> if (m.replyToEventIdHex?.let { isHidden(m.conversationId, it) } == true) m.copy(replyPreviewText = null) else m }
}

/** From when on the backup is searched for a hidden message and its quotes. A reply can seem older than what it answers. */
internal fun hiddenFrom(createdAtMs: Long): Long = createdAtMs - CLOCKS_DIFFER_MS

/** Whether a message that the user hides has to be looked for in the backup. */
internal fun PersistedBetaBundle.mayBeInBackup(conversationId: String, eventIdHex: String): Boolean {
    if (isNotedInBackup(backupId(nameOf(conversationId), eventIdHex)) || isNotedInBackup(eventIdHex)) return true
    if (!appState.messageBackupEnabled) return false
    val loaded = appState.conversations.firstOrNull { it.id == conversationId }?.messages.orEmpty()
    // Of older messages, nobody keeps track. And a file isn't backed up, but a reply quotes its name, also one in an older page.
    return loaded.firstOrNull { it.eventIdHex == eventIdHex }?.text.isNullOrBlank() || loaded.any { it.replyToEventIdHex == eventIdHex }
}

/** True if one of the [hidden] messages is in here, or a quote of it. */
internal fun List<ArchivedTextMessage>.hasAny(hidden: Set<String>): Boolean = without(hidden) != this

private val ArchivedTextMessage.key get() = conversationId to eventIdHex

/** How much of the text is from which chat, without the ones that have next to nothing in it. */
internal fun List<ArchivedTextMessage>.textByChat(): Map<String, Int> {
    val sizes = groupBy { it.conversationId }.mapValues { (_, messages) -> messages.sumOf { it.text.length + 300 } }
    val total = sizes.values.sum()
    return sizes.filterValues { it * 32L >= total }
}

/**
 * Who can fill a chat. Everything that somebody started, a private chat or groups, counts as one. The user's own groups
 * and restored chats stand for themselves.
 */
internal fun PersistedBetaBundle.whoFills(chat: String): String {
    val now = chatNamed(chat)
    val person = smallGroups[now]?.ownerAccountIdHex ?: appState.conversations.firstOrNull { it.id == now }?.peerAccountIdHex
    return person?.takeIf { it.isNotEmpty() && it != appState.meAccountIdHex } ?: chat
}

/** A chunk with text of the [person] who has the most: one in the backup, or the [messages] of one that isn't uploaded yet. */
internal class CrowdedChunk(val person: String, val ref: ArchiveChunkRef?, val messages: List<ArchivedTextMessage>?)

/** What to do with new messages: which chunks stay, which are packed again, and what goes into new ones. */
internal class ChunkPlan(val kept: List<ArchiveChunkRef>, val batches: List<List<ArchivedTextMessage>>) {
    val isTooBig get() = kept.size + batches.size > MAX_ARCHIVE_CHUNKS

    /** The oldest chunk with text of whoever has the most, if that is more than a fair share. [texts] is for the kept ones. */
    fun oldestOfLargest(texts: Map<String, Map<String, Int>>, whoFills: (String) -> String): CrowdedChunk? {
        class Part(val newestAtMs: Long, val text: Map<String, Int>, val ref: ArchiveChunkRef?, val messages: List<ArchivedTextMessage>?)
        val parts = kept.map { Part(it.maxCreatedAtMs, texts[it.objectIdHex].orEmpty(), it, null) } +
            batches.map { batch -> Part(batch.maxOf { it.createdAtMs }, batch.textByChat(), null, batch) }
        val byPerson = HashMap<String, Long>()
        parts.forEach { part -> part.text.forEach { (chat, size) -> byPerson.merge(whoFills(chat), size.toLong(), Long::plus) } }
        val (person, size) = byPerson.maxByOrNull { it.value } ?: return null
        if (size * FAIR_SHARE <= byPerson.values.sum()) return null
        val oldest = parts.filter { part -> part.text.keys.any { whoFills(it) == person } }.minBy { it.newestAtMs }
        return CrowdedChunk(person, oldest.ref, oldest.messages)
    }

    /** Lets go of the oldest chunks, whoever they are from, but not of [unread] ones. Also returns up to when. Null if that isn't enough. */
    fun withoutOldest(unread: Set<String>): Pair<ChunkPlan, Long>? {
        val newestIn = kept.filterNot { it.objectIdHex in unread }.map { ref -> ref.maxCreatedAtMs to ref } +
            batches.map { batch -> batch.maxOf { it.createdAtMs } to batch }
        val tooMany = kept.size + batches.size - MAX_ARCHIVE_CHUNKS
        if (newestIn.size < tooMany) return null
        val dropped = newestIn.sortedBy { it.first }.take(tooMany)
        val chunks = dropped.map { it.second }
        return ChunkPlan(kept.filterNot { it in chunks }, batches.filterNot { it in chunks }) to dropped.maxOf { it.first }
    }
}

/**
 * Fills up the [reopened] chunks and starts new ones. A [new] message replaces an older copy in them. A chunk that
 * would come out as it was is left alone.
 */
internal fun planChunks(
    refs: List<ArchiveChunkRef>,
    reopened: List<Pair<ArchiveChunkRef, List<ArchivedTextMessage>>>,
    new: List<ArchivedTextMessage>,
    /** Messages that leave the backup, with what others quote of them. */
    hidden: Set<String>,
    /** Chat and ID of messages that make room for others. */
    leaving: Set<Pair<String, String>>,
    /** This one is packed in any case. */
    again: ArchiveChunkRef? = null,
): ChunkPlan {
    val newKeys = new.mapTo(HashSet()) { it.key }
    val packed = RecoveryBackupCrypto.batchMessagesForChunks(
        (reopened.flatMap { it.second.without(hidden) }.filterNot { it.key in newKeys } + new.sortedBy { it.createdAtMs })
            .distinctBy { it.key }.filterNot { it.key in leaving },
    )
    val unchanged = reopened.filter { (ref, messages) -> ref != again && messages in packed }
    val kept = refs - (reopened - unchanged.toSet()).map { it.first }.toSet()
    return ChunkPlan(kept, packed - unchanged.map { it.second }.toSet())
}

internal fun PersistedBetaBundle.withMessagesLeaving(until: Map<String, Long>): PersistedBetaBundle {
    if (until.isEmpty()) return this
    return copy(
        backupKeepsSince = backupKeepsSince + until.mapValues { (chat, ms) -> maxOf(ms, backupKeepsSince[chat] ?: 0L) },
        appState = appState.copy(messageBackupKeepsSinceMs = maxOf(appState.messageBackupKeepsSinceMs, until.values.max())),
    )
}
