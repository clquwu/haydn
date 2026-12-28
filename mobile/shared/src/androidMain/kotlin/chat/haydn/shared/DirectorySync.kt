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
private const val MAX_RECOVERY_HUBS = 32
/** Half of the first page, which has the Spaces. That is enough for about 70. */
private const val MAX_SPACES_BYTES = 8_000
/** For the servers and for the hubs, which are on the first page too. */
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

/** True if [other] was written by a phone that went its own way. Older apps don't say who wrote a list. */
private fun RecoveryDirectoryPayload.misses(other: RecoveryDirectoryPayload): Boolean =
    if (writer.isEmpty() || other.writer.isEmpty()) revision == other.revision && copy(pageSet = 0) != other.copy(pageSet = 0)
    else other.revision > (seen[other.writer] ?: 0L)

/** True if this further page and the [first] one are from the same upload. Older apps didn't note the writer here. */
private fun RecoveryDirectoryPayload.belongsTo(first: RecoveryDirectoryPayload): Boolean = updatedAtMs == first.updatedAtMs &&
    // [DirectorySync.makeRoom] can have moved the last pages of an older app into others, which then have a higher number.
    if (writer.isEmpty()) revision >= first.revision else writer == first.writer && revision == first.revision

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

/** With those that are still waiting to be rejoined, or the next upload would erase them. */
internal fun PersistedBetaBundle.spacesToRestore(): List<RecoverySpaceEntry> =
    (appState.spaces.map { RecoverySpaceEntry(it.id, it.activeHubUrl) } + pendingSpaceRestores).distinctBy { it.spaceId }.sortedBy { it.spaceId }

/** Everything that [directorySnapshot] looks at. */
private fun PersistedBetaBundle.directorySources(): List<Any> = listOf(
    appState.conversations, conversationMeta, appState.meName, appState.relayUrls, appState.messageBackupEnabled, appState.spaces,
    pendingSpaceRestores, sealedIntroPrivHex, sealedIntroPubHex, knownSpaceHubs, oldOwnChats, directoryWriter, directorySeen,
)

/** The contact list as it is now, and a fingerprint that only changes with what is worth an upload. */
internal fun PersistedBetaBundle.directorySnapshot(): Pair<RecoveryDirectoryPayload, String> {
    val app = appState
    val now = PlatformCrypto.nowEpochMillis()
    val contacts = app.conversations.filterNot { it.groupOnly || it.isNotes }.map { chat ->
        val meta = conversationMeta[chat.id]
        RecoveryContactEntry(
            conversationId = chat.id,
            peerAccountIdHex = chat.peerAccountIdHex,
            title = chat.title,
            originOperatorUrl = if (meta != null) meta.originOperatorUrl else oldOwnChats[chat.id].orEmpty(),
            isOwner = if (meta != null) meta.isOwner else chat.id in oldOwnChats,
            archived = chat.isReadOnlyArchive,
            createdAtMs = chat.messages.firstOrNull()?.createdAtMs ?: if (chat.isGroup) 0L else now,
            isGroup = chat.isGroup,
            memberNames = if (chat.isGroup) chat.memberNames else emptyList(),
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
            spaces.takeWhile { entry ->
                bytes += entry.spaceId.length + entry.hubUrl.length + 30
                bytes <= MAX_SPACES_BYTES
            }
        },
        usernameKeyPrivHex = sealedIntroPrivHex,
        usernameKeyPubHex = sealedIntroPubHex,
        knownSpaceHubs = knownSpaceHubs.takeLast(MAX_RECOVERY_HUBS).asReversed().fitting(MAX_ADDRESSES_BYTES).asReversed(),
        writer = directoryWriter,
        seen = directorySeen,
    )
    // The time of a chat is that of the oldest message still in the state, so it moves with every new message.
    val stable = payload.copy(updatedAtMs = 0L, contacts = contacts.map { it.copy(createdAtMs = 0L) }, writer = "", seen = emptyMap())
    // In a full list, that time also decides who is left out.
    val fits = RecoveryBackupCrypto.splitDirectory(payload).flatMapTo(HashSet()) { page -> page.contacts.map { it.conversationId } }
    val leftOut = contacts.map { it.conversationId }.filterNot { it in fits }.joinToString("")
    // An upload also counts for the user how many Spaces are left out.
    val spacesLeftOut = (spacesToRestore().size - payload.spaces.size).takeIf { it > 0 } ?: ""
    return payload to PlatformCrypto.sha256((fingerprintJson.encodeToString(stable) + leftOut + spacesLeftOut).encodeToByteArray()).toHexLower()
}

private class DamagedPageException : IOException("A page of the stored contact list can’t be opened")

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

    /** The first page on a server, and whether the one further page that is looked at today is there. Null if none is. */
    private class Look(val first: RecoveryDirectoryPayload?, val further: Boolean?)

    private suspend fun look(server: String, further: Boolean): Look {
        val first = open(server, slot(0), orFail = server in app.bundle.directoryUnchecked)
        return Look(first, if (further && first != null) hasPageOfToday(server, first) else null)
    }

    /** What a restore hasn't seen yet can be the only copy, so it is only replaced once it couldn't be opened for a day. */
    private suspend fun giveUpDamaged(server: String, e: DamagedPageException) {
        val now = PlatformCrypto.nowEpochMillis()
        val since = app.bundle.directoryDamagedSinceMs
        if (server !in since) app.commitBundle(app.bundle.copy(directoryDamagedSinceMs = since + (server to now)))
        if (now - (since[server] ?: now) < DAY_MS) throw e
        // Its number can be higher than any that this phone would use.
        app.slots(server).delete(slot(0))
    }

    /** Looks at one of the further pages, each day at another one, because a server can lose some and still have the first. */
    private suspend fun hasPageOfToday(server: String, first: RecoveryDirectoryPayload): Boolean? {
        if (first.pages < 2 || app.bundle.directoryPageSeenOn[server] == today()) return null
        val page = 1 + (today() % (first.pages - 1)).toInt()
        return open(server, slot(page, first.pageSet))?.belongsTo(first) == true
    }

    private fun today() = PlatformCrypto.nowEpochMillis() / DAY_MS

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
        val further = (1 until first.pages.coerceIn(1, RecoveryBackupCrypto.MAX_OLD_DIRECTORY_PAGES)).flatMap { page ->
            val found = newest(slot(page, first.pageSet), own).map { it.second }
            fun List<RecoveryDirectoryPayload>.same() = firstOrNull { it.belongsTo(first) }
            // A server that missed an upload has the same list in the other set.
            val same = found.same() ?: newest(slot(page, 1 - first.pageSet), own).map { it.second }.same()
            if (same == null && unreachable.isNotEmpty()) incomplete = true
            else if (same == null && page < RecoveryBackupCrypto.MAX_DIRECTORY_PAGES) lost = true
            // Older apps could leave pages of different lists behind. Most of the contacts are better than none.
            (same ?: found.firstOrNull())?.contacts.orEmpty()
        }
        return StoredDirectory(first.copy(contacts = (first.contacts + further).distinctBy { it.conversationId }), unreached, incomplete, lost, others, unreachable)
    }

    /** Most syncs change nothing, and with many contacts it takes a while. */
    private fun hashNow(): String {
        val bundle = app.bundle
        val sources = bundle.directorySources()
        memory.directoryHash?.let { (of, hash) -> if (of == sources) return hash }
        return bundle.directorySnapshot().second.also { memory.directoryHash = sources to it }
    }

    /** True if something was uploaded. Fails if no server has the list as it is now, or with [force] if none took it. */
    suspend fun run(force: Boolean): Boolean = try {
        bringUpToDate(force)
    } finally {
        // Also while a server that failed isn't asked again yet.
        val hash = hashNow()
        val missing = own.none { app.bundle.directoryOn[it] == hash }
        if (missing != app.bundle.appState.contactListNotSaved) {
            app.commitBundle(app.bundle.copy(appState = app.bundle.appState.copy(contactListNotSaved = missing)))
        }
    }

    private suspend fun bringUpToDate(force: Boolean): Boolean {
        val hash = hashNow()
        val current = own.filter { app.bundle.directoryOn[it] == hash }
        val due = own.filter {
            val lookAgain = memory.directoryReadAtMs[it]?.let { at -> memory.nowMs() - at > DAY_MS } ?: true
            force || (it !in current || lookAgain) && memory.nowMs() >= (memory.directoryRetryAtMs[it] ?: 0L)
        }
        if (due.isEmpty()) return false
        val stored = mutableMapOf<String, RecoveryDirectoryPayload?>()
        // A server that was restored from its own backup can miss what it once confirmed.
        val asBefore = mutableSetOf<String>()
        // All at once, because one that is down takes its time. What they say is noted one after the other.
        val looks = coroutineScope { due.map { async { it to runCatching { look(it, further = !force && it in current) } } }.awaitAll() }
        for ((server, answer) in looks) {
            memory.directoryReadAtMs[server] = memory.nowMs()
            atServer(server) {
                val look = try {
                    answer.getOrThrow()
                } catch (e: DamagedPageException) {
                    giveUpDamaged(server, e)
                    Look(null, null)
                }
                if (look.further == true) {
                    app.commitBundle(app.bundle.copy(directoryPageSeenOn = app.bundle.directoryPageSeenOn.filterKeys { it in own } + (server to today())))
                }
                if (server in current && look.first != null && look.first.revision == app.bundle.directoryRevisionOn[server] && look.further != false) {
                    asBefore += server
                }
                stored[server] = look.first
            }
        }
        val wentBack = current.filter { it in stored && it !in asBefore }
        if (wentBack.isNotEmpty()) app.commitBundle(app.bundle.copy(directoryOn = app.bundle.directoryOn - wentBack.toSet()))
        if (!force) stored -= asBefore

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
            val pages = RecoveryBackupCrypto.splitDirectory(snapshot.copy(revision = revision))
            // Saved first, so that an upload that is cut off never shares its number with the next one.
            app.commitBundle(
                next.copy(
                    appState = next.appState.copy(
                        chatsNotInBackup = snapshot.contacts.size - pages.sumOf { it.contacts.size },
                        spacesNotInBackup = app.bundle.spacesToRestore().size - snapshot.spaces.size,
                    ),
                ),
            )
            for ((server, before) in stored) atServer(server) {
                upload(server, pages, before)
                app.commitBundle(
                    app.bundle.copy(
                        directoryOn = app.bundle.directoryOn.filterKeys { it in own } + (server to newHash),
                        directoryRevisionOn = app.bundle.directoryRevisionOn.filterKeys { it in own } + (server to revision),
                        usernameKeyNotInBackup = false,
                    ),
                )
                uploaded += server
            }
        }
        val now = hashNow()
        if (if (force) uploaded.isEmpty() else own.none { app.bundle.directoryOn[it] == now }) throw IOException("No server has the contact list yet")
        return uploaded.isNotEmpty()
    }

    private suspend fun upload(server: String, pages: List<RecoveryDirectoryPayload>, before: RecoveryDirectoryPayload?) {
        val set = if (before?.pageSet == 0) 1 else 0
        for (page in pages.indices.reversed()) {
            val slotId = slot(page, set)
            val sealed = if (page == 0) RecoveryBackupCrypto.sealDirectory(dirKey, account, slotId, pages[0].copy(pageSet = set))
                else RecoveryBackupCrypto.sealDirectory(dirKey, account, slotId, pages[page], RecoveryBackupCrypto.DIRECTORY_FURTHER_BUCKET_BYTES)
            try {
                app.slots(server).put(slotId, pages[page].revision, sealed)
            } catch (e: IOException) {
                if (before == null || page == 0 || !makeRoom(server, before, pages[page].revision)) throw e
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

    /**
     * Older apps had up to six smaller pages. With them, a server can have no slot left for a new list. What the last two
     * hold moves into others first, so the list from [before] stays whole until the new one counts. True if there is more room.
     */
    private suspend fun makeRoom(server: String, before: RecoveryDirectoryPayload, revision: Long): Boolean {
        val slots = app.slots(server)
        var made = false
        for (page in RecoveryBackupCrypto.MAX_DIRECTORY_PAGES until RecoveryBackupCrypto.MAX_OLD_DIRECTORY_PAGES) {
            val old = slot(page)
            if (slots.get(old) == null) continue
            if (page < before.pages) {
                val into = slot(page - RecoveryBackupCrypto.MAX_DIRECTORY_PAGES + 1)
                val both = listOf(into, old).flatMap { open(server, it)?.contacts.orEmpty() }.distinctBy { it.conversationId }
                val merged = RecoveryDirectoryPayload(revision = revision, updatedAtMs = before.updatedAtMs, contacts = both)
                slots.put(into, revision, RecoveryBackupCrypto.sealDirectory(dirKey, account, into, merged, RecoveryBackupCrypto.DIRECTORY_FURTHER_BUCKET_BYTES))
            }
            slots.delete(old)
            made = true
        }
        return made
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
