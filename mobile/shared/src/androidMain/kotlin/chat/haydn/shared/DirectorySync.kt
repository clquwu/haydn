package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * The contact list for a restore is on every server of the user. A long one has further pages, which go to the set
 * that the server's first page doesn't name. Only the first page, sent last, makes them count, so an upload can stop
 * anywhere and each server still has one whole list.
 */

private const val SERVER_RETRY_MS = 60_000L
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS
/** Half of the first page and all of the second. That is enough for about 160 Spaces, see DirectorySyncTest. */
private const val MAX_SPACES_BYTES = 40_000
/** For the servers, which are on the first page too. */
private const val MAX_ADDRESSES_BYTES = 3_000

private val fingerprintJson = Json { encodeDefaults = true }

/** One server's slots. Both fail when it doesn't answer. */
internal interface SlotServer {
    suspend fun get(slotId: String): Pair<Long, ByteArray>?
    /** Fails too when the server has this revision or a newer one. */
    suspend fun put(slotId: String, revision: Long, sealed: ByteArray)
    suspend fun delete(slotId: String)
}

/** What the contact list needs from the rest of the app. */
internal interface DirectoryPhone {
    val bundle: PersistedBetaBundle
    fun commitBundle(next: PersistedBetaBundle)
    fun slots(address: String): SlotServer
    /** Takes over a list that this phone didn't know. */
    fun adopt(stored: StoredDirectory)
    /** Whether a new contact waits for the next save, see [SavePace]. */
    val waits: Boolean
    /** This is one. Then every server gets the whole list, also if nothing is new. */
    val isSave: Boolean get() = false
    /** Once [server] has all pages. */
    fun afterUpload(server: String, saved: () -> Unit) = saved()
}

/**
 * [incomplete] means that a page of it couldn't be reached, because the servers in [silent] didn't answer. [lost] means that
 * all of them did and none has it. The servers in [others] have a list with something that isn't in this one, by the
 * revision before it.
 */
internal class StoredDirectory(
    val payload: RecoveryDirectoryPayload?, val unreached: Set<String>, val incomplete: Boolean, val lost: Boolean = false,
    val others: Map<String, Long> = emptyMap(), val silent: Set<String> = emptySet(),
)

/** As many installs as fit into a few hundred bytes of the first page. */
private const val MAX_WRITERS = 16

/** For [PersistedBetaBundle.directoryWriter]. */
internal fun newWriter(): String = PlatformCrypto.randomBytes(8).toHexLower()

internal fun Map<String, Long>.withNewest(other: Map<String, Long>): Map<String, Long> =
    (keys + other.keys).associateWith { maxOf(this[it] ?: 0L, other[it] ?: 0L) }
        .entries.sortedByDescending { it.value }.take(MAX_WRITERS).associate { it.key to it.value }

/** True if [other] was written by a phone that went its own way. */
private fun RecoveryDirectoryPayload.misses(other: RecoveryDirectoryPayload): Boolean =
    other.revision > (seen[other.writer] ?: 0L)

/** True if this further page and the [first] one are from the same upload. */
private fun RecoveryDirectoryPayload.belongsTo(first: RecoveryDirectoryPayload): Boolean =
    updatedAtMs == first.updatedAtMs && writer == first.writer && revision == first.revision

/** What the next upload still has to look at after a restore from [stored]. */
internal fun PersistedBetaBundle.withDirectoryChecked(stored: StoredDirectory): PersistedBetaBundle {
    val revision = stored.payload?.revision ?: 0L
    val notWhole = stored.incomplete || stored.lost
    val again = if (notWhole) appState.relayUrls.map { it.trim().trimEnd('/') } else stored.unreached
    return copy(
        directoryRevision = revision,
        directoryUnchecked = stored.others + again.associateWith { if (notWhole) 0L else revision },
        directorySeen = if (notWhole) directorySeen else directorySeen.withNewest(stored.payload?.seen.orEmpty()),
    )
}

/**
 * With those that are still waiting to be opened again, or the next upload would erase them. The user's own come first,
 * because nobody could give those back, and Spaces that were left come last.
 */
internal fun PersistedBetaBundle.spacesToRestore(): List<RecoverySpaceAccount> {
    val hubOf = pendingSpaceRestores.associate { it.spaceId to it.hubUrl } + appState.spaces.associate { it.id to it.activeHubUrl }
    val own = appState.spaces.filter { it.isMine }.mapTo(HashSet()) { it.id }
    val quiet = (pendingSpaceRestores.filter { it.quiet }.map { it.spaceId } + appState.spaces.filter { it.isQuietFromSetup }.map { it.id }).toSet()
    return spaceAccounts.filterValues { it.hubs.isNotEmpty() }.map { (id, account) ->
        val hub = hubOf[id]?.takeIf { it.isNotBlank() }
        RecoverySpaceAccount(id, account.accountIdHex, account.locked, (listOfNotNull(hub) + account.hubs).distinct(), left = id !in hubOf, quiet = id in quiet)
    }.sortedWith(compareBy({ it.spaceId !in own }, { it.left }, { it.spaceId }))
}

/** What a restored phone needs so that this chat goes on. Nothing for one that ended, and for somebody who is blocked. */
internal fun PersistedBetaBundle.goesOn(chat: BetaConversation): GoesOn? {
    if (chat.peerAccountIdHex in blockedAccounts) return null
    restoredChats[chat.id]?.goesOn?.let { return it }
    if (chat.isReadOnlyArchive) return null
    val group = smallGroups[chat.id]
    // The channel of a vault only goes on with its Space, which has no way for that yet.
    if (group != null) return if (group.ownerAccountIdHex != appState.meAccountIdHex || group.vault.isNotEmpty()) null
    else GoesOn(members = group.memberAccountIds.filter { it != group.ownerAccountIdHex }.map(GoesOn::memberMark).sorted(), rosterNumber = group.shared.rosterNumber)
    val meta = conversationMeta[chat.id]?.takeIf { it.me.locked.isNotEmpty() && it.enrollmentComplete } ?: return null
    return GoesOn(meta.me.accountIdHex, meta.me.locked, listOf(meta.originOperatorUrl, meta.secondOperatorUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct(), meta.peerSide)
}

/** Everything that [directorySnapshot] looks at. */
private fun PersistedBetaBundle.directorySources(): List<Any> = listOf(
    appState.conversations, conversationMeta, appState.meName, appState.relayUrls, appState.messageBackupEnabled, appState.spaces,
    pendingSpaceRestores, sealedIntroPrivHex, sealedIntroPubHex, spaceAccounts, directoryWriter, directorySeen, smallGroups, restoredChats, blockedAccounts, firstIds,
)

/** The contact list as it is now, and a fingerprint that only changes with what is worth an upload. */
internal fun PersistedBetaBundle.directorySnapshot(): Pair<RecoveryDirectoryPayload, String> {
    val app = appState
    val now = PlatformCrypto.nowEpochMillis()
    val contacts = app.conversations.filterNot { it.isNotes }.map { chat ->
        RecoveryContactEntry(
            conversationId = nameOf(chat.id),
            peerAccountIdHex = chat.peerAccountIdHex,
            title = chat.title,
            archived = chat.isReadOnlyArchive && restoredChats[chat.id]?.goesOn == null,
            createdAtMs = chat.messages.firstOrNull()?.createdAtMs ?: if (chat.isGroup) 0L else now,
            isGroup = chat.isGroup,
            memberNames = if (chat.isGroup) chat.memberNames else emptyList(),
            maker = smallGroups[chat.id]?.ownerAccountIdHex ?: restoredChats[chat.id]?.maker.orEmpty(),
            makerPhone = smallGroups[chat.id]?.run { MakerPhone.of(shared.keyPhones[ownerAccountIdHex]?.device.orEmpty()) } ?: restoredChats[chat.id]?.makerPhone.orEmpty(),
            letterbox = conversationMeta[chat.id]?.quilibrium?.news?.takeIf(::isNewsSecret) ?: restoredChats[chat.id]?.letterbox.orEmpty(),
            goesOn = goesOn(chat),
        )
    }.sortedBy { it.conversationId }
    val payload = RecoveryDirectoryPayload(
        version = 1,
        revision = 0L,
        updatedAtMs = now,
        displayName = app.meName,
        relayUrls = app.relayUrls.fitting(MAX_ADDRESSES_BYTES),
        contacts = contacts,
        messageBackupEnabled = app.messageBackupEnabled,
        spaces = spacesToRestore().let { spaces ->
            var bytes = 0
            val hubs = LinkedHashSet<String>()
            spaces.takeWhile { entry ->
                bytes += DirectoryPage.sizeOf(entry, hubs)
                hubs += entry.hubs
                bytes <= MAX_SPACES_BYTES
            }
        },
        usernameKeyPrivHex = sealedIntroPrivHex,
        usernameKeyPubHex = sealedIntroPubHex,
        writer = directoryWriter,
        seen = directorySeen,
        blocked = blockedText(blockedAccounts),
    )
    // The time of a chat is that of the oldest message still in the state, so it moves with every new message.
    val stable = payload.copy(updatedAtMs = 0L, contacts = contacts.map { it.copy(createdAtMs = 0L) }, writer = "", seen = emptyMap())
    // In a full list, that time also decides who is left out.
    val fits = RecoveryBackupCrypto.splitDirectory(payload).flatMap { it.contacts }.associateBy { it.conversationId }
    val leftOut = contacts.filter { fits[it.conversationId] != it.copy(createdAtMs = 0L) }
        .joinToString("") { fits[it.conversationId].let { less -> "${it.conversationId}${less != null}${less?.title?.length}${less?.letterbox?.length}${less?.memberNames?.size}${less?.goesOn != null}" } }
    // An upload also counts for the user how many Spaces are left out.
    val spacesLeftOut = spacesNotIn(payload).takeIf { it > 0 } ?: ""
    return payload to PlatformCrypto.sha256((fingerprintJson.encodeToString(stable) + leftOut + spacesLeftOut).encodeToByteArray()).toHexLower()
}

/** How many the user would have to join again. */
private fun PersistedBetaBundle.spacesNotIn(payload: RecoveryDirectoryPayload): Int = spacesToRestore().drop(payload.spaces.size).count { !it.left }

private class DamagedPageException : IOException("A page of the stored contact list can’t be opened")

/** Of the whole contact list, and of its [urgentPart]. */
internal class DirectoryHashes(val all: String, val urgent: String)

internal class DirectorySync(private val app: DirectoryPhone, private val dirKey: ByteArray, private val memory: BackupMemory) {
    private val account = app.bundle.appState.meAccountIdHex
    private val own = app.bundle.appState.relayUrls.map { it.trim().trimEnd('/') }.distinct()

    /** Null if there is none, or none that opens. With [orFail], one that doesn't open fails like a server without an answer. */
    private suspend fun open(server: String, slotId: String, orFail: Boolean = false): RecoveryDirectoryPayload? =
        app.slots(server).get(slotId)?.let { (revision, sealed) ->
            // The number is only true if the page opens. A server could make up one that leaves no room for the next.
            runCatching { RecoveryBackupCrypto.openDirectory(dirKey, account, slotId, revision, sealed) }
                .getOrElse { if (orFail) throw DamagedPageException() else null }
        }

    private suspend fun look(server: String) = open(server, slot(0), orFail = server in app.bundle.directoryUnchecked)

    /** What a restore hasn't seen yet can be the only copy, so it is only replaced once it couldn't be opened for a day. */
    private suspend fun giveUpDamaged(server: String, e: DamagedPageException) {
        val now = PlatformCrypto.nowEpochMillis()
        val since = app.bundle.directoryDamagedSinceMs
        if (server !in since) app.commitBundle(app.bundle.copy(directoryDamagedSinceMs = since + (server to now)))
        if (now - (since[server] ?: now) < DAY_MS) throw e
        // Its number can be higher than any that this phone would use.
        app.slots(server).delete(slot(0))
    }

    private fun slot(page: Int, set: Int = 0) = RecoveryBackupCrypto.directoryPageSlotId(dirKey, page, set)

    /** The newest list on the servers in [from], with the contacts of all its pages. */
    suspend fun read(from: List<String> = own): StoredDirectory {
        val unreachable = mutableSetOf<String>()
        suspend fun newest(slotId: String, servers: List<String>, orFail: Boolean = false): List<Pair<String, RecoveryDirectoryPayload>> {
            val answers = coroutineScope { servers.map { server -> async { runCatching { open(server, slotId, orFail) } } }.awaitAll() }
            return servers.zip(answers).mapNotNull { (server, answer) ->
                answer.getOrElse {
                    if (it !is Exception || it is CancellationException) throw it
                    unreachable += server
                    null
                }?.let { server to it }
            }.sortedByDescending { it.second.revision }
        }

        val lists = newest(slot(0), from, orFail = true)
        val first = lists.firstOrNull()?.second
        val unreached = unreachable.toSet()
        if (first == null) return StoredDirectory(null, unreached, incomplete = false)
        val others = lists.filter { first.misses(it.second) }.associate { (server, list) -> server to list.revision - 1 }
        unreachable.clear()
        var incomplete = false
        var lost = false
        val further = (1 until first.pages.coerceIn(1, RecoveryBackupCrypto.MAX_DIRECTORY_PAGES)).flatMap { page ->
            val found = newest(slot(page, first.pageSet), own).map { it.second }
            fun List<RecoveryDirectoryPayload>.same() = firstOrNull { it.belongsTo(first) }
            // A server that missed an upload has the same list in the other set.
            val same = found.same() ?: newest(slot(page, 1 - first.pageSet), own).map { it.second }.same()
            if (same == null && unreachable.isNotEmpty()) incomplete = true
            else if (same == null) lost = true
            // Another phone can have written there at the same moment. Most of the contacts are better than none.
            listOfNotNull(same ?: found.firstOrNull())
        }
        return StoredDirectory(first.copy(
            contacts = (first.contacts + further.flatMap { it.contacts }).distinctBy { it.conversationId },
            spaces = (first.spaces + further.flatMap { it.spaces }).distinctBy { it.spaceId },
        ), unreached, incomplete, lost, others, unreachable)
    }

    /** Most syncs change nothing, and with many contacts it takes a while. */
    private fun lookNow(): DirectoryHashes {
        val bundle = app.bundle
        val sources = bundle.directorySources()
        memory.directoryHash?.let { (of, hashes) -> if (of == sources) return hashes }
        val (payload, hash) = bundle.directorySnapshot()
        return DirectoryHashes(hash, payload.urgentPart()).also { memory.directoryHash = sources to it }
    }

    private fun hashNow(): String = lookNow().all

    /** Whether a server should get it now. Asks none of them. */
    fun isDue(): Boolean {
        val hash = hashNow()
        return own.any { app.bundle.directoryOn[it] != hash && !waits(it) }
    }

    /** Has something new for this server, but it isn't time yet. */
    private fun waits(server: String): Boolean = app.waits && app.bundle.directoryUrgentOn[server] == lookNow().urgent

    /** True if something was uploaded. Fails if no server has the list as it is now, or with [force] if none took it. */
    suspend fun run(force: Boolean): Boolean = try {
        bringUpToDate(force)
    } finally {
        // Also while a server that failed isn't asked again yet.
        val hash = hashNow()
        // A save can fail now and then. The user only hears of it if that goes on.
        val sinceMs = PlatformCrypto.nowEpochMillis() - app.bundle.appState.contactListSavedAtMs
        val missing = own.none { app.bundle.directoryOn[it] == hash || waits(it) && sinceMs < DAY_MS }
        if (missing != app.bundle.appState.contactListNotSaved) {
            app.commitBundle(app.bundle.copy(appState = app.bundle.appState.copy(contactListNotSaved = missing)))
        }
    }

    /** With an [AheadDirectory]: as far as it goes without asking a server. */
    suspend fun prepare() {
        try {
            bringUpToDate(force = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            // No server has it yet.
        }
    }

    private suspend fun bringUpToDate(force: Boolean): Boolean {
        val hash = hashNow()
        val due = own.filter {
            force || (app.isSave || app.bundle.directoryOn[it] != hash && !waits(it)) && memory.nowMs() >= (memory.directoryRetryAtMs[it] ?: 0L)
        }
        if (due.isEmpty()) return false
        val stored = mutableMapOf<String, RecoveryDirectoryPayload?>()
        // All at once, because one that is down takes its time. What they say is noted one after the other.
        val looks = coroutineScope { due.map { async { it to runCatching { look(it) } } }.awaitAll() }
        for ((server, answer) in looks) atServer(server) {
            stored[server] = try {
                answer.getOrThrow()
            } catch (e: DamagedPageException) {
                giveUpDamaged(server, e)
                null
            }
        }

        // Lists that a restore couldn't see, or from another phone that is in use. The numbers alone don't tell, because each
        // phone goes on counting by itself.
        val unseen = stored.entries.filter { (server, page) ->
            val known = app.bundle.directoryUnchecked[server] ?: app.bundle.directoryRevisionOn[server] ?: app.bundle.directoryRevision
            page != null && page.revision > if (page.writer.isEmpty()) known else app.bundle.directorySeen[page.writer] ?: 0L
        }.sortedBy { it.value?.revision }
        val waiting = mutableSetOf<String>()
        for ((server, _) in unseen) {
            val list = read(listOf(server))
            app.adopt(list)
            val notWhole = list.lost || list.incomplete
            // Somebody may still repair the server. After a day, or when the user asks for it, its list is replaced without that page.
            if (notWhole && app.bundle.directoryLostSinceMs == 0L) app.commitBundle(app.bundle.copy(directoryLostSinceMs = PlatformCrypto.nowEpochMillis()))
            val waits = notWhole && !force && PlatformCrypto.nowEpochMillis() - app.bundle.directoryLostSinceMs < DAY_MS
            // It may have the page itself.
            val silent = list.payload == null || list.incomplete && server in list.silent
            if (silent || waits) {
                memory.directoryRetryAtMs[server] = memory.nowMs() + if (silent) SERVER_RETRY_MS else HOUR_MS
                waiting += server
            } else if (!list.incomplete) {
                app.commitBundle(app.bundle.copy(directorySeen = app.bundle.directorySeen.withNewest(list.payload!!.seen)))
            }
            // Otherwise the list still counts as new here, because a server that is away can have all of it.
        }
        // The others get the new list all the same.
        stored -= waiting
        if (app.bundle.directoryUnchecked.keys.any { it in stored }) {
            app.commitBundle(app.bundle.copy(directoryUnchecked = app.bundle.directoryUnchecked - stored.keys))
        }

        val uploaded = mutableSetOf<String>()
        if (stored.isNotEmpty()) {
            val revision = maxOf(app.bundle.directoryRevision, stored.values.maxOf { it?.revision ?: 0L }) + 1
            val writer = app.bundle.directoryWriter.ifEmpty { newWriter() }
            val next = app.bundle.copy(
                directoryRevision = revision,
                directoryLostSinceMs = if (waiting.isEmpty()) 0L else app.bundle.directoryLostSinceMs,
                directoryWriter = writer,
                directorySeen = app.bundle.directorySeen.withNewest(mapOf(writer to revision)),
            )
            val (snapshot, newHash) = next.directorySnapshot()
            val asOfMs = PlatformCrypto.nowEpochMillis()
            val newUrgent = snapshot.urgentPart()
            val pages = RecoveryBackupCrypto.splitDirectory(snapshot.copy(revision = revision))
            // Saved first, so that an upload that is cut off never shares its number with the next one.
            app.commitBundle(
                next.copy(
                    appState = next.appState.copy(
                        chatsNotInBackup = snapshot.contacts.size - pages.sumOf { it.contacts.size },
                        namesNotInBackup = (pages.sumOf { page -> page.contacts.count { it.title.isEmpty() } } - snapshot.contacts.count { it.title.isEmpty() }).coerceAtLeast(0),
                        chatsThatStopAfterRestore = pages.flatMap { it.contacts }.associateBy { it.conversationId }.let { kept ->
                            snapshot.contacts.count { it.goesOn != null && kept[it.conversationId]?.goesOn == null && it.conversationId in kept }
                        },
                        spacesNotInBackup = app.bundle.spacesNotIn(snapshot),
                    ),
                ),
            )
            for ((server, before) in stored) atServer(server) {
                upload(server, pages, before)
                app.afterUpload(server) { if ((app.bundle.directoryRevisionOn[server] ?: 0L) <= revision) app.commitBundle(
                    app.bundle.copy(
                        directoryOn = app.bundle.directoryOn.filterKeys { it in own } + (server to newHash),
                        directoryRevisionOn = app.bundle.directoryRevisionOn.filterKeys { it in own } + (server to revision),
                        directoryUrgentOn = app.bundle.directoryUrgentOn.filterKeys { it in own } + (server to newUrgent),
                        appState = app.bundle.appState.copy(
                            contactListSavedAtMs = asOfMs,
                            spacesInBackup = snapshot.spaces.mapTo(LinkedHashSet()) { it.spaceId },
                        ),
                        usernameKeyNotInBackup = false,
                    ),
                ) }
                uploaded += server
            }
        }
        val now = hashNow()
        if (if (force || app.isSave) uploaded.isEmpty() else own.none { app.bundle.directoryOn[it] == now || waits(it) }) throw IOException("No server has the contact list yet")
        return uploaded.isNotEmpty()
    }

    private suspend fun upload(server: String, pages: List<RecoveryDirectoryPayload>, before: RecoveryDirectoryPayload?) {
        val set = if (before?.pageSet == 0) 1 else 0
        val further = RecoveryBackupCrypto.furtherBucket(pages)
        for (page in pages.indices.reversed()) {
            val slotId = slot(page, set)
            val sealed = if (page == 0) RecoveryBackupCrypto.sealDirectory(dirKey, account, slotId, pages[0].copy(pageSet = set))
                else RecoveryBackupCrypto.sealDirectory(dirKey, account, slotId, pages[page], further)
            try {
                app.slots(server).put(slotId, pages[page].revision, sealed)
            } catch (e: IllegalStateException) {
                if (page > 0 && e !is CancellationException) countPast(server, slotId)
                throw e
            }
        }
    }

    /** The page is from an upload that was cut off, or that another phone is busy with. The next try uses a higher number. */
    private suspend fun countPast(server: String, slotId: String) {
        val other = open(server, slotId)?.revision
        if (other == null) app.slots(server).delete(slotId)
        else if (other > app.bundle.directoryRevision) app.commitBundle(app.bundle.copy(directoryRevision = other))
    }

    /** A server that fails is left alone for a minute. The others go on. */
    private suspend fun atServer(server: String, work: suspend () -> Unit) {
        try {
            work()
            memory.directoryRetryAtMs.remove(server)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            memory.directoryRetryAtMs[server] = memory.nowMs() + if (e is DamagedPageException) HOUR_MS else SERVER_RETRY_MS
        }
    }
}
