package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
// Layer 2: Zero-Knowledge Encrypted Recovery Directory (fixed-size pages)
// =============================================================================

private class ControllerDirectoryPhone(private val app: AndroidHaydnBetaController) : DirectoryPhone {
    private val servers = mutableMapOf<String, SlotServer>()
    override val bundle get() = app.bundle
    override fun commitBundle(next: PersistedBetaBundle) = app.commitBundle(next)
    override fun slots(address: String) = servers.getOrPut(address) { RelaySlotServer(app, address) }
    override fun adopt(stored: StoredDirectory) = app.restoreDirectory(stored, late = true)
}

private class RelaySlotServer(private val app: AndroidHaydnBetaController, address: String) : SlotServer {
    // Only this server is asked, but the request still goes through another one of the user's.
    private val relay = app.relayClientFor(listOf(address), through = app.bundle.appState.relayUrls)

    override suspend fun get(slotId: String): Pair<Long, ByteArray>? {
        var answered = true
        val found = relay.getBackupSlotCandidates(slotId, app.proofSigner("GET", "/v1/backup/slots/$slotId"), onUnreachable = { answered = false })
        return if (answered) found.firstOrNull() else throw IOException("The backup server didn’t answer")
    }

    override suspend fun put(slotId: String, revision: Long, sealed: ByteArray) {
        relay.putBackupSlot(slotId, revision, sealed, app.proofSigner("PUT", "/v1/backup/slots/$slotId", sealed))
    }
}

internal suspend fun AndroidHaydnBetaController.syncRecoveryDirectoryLocked(force: Boolean): Boolean {
    val app = bundle.appState
    if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || !app.relayConnected) {
        return false
    }
    val (dirKey, archiveKey) = stateStore.readBackupSubkeys(app.meAccountIdHex) ?: return false
    archiveKey.fill(0)
    return try {
        DirectorySync(ControllerDirectoryPhone(this), dirKey, backupMemory).run(force)
    } finally {
        dirKey.fill(0)
    }
}

// =============================================================================
// Automatic Layer 2 + Layer 3 Restore during 24-Word / `.haydn-backup` Recovery
// =============================================================================

internal suspend fun AndroidHaydnBetaController.restoreDirectoryAndArchiveFromRelayLocked(subkeys: RecoveryBackupCrypto.RecoverySubkeys) {
    val app = bundle.appState
    if (!app.isOnboarded || app.meAccountIdHex.isEmpty()) return
    val stored = DirectorySync(ControllerDirectoryPhone(this), subkeys.dirKey, backupMemory).read()
    restoreDirectory(stored, late = false)
    commitBundle(bundle.withDirectoryChecked(stored))
    restoreMessages(subkeys)
}

/**
 * Honor AGENTS.md §2.5 (no silent group recreation on lost device): restored conversations appear as read-only history
 * with contact identity preserved, ready for the user to start a fresh private chat whenever they choose.
 */
private fun AndroidHaydnBetaController.restoreDirectory(stored: StoredDirectory, late: Boolean) {
    val directory = stored.payload ?: return
    val turnedOff = !directory.messageBackupEnabled
    if (late && turnedOff && bundle.appState.messageBackupEnabled) {
        // It was off before this restore, which only learns it now.
        commitBundle(bundle.withoutMessageBackup(bundle.appState.relayUrls.map { it.trim().trimEnd('/') }, PlatformCrypto.nowEpochMillis()))
    }
    commitBundle(
        bundle.copy(
            directoryBackupOffAtMs = if (turnedOff) directory.updatedAtMs else 0L,
            // Another server's list may have named others that couldn't be reached yet. Their hub knows if they are gone.
            pendingSpaceRestores = (directory.spaces + bundle.pendingSpaceRestores).distinctBy { it.spaceId },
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
    val chunkChats = mutableMapOf<String, String>()
    // What was just read from a server doesn't have to be looked for there again.
    val copies = mutableMapOf<String, BackupCopy>()
    for (ref in manifest?.chunks.orEmpty()) {
        val id = ref.objectIdHex
        val opened = runCatching {
            var server = ""
            val ct = requireNotNull(relay.getBackupChunk(id, proofSigner("GET", "/v1/backup/chunks/$id"), onFound = { server = it.trim().trimEnd('/') }))
            RecoveryBackupCrypto.openArchiveChunk(subkeys.archiveKey, account, id, ref.sha256Hex, ct).messages
                .also { copies[server] = (copies[server] ?: BackupCopy()).let { it.copy(chunks = it.chunks + id) } }
        }.getOrNull()
        if (opened == null) missing[id] = PlatformCrypto.nowEpochMillis() else {
            messages += opened
            opened.mainChat()?.let { chunkChats[id] = it }
        }
    }
    val ids = messages.map { it.backupId }.distinct()
    val restored = bundle.appState.conversations.count { it.isReadOnlyArchive }
    commitBundle(
        bundle.copy(
            archiveManifestSlotIdHex = slotId,
            archiveManifestRevision = manifest?.revision ?: 0L,
            archivedChunkRefs = manifest?.chunks.orEmpty(),
            archivedMessageEventIds = ids,
            backupChunkChats = chunkChats,
            backupCopies = bundle.backupCopies + copies,
            restoredBackupRevision = manifest?.takeIf { it.complete }?.revision ?: 0L,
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
