package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * The contact list for a restore is on every server of the user. A long one has further pages, which go to the set
 * that the server's first page doesn't name. Only the first page, sent last, makes them count, so an upload can stop
 * anywhere and each server still has one whole list.
 */

private const val SERVER_RETRY_MS = 60_000L
private const val MAX_RECOVERY_HUBS = 32
/** Half of the first page, which has the Spaces. That is enough for about 70. */
private const val MAX_SPACES_BYTES = 8_000

private val fingerprintJson = Json { encodeDefaults = true }

/** One server's slots. Both fail when it doesn't answer. */
internal interface SlotServer {
    suspend fun get(slotId: String): Pair<Long, ByteArray>?
    /** Fails too when the server has this revision or a newer one. */
    suspend fun put(slotId: String, revision: Long, sealed: ByteArray)
}

/** What the contact list needs from the rest of the app. */
internal interface DirectoryPhone {
    val bundle: PersistedBetaBundle
    fun commitBundle(next: PersistedBetaBundle)
    fun slots(address: String): SlotServer
    /** Takes over a list that this phone didn't know. */
    fun adopt(stored: StoredDirectory)
}

/** [incomplete] means that a page of it couldn't be reached. */
internal class StoredDirectory(val payload: RecoveryDirectoryPayload?, val unreached: Set<String>, val incomplete: Boolean)

/** What the next upload still has to look at after a restore from [stored]. */
internal fun PersistedBetaBundle.withDirectoryChecked(stored: StoredDirectory): PersistedBetaBundle {
    val revision = stored.payload?.revision ?: 0L
    val again = if (stored.incomplete) appState.relayUrls.map { it.trim().trimEnd('/') } else stored.unreached
    return copy(directoryRevision = revision, directoryUnchecked = again.associateWith { if (stored.incomplete) 0L else revision })
}

/** With those that are still waiting to be rejoined, or the next upload would erase them. */
internal fun PersistedBetaBundle.spacesToRestore(): List<RecoverySpaceEntry> =
    (appState.spaces.map { RecoverySpaceEntry(it.id, it.activeHubUrl) } + pendingSpaceRestores).distinctBy { it.spaceId }.sortedBy { it.spaceId }

/** The contact list as it is now, and a fingerprint that only changes with what is worth an upload. */
internal fun PersistedBetaBundle.directorySnapshot(): Pair<RecoveryDirectoryPayload, String> {
    val app = appState
    val now = PlatformCrypto.nowEpochMillis()
    val contacts = app.conversations.filterNot { it.groupOnly }.map { chat ->
        val meta = conversationMeta[chat.id]
        RecoveryContactEntry(
            conversationId = chat.id,
            peerAccountIdHex = chat.peerAccountIdHex,
            title = chat.title,
            originOperatorUrl = meta?.originOperatorUrl.orEmpty(),
            isOwner = meta?.isOwner == true,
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
        relayUrls = app.relayUrls,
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
        knownSpaceHubs = knownSpaceHubs.takeLast(MAX_RECOVERY_HUBS),
    )
    // The time of a chat is that of the oldest message still in the state, so it moves with every new message.
    val stable = payload.copy(updatedAtMs = 0L, contacts = contacts.map { it.copy(createdAtMs = 0L) })
    return payload to PlatformCrypto.sha256(fingerprintJson.encodeToString(stable).encodeToByteArray()).toHexLower()
}

internal class DirectorySync(private val app: DirectoryPhone, private val dirKey: ByteArray, private val memory: BackupMemory) {
    private val account = app.bundle.appState.meAccountIdHex
    private val own = app.bundle.appState.relayUrls.map { it.trim().trimEnd('/') }.distinct()

    private suspend fun open(server: String, slotId: String): RecoveryDirectoryPayload? =
        app.slots(server).get(slotId)?.let { (revision, sealed) ->
            // The number is only true if the page opens. A server could make up one that leaves no room for the next.
            runCatching { RecoveryBackupCrypto.openDirectory(dirKey, account, slotId, revision, sealed) }.getOrNull()
        }

    private fun slot(page: Int, set: Int = 0) = RecoveryBackupCrypto.directoryPageSlotId(dirKey, page, set)

    /** The newest list on the servers in [from], with the contacts of all its pages. */
    suspend fun read(from: List<String> = own): StoredDirectory {
        val unreachable = mutableSetOf<String>()
        suspend fun newest(slotId: String, servers: List<String>) = servers.mapNotNull { server ->
            try {
                open(server, slotId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                unreachable += server
                null
            }
        }.sortedByDescending { it.revision }

        val first = newest(slot(0), from).firstOrNull()
        val unreached = unreachable.toSet()
        if (first == null) return StoredDirectory(null, unreached, incomplete = false)
        unreachable.clear()
        var incomplete = false
        val further = (1 until first.pages.coerceIn(1, RecoveryBackupCrypto.MAX_OLD_DIRECTORY_PAGES)).flatMap { page ->
            val found = newest(slot(page, first.pageSet), own)
            val same = found.firstOrNull { it.revision == first.revision && it.updatedAtMs == first.updatedAtMs }
            if (same == null && unreachable.isNotEmpty()) incomplete = true
            // Older apps could leave pages of different lists behind. Most of the contacts are better than none.
            (same ?: found.firstOrNull())?.contacts.orEmpty()
        }
        return StoredDirectory(first.copy(contacts = (first.contacts + further).distinctBy { it.conversationId }), unreached, incomplete)
    }

    /** True if something was uploaded. Fails if no server has the list as it is now. */
    suspend fun run(force: Boolean): Boolean {
        val hash = app.bundle.directorySnapshot().second
        val due = own.filter {
            force || app.bundle.directoryOn[it] != hash && memory.nowMs() >= (memory.directoryRetryAtMs[it] ?: 0L)
        }
        if (due.isEmpty()) return false
        val stored = mutableMapOf<String, RecoveryDirectoryPayload?>()
        for (server in due) atServer(server) { stored[server] = open(server, slot(0)) }

        // Lists that a restore couldn't see. The numbers alone don't tell, because this phone went on counting by itself.
        val unseen = stored.entries.filter { (server, page) ->
            val known = app.bundle.directoryUnchecked[server]
                ?: if (server in app.bundle.directoryOn) Long.MAX_VALUE else app.bundle.directoryRevision
            page != null && page.revision > known
        }.sortedBy { it.value?.revision }
        for ((server, _) in unseen) {
            val list = read(listOf(server))
            app.adopt(list)
            if (list.payload == null || list.incomplete) {
                due.forEach { memory.directoryRetryAtMs[it] = memory.nowMs() + SERVER_RETRY_MS }
                throw IOException("The stored contact list can’t be read completely yet")
            }
        }
        if (app.bundle.directoryUnchecked.keys.any { it in stored }) {
            app.commitBundle(app.bundle.copy(directoryUnchecked = app.bundle.directoryUnchecked - stored.keys))
        }

        if (stored.isNotEmpty()) {
            val (snapshot, newHash) = app.bundle.directorySnapshot()
            val revision = maxOf(app.bundle.directoryRevision, stored.values.maxOf { it?.revision ?: 0L }) + 1
            val pages = RecoveryBackupCrypto.splitDirectory(snapshot.copy(revision = revision))
            // Saved first, so that an upload that is cut off never shares its number with the next one.
            app.commitBundle(
                app.bundle.copy(
                    directoryRevision = revision,
                    appState = app.bundle.appState.copy(
                        chatsNotInBackup = snapshot.contacts.size - pages.sumOf { it.contacts.size },
                        spacesNotInBackup = app.bundle.spacesToRestore().size - snapshot.spaces.size,
                    ),
                ),
            )
            for ((server, before) in stored) atServer(server) {
                upload(server, pages, set = if (before?.pageSet == 0) 1 else 0)
                app.commitBundle(app.bundle.copy(directoryOn = app.bundle.directoryOn.filterKeys { it in own } + (server to newHash)))
            }
        }
        val current = app.bundle.directorySnapshot().second
        if (own.none { app.bundle.directoryOn[it] == current }) throw IOException("No server has the contact list yet")
        return stored.isNotEmpty()
    }

    private suspend fun upload(server: String, pages: List<RecoveryDirectoryPayload>, set: Int) {
        for (page in pages.indices.reversed()) {
            val slotId = slot(page, set)
            val sealed = if (page == 0) RecoveryBackupCrypto.sealDirectory(dirKey, account, slotId, pages[0].copy(pageSet = set))
                else RecoveryBackupCrypto.sealDirectory(dirKey, account, slotId, pages[page], RecoveryBackupCrypto.DIRECTORY_FURTHER_BUCKET_BYTES)
            app.slots(server).put(slotId, pages[page].revision, sealed)
        }
    }

    /** A server that fails is left alone for a minute. The others go on. */
    private suspend fun atServer(server: String, work: suspend () -> Unit) {
        try {
            work()
            memory.directoryRetryAtMs.remove(server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            memory.directoryRetryAtMs[server] = memory.nowMs() + SERVER_RETRY_MS
        }
    }
}
