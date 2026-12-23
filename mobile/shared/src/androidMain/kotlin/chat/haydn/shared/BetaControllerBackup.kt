package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val backupFingerprintJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * Layer 1, Layer 2, and Layer 3 zero-knowledge backup & restore orchestration for
 * [AndroidHaydnBetaController].
 */
internal suspend fun AndroidHaydnBetaController.exportEncryptedKeyBackupInternal(
    passphrase: CharArray,
    explicitWords: List<String>?,
): Result<String> = serializedTx {
    try {
        runCatching {
            val app = bundle.appState
            require(app.isOnboarded && app.storageInitState == StorageInitState.READY) {
                "Create or restore your account before exporting a backup."
            }
            val words = resolveWordsForExport(app.meAccountIdHex, explicitWords)
            val passCopy = passphrase.copyOf()
            try {
                withContext(Dispatchers.Default) {
                    HaydnKeyBackup.exportWithPassword(
                        words = words,
                        passphrase = passCopy,
                        displayName = app.meName,
                        createdAtMs = PlatformCrypto.nowEpochMillis(),
                        servers = app.relayUrls,
                    )
                }
            } finally {
                passCopy.fill('\u0000')
            }
        }
    } finally {
        passphrase.fill('\u0000')
    }
}

internal suspend fun AndroidHaydnBetaController.exportEncryptedKeyBackupWithPasskeyInternal(
    prfDeriver: HaydnKeyBackup.PasskeyPrfKeyDeriver,
    explicitWords: List<String>?,
): Result<String> = serializedTx {
    runCatching {
        val app = bundle.appState
        require(app.isOnboarded && app.storageInitState == StorageInitState.READY) {
            "Create or restore your account before exporting a backup."
        }
        val words = resolveWordsForExport(app.meAccountIdHex, explicitWords)
        HaydnKeyBackup.exportWithPasskeyPrf(
            words = words,
            prfDeriver = prfDeriver,
            displayName = app.meName,
            createdAtMs = PlatformCrypto.nowEpochMillis(),
            servers = app.relayUrls,
        )
    }
}

internal suspend fun AndroidHaydnBetaController.importEncryptedKeyBackupInternal(
    rawBackupJson: String,
    passphrase: CharArray,
): Result<HaydnKeyBackup.DecryptedKeyBackup> =
    try {
        runCatching {
            val passCopy = passphrase.copyOf()
            try {
                withContext(Dispatchers.Default) {
                    HaydnKeyBackup.importWithPassword(rawBackupJson, passCopy)
                }
            } finally {
                passCopy.fill('\u0000')
            }
        }
    } finally {
        passphrase.fill('\u0000')
    }

internal suspend fun AndroidHaydnBetaController.importEncryptedKeyBackupWithPasskeyInternal(
    rawBackupJson: String,
    prfDeriver: HaydnKeyBackup.PasskeyPrfKeyDeriver,
): Result<HaydnKeyBackup.DecryptedKeyBackup> = runCatching {
    HaydnKeyBackup.importWithPasskeyPrf(rawBackupJson, prfDeriver)
}

private suspend fun AndroidHaydnBetaController.resolveWordsForExport(
    meAccountIdHex: String,
    explicitWords: List<String>?,
): List<String> {
    val sealedWords = stateStore.readPendingRecoveryWords(meAccountIdHex)
    val chosen = when {
        explicitWords != null && explicitWords.isNotEmpty() -> {
            val cleaned = explicitWords.map { it.trim().lowercase() }
            require(cleaned.size == 24 && Bip39.validate24Words(cleaned)) {
                HaydnErrorCopy.CHECK_WORDS
            }
            // Verify supplied words match the active account before exporting!
            val seed = Bip39.toSeed64(cleaned)
            val seedHex = seed.toHexLower()
            seed.fill(0)
            val derived = p0Engine.deriveIdentity(HaydnConstants.IDENTITY_NAMESPACE, seedHex)
            require(derived.accountIdHex == meAccountIdHex) {
                "Those 24 words belong to a different account."
            }
            cleaned
        }
        sealedWords != null -> sealedWords
        else -> error("Your 24 recovery words were already cleared from this phone. Enter them once to export an encrypted backup file.")
    }
    return chosen
}

// =============================================================================
// Layer 2: Zero-Knowledge Encrypted Recovery Directory (16 KiB fixed bucket)
// =============================================================================

private fun AndroidHaydnBetaController.buildCurrentDirectorySnapshot(): Pair<RecoveryDirectoryPayload, String> {
    val app = bundle.appState
    val contacts = app.conversations.filterNot { it.groupOnly }.map { chat ->
        val meta = bundle.conversationMeta[chat.id]
        RecoveryContactEntry(
            conversationId = chat.id,
            peerAccountIdHex = chat.peerAccountIdHex,
            title = chat.title,
            originOperatorUrl = meta?.originOperatorUrl.orEmpty(),
            isOwner = meta?.isOwner == true,
            archived = chat.isReadOnlyArchive,
            createdAtMs = chat.messages.firstOrNull()?.createdAtMs ?: 0L,
            isGroup = chat.isGroup,
            memberNames = if (chat.isGroup) chat.memberNames else emptyList(),
        )
    }.sortedBy { it.conversationId }
    val nextRev = (bundle.directoryRevision + 1L).coerceAtLeast(1L)
    val payload = RecoveryDirectoryPayload(
        version = 1,
        revision = nextRev,
        updatedAtMs = PlatformCrypto.nowEpochMillis(),
        displayName = app.meName,
        relayUrls = app.relayUrls,
        contacts = contacts,
        messageBackupEnabled = app.messageBackupEnabled,
        // Keep Spaces that are still waiting to be rejoined, or this upload would erase them.
        spaces = (
            app.spaces.map { RecoverySpaceEntry(it.id, it.activeHubUrl) } +
                bundle.pendingSpaceRestores
            ).distinctBy { it.spaceId }.sortedBy { it.spaceId }.take(MAX_RECOVERY_SPACES),
        usernameKeyPrivHex = bundle.sealedIntroPrivHex,
        usernameKeyPubHex = bundle.sealedIntroPubHex,
        knownSpaceHubs = bundle.knownSpaceHubs.takeLast(MAX_RECOVERY_SPACES),
    )
    // Deterministic change hash ignoring revision & updatedAtMs so idle syncs never upload duplicates!
    val fingerprintInput = backupFingerprintJson.encodeToString(
        payload.copy(revision = 0L, updatedAtMs = 0L),
    )
    val hashHex = PlatformCrypto.sha256(fingerprintInput.encodeToByteArray()).toHexLower()
    return payload to hashHex
}

internal suspend fun AndroidHaydnBetaController.syncRecoveryDirectoryLocked(force: Boolean, caughtUp: Boolean = false): Boolean {
    val app = bundle.appState
    if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || !app.relayConnected) {
        return false
    }
    val subkeys = stateStore.readBackupSubkeys(app.meAccountIdHex) ?: return false
    val (dirKey, archiveKey) = subkeys
    try {
        val slotId = bundle.directorySlotIdHex.ifEmpty {
            RecoveryBackupCrypto.hmacSha256(dirKey, "haydn.recovery.dir.slot.v1".encodeToByteArray()).toHexLower()
        }
        val (payload, contentHash) = buildCurrentDirectorySnapshot()
        if (!force && contentHash == bundle.directoryLastSyncedHashHex && bundle.directoryRevision >= 1L) {
            return false
        }
        val pages = RecoveryBackupCrypto.splitDirectory(payload)
        var conflict = false
        try {
            var holders: Set<String>? = null
            // The first page says how many there are, so it goes last.
            for ((page, content) in pages.withIndex().reversed()) {
                val pageSlotId = if (page == 0) slotId else RecoveryBackupCrypto.directoryPageSlotId(dirKey, page)
                val ciphertext = RecoveryBackupCrypto.sealDirectory(dirKey, app.meAccountIdHex, pageSlotId, content)
                val stored = relayClient().putBackupSlot(
                    slotIdHex = pageSlotId,
                    revision = payload.revision,
                    ciphertext = ciphertext,
                    proofForOp = proofSigner("PUT", "/v1/backup/slots/$pageSlotId", ciphertext),
                    onConflict = { conflict = true },
                ).toSet()
                holders = holders?.intersect(stored) ?: stored
                if (holders.isEmpty()) throw IOException("No server has the whole contact list")
            }
        } catch (e: IllegalStateException) {
            if (e is CancellationException) throw e
            catchUpWithStoredDirectory(dirKey, slotId, pages.size, payload)
            throw e
        }
        if (conflict && !caughtUp) {
            catchUpWithStoredDirectory(dirKey, slotId, pages.size, payload)
            // Once more on top of what was found. A server that still refuses then is only left out itself.
            check(bundle.directoryRevision > 0L) { "The stored contact list can’t be read completely yet" }
            return syncRecoveryDirectoryLocked(force = true, caughtUp = true)
        }
        commitBundle(
            bundle.copy(
                directorySlotIdHex = slotId,
                directoryRevision = payload.revision,
                directoryLastSyncedHashHex = contentHash,
                appState = bundle.appState.copy(chatsNotInBackup = payload.contacts.size - pages.sumOf { it.contacts.size }),
            ),
        )
        return true
    } finally {
        dirKey.fill(0)
        archiveKey.fill(0)
    }
}

/**
 * The server holds a newer copy than this phone knows of: an upload whose answer was lost, or a restore that never
 * got through. The next sync then uploads on top of it.
 */
private suspend fun AndroidHaydnBetaController.catchUpWithStoredDirectory(
    dirKey: ByteArray,
    slotId: String,
    pages: Int,
    mine: RecoveryDirectoryPayload,
) {
    if (bundle.directoryRevision == 0L) {
        val directory = readDirectory(dirKey, slotId)
        // Another server may just have taken this phone's own list.
        if (directory?.payload?.updatedAtMs != mine.updatedAtMs) restoreDirectory(directory, late = true)
        if (bundle.directoryRevision > 0L || directory?.incomplete == true) return
    }
    val stored = (0 until pages).flatMap { page ->
        val pageSlotId = if (page == 0) slotId else RecoveryBackupCrypto.directoryPageSlotId(dirKey, page)
        relayClient().getBackupSlotCandidates(pageSlotId, proofSigner("GET", "/v1/backup/slots/$pageSlotId"))
            .filter { (rev, ct) ->
                runCatching { RecoveryBackupCrypto.openDirectory(dirKey, bundle.appState.meAccountIdHex, pageSlotId, rev, ct) }.isSuccess
            }
            .map { it.first }
    }.maxOrNull() ?: return
    if (stored > bundle.directoryRevision) commitBundle(bundle.copy(directoryRevision = stored))
}

/** [incomplete] means that a page couldn't be reached. */
private class StoredDirectory(val payload: RecoveryDirectoryPayload, val incomplete: Boolean)

/** The newest directory on any server, with the contacts of all its pages. */
private suspend fun AndroidHaydnBetaController.readDirectory(dirKey: ByteArray, slotId: String): StoredDirectory? {
    val account = bundle.appState.meAccountIdHex
    val relay = relayClient()
    suspend fun read(pageSlotId: String, onUnreachable: (String) -> Unit = {}): RecoveryDirectoryPayload? =
        runCatching { relay.getBackupSlotCandidates(pageSlotId, proofSigner("GET", "/v1/backup/slots/$pageSlotId"), onUnreachable) }
            .getOrDefault(emptyList())
            .firstNotNullOfOrNull { (rev, ct) ->
                runCatching { RecoveryBackupCrypto.openDirectory(dirKey, account, pageSlotId, rev, ct) }.getOrNull()
            }

    val first = read(slotId) ?: return null
    var incomplete = false
    val further = (1 until first.pages.coerceIn(1, RecoveryBackupCrypto.MAX_DIRECTORY_PAGES)).flatMap { page ->
        var unreachable = false
        val content = read(RecoveryBackupCrypto.directoryPageSlotId(dirKey, page)) { unreachable = true }
        if (content == null && unreachable) incomplete = true
        content?.contacts.orEmpty()
    }
    return StoredDirectory(first.copy(contacts = (first.contacts + further).distinctBy { it.conversationId }), incomplete)
}

// =============================================================================
// Automatic Layer 2 + Layer 3 Restore during 24-Word / `.haydn-backup` Recovery
// =============================================================================

internal suspend fun AndroidHaydnBetaController.restoreDirectoryAndArchiveFromRelayLocked(subkeys: RecoveryBackupCrypto.RecoverySubkeys) {
    val app = bundle.appState
    if (!app.isOnboarded || app.meAccountIdHex.isEmpty()) return
    restoreDirectory(readDirectory(subkeys.dirKey, subkeys.dirSlotIdHex), late = false)
    restoreMessages(subkeys)
}

/**
 * Honor AGENTS.md §2.5 (no silent group recreation on lost device): restored conversations appear as read-only history
 * with contact identity preserved, ready for the user to start a fresh private chat whenever they choose.
 */
private fun AndroidHaydnBetaController.restoreDirectory(stored: StoredDirectory?, late: Boolean) {
    val directory = stored?.payload ?: return
    val turnedOff = !directory.messageBackupEnabled
    if (late && turnedOff && bundle.appState.messageBackupEnabled) {
        // It was off before this restore, which only learns it now.
        commitBundle(bundle.withoutMessageBackup(bundle.appState.relayUrls.map { it.trim().trimEnd('/') }, PlatformCrypto.nowEpochMillis()))
    }
    commitBundle(
        bundle.copy(
            // Still 0 while a page is out of reach, so the next upload finds the stored one first and reads it again.
            directoryRevision = if (stored.incomplete) 0L else directory.revision,
            directoryBackupOffAtMs = if (turnedOff) directory.updatedAtMs else 0L,
            pendingSpaceRestores = directory.spaces,
            knownSpaceHubs = (directory.knownSpaceHubs + bundle.knownSpaceHubs).distinct(),
            oldChatsToClose = bundle.withOldChats(directory.contacts),
            // A key this install made is already published with the username.
            sealedIntroPrivHex = if (late && bundle.sealedIntroPrivHex.isNotEmpty()) bundle.sealedIntroPrivHex
                else directory.usernameKeyPrivHex.ifEmpty { bundle.sealedIntroPrivHex },
            sealedIntroPubHex = if (late && bundle.sealedIntroPubHex.isNotEmpty()) bundle.sealedIntroPubHex
                else directory.usernameKeyPubHex.ifEmpty { bundle.sealedIntroPubHex },
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.withRestoredContacts(directory.contacts),
                messageBackupEnabled = if (late) bundle.appState.messageBackupEnabled else directory.messageBackupEnabled,
                lastSyncLabel = if (directory.contacts.isEmpty()) bundle.appState.lastSyncLabel
                    else "Restored ${directory.contacts.size} contacts",
            ),
        ),
    )
    eraseKeysOfOldChats(directory.contacts.map { it.conversationId })
}

/** Adds chats that aren't here yet. One that came back earlier with its messages only gets its name now. */
internal fun List<BetaConversation>.withRestoredContacts(contacts: List<RecoveryContactEntry>): List<BetaConversation> {
    val byId = associateBy { it.id }.toMutableMap()
    for (entry in contacts) {
        val known = byId[entry.conversationId]
        if (known != null && (known.peerAccountIdHex.isNotEmpty() || known.isGroup || !known.isReadOnlyArchive)) continue
        byId[entry.conversationId] = (known ?: BetaConversation(
            id = entry.conversationId,
            title = "",
            coppiceGroupIdHex = entry.conversationId,
            peerAccountIdHex = "",
            isLocalCoppiceBacked = false,
            isReadOnlyArchive = true,
        )).copy(
            title = entry.title.ifBlank { if (entry.isGroup) "Restored group" else "Restored contact" },
            peerAccountIdHex = entry.peerAccountIdHex,
            isGroup = entry.isGroup,
            memberNames = entry.memberNames,
        )
    }
    return byId.values.toList()
}

private suspend fun AndroidHaydnBetaController.restoreMessages(subkeys: RecoveryBackupCrypto.RecoverySubkeys) {
    val account = bundle.appState.meAccountIdHex
    val relay = relayClient()
    val own = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }
    val slotId = subkeys.archiveManifestSlotIdHex
    val unreachable = mutableSetOf<String>()
    val manifest = runCatching {
        relay.getBackupSlotCandidates(slotId, proofSigner("GET", "/v1/backup/slots/$slotId"), onUnreachable = { unreachable += it.trim().trimEnd('/') })
    }.onFailure { unreachable += own }.getOrDefault(emptyList()).firstNotNullOfOrNull { (rev, ct) ->
        runCatching { RecoveryBackupCrypto.openArchiveManifest(subkeys.archiveKey, account, slotId, rev, ct) }.getOrNull()
    }
    // The user turned the backup off, but a server kept it. It is neither used nor turned on again.
    if (!bundle.appState.messageBackupEnabled && (manifest == null || manifest.updatedAtMs <= bundle.directoryBackupOffAtMs)) {
        commitBundle(
            bundle.copy(archiveManifestSlotIdHex = slotId, archivedChunkRefs = manifest?.chunks.orEmpty())
                .withoutMessageBackup(own, PlatformCrypto.nowEpochMillis()),
        )
        return
    }

    val messages = mutableListOf<ArchivedTextMessage>()
    val missing = mutableMapOf<String, Long>()
    for (ref in manifest?.chunks.orEmpty()) {
        val id = ref.objectIdHex
        val opened = runCatching {
            val ct = requireNotNull(relay.getBackupChunk(id, proofSigner("GET", "/v1/backup/chunks/$id")))
            RecoveryBackupCrypto.openArchiveChunk(subkeys.archiveKey, account, id, ref.sha256Hex, ct).messages
        }.getOrNull()
        if (opened == null) missing[id] = PlatformCrypto.nowEpochMillis() else messages += opened
    }
    val ids = messages.map { it.eventIdHex }.distinct()
    val restored = bundle.appState.conversations.count { it.isReadOnlyArchive }
    commitBundle(
        bundle.copy(
            archiveManifestSlotIdHex = slotId,
            archiveManifestRevision = manifest?.revision ?: 0L,
            archivedChunkRefs = manifest?.chunks.orEmpty(),
            archivedMessageEventIds = ids,
            missingBackupChunks = missing,
            backupUnchecked = unreachable.toList(),
            appState = bundle.appState.copy(
                conversations = messages.groupBy { it.conversationId }.entries.fold(bundle.appState.conversations) { chats, (chat, list) ->
                    chats.withArchived(list.map { it.toMessage(formatTime(it.createdAtMs)) }, chat)
                },
                messageBackupEnabled = manifest != null || bundle.appState.messageBackupEnabled,
                restoringMessages = missing.isNotEmpty(),
                lastSyncLabel = when {
                    ids.isEmpty() -> bundle.appState.lastSyncLabel
                    restored > 0 -> "Restored $restored chats · ${ids.size} messages"
                    else -> "Restored ${ids.size} messages"
                },
            ),
        ),
    )
}

private const val MAX_RECOVERY_SPACES = 32


/**
 * Reopens restored Spaces. A hub that cannot be reached stays queued for a later sync. A Space the hub
 * no longer lists for this account (left, removed or deleted) is dropped, not joined again.
 */
internal suspend fun AndroidHaydnBetaController.restorePendingSpacesLocked() {
    val selectedSpace = bundle.appState.activeSpaceId
    val selectedChannel = bundle.appState.activeSpaceChannelId
    for ((hub, entries) in bundle.pendingSpaceRestores.groupBy { it.hubUrl }) {
        // The hub's list also carries the current invite code, which may have changed since the backup.
        val mine = runCatching { spaceClient().listSpaces(listOf(hub), bundle.appState.meAccountIdHex).second }
            .getOrNull() ?: continue
        val settled = entries.filter { entry ->
            val manifest = mine.firstOrNull { it.spaceId == entry.spaceId }
            manifest == null || bundle.appState.spaces.any { it.id == entry.spaceId } ||
                runCatching { joinSpaceLocked(entry.spaceId, manifest.inviteCode, hub) }.recoverCatching {
                    if ((it as? NotDoneException)?.userMessage != HaydnErrorCopy.SPACE_MOVED) throw it
                    // It moved since the backup. The user decides about hubs this phone doesn't know.
                    val space = BetaSpace(manifest, activeHubUrl = hub, membershipVerified = true, agreedHubs = listOf(hub))
                    commitBundle(bundle.copy(appState = bundle.appState.copy(spaces = bundle.appState.spaces + space)))
                }.isSuccess
        }
        commitBundle(bundle.copy(pendingSpaceRestores = bundle.pendingSpaceRestores - settled.toSet()))
    }
    // Joining selects a Space. Do not switch away from one the user is already in.
    if (selectedSpace != null && selectedSpace != bundle.appState.activeSpaceId) {
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(activeSpaceId = selectedSpace, activeSpaceChannelId = selectedChannel),
            ),
        )
    }
}
