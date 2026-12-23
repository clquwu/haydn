package chat.haydn.shared

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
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

/** The words as they are used, or an error if they aren't those of [accountIdHex]. */
internal suspend fun AndroidHaydnBetaController.checkRecoveryWords(accountIdHex: String, words: List<String>): List<String> {
    val cleaned = words.map { it.trim().lowercase() }
    require(cleaned.size == 24 && Bip39.validate24Words(cleaned)) { HaydnErrorCopy.CHECK_WORDS }
    val seed = Bip39.toSeed64(cleaned)
    val seedHex = seed.toHexLower()
    seed.fill(0)
    val derived = p0Engine.deriveIdentity(HaydnConstants.IDENTITY_NAMESPACE, seedHex)
    require(derived.accountIdHex == accountIdHex) { "Those 24 words belong to a different account." }
    return cleaned
}

private suspend fun AndroidHaydnBetaController.resolveWordsForExport(
    meAccountIdHex: String,
    explicitWords: List<String>?,
): List<String> {
    val sealedWords = stateStore.readPendingRecoveryWords(meAccountIdHex)
    val chosen = when {
        explicitWords != null && explicitWords.isNotEmpty() -> checkRecoveryWords(meAccountIdHex, explicitWords)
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

    override suspend fun delete(slotId: String) {
        if (!relay.deleteBackupSlot(slotId, app.proofSigner("DELETE", "/v1/backup/slots/$slotId"))) throw IOException("The backup server didn’t answer")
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
    commitBundle(bundle.withDirectory(directory, late, PlatformCrypto.nowEpochMillis()))
    eraseKeysOfOldChats(directory.contacts.map { it.conversationId })
}

/** [late] for a list that was only found after the restore, when this phone is already in use. */
internal fun PersistedBetaBundle.withDirectory(directory: RecoveryDirectoryPayload, late: Boolean, nowMs: Long): PersistedBetaBundle {
    val backupOn = directory.messageBackupEnabled
    // Servers that were away answer in any order, so the newest list decides, unless the user already did.
    val decides = !late || (directory.updatedAtMs > backupSettingAtMs && (appState.messageBackupEnabled || backupSettingAtMs > 0L))
    val before = if (late && decides && !backupOn && appState.messageBackupEnabled) withBackupFoundOff(appState.relayUrls.map { it.trim().trimEnd('/') }, nowMs) else this
    // A restored chat can't hear about new names itself.
    val newNames = late && restoredNamesAtMs in 1 until directory.updatedAtMs
    return before.copy(
        restoredNamesAtMs = maxOf(restoredNamesAtMs, directory.updatedAtMs),
        backupSettingAtMs = if (decides) directory.updatedAtMs else backupSettingAtMs,
        // Another server's list may have named others that couldn't be reached yet. Their hub knows if they are gone.
        pendingSpaceRestores = (directory.spaces + pendingSpaceRestores).distinctBy { it.spaceId }
            .filter { entry -> entry.spaceId !in removedSpaces && appState.spaces.none { it.id == entry.spaceId } },
        knownSpaceHubs = (directory.knownSpaceHubs + knownSpaceHubs).distinct(),
        // Once the restore is over, only another phone in use can have written a list that is new here.
        oldChatsToClose = if (late && directoryUnchecked.isEmpty()) oldChatsToClose else withOldChats(directory.contacts),
        oldOwnChats = oldOwnChats + oldOwnChatsIn(directory.contacts),
        // A key this install made is already published with the username.
        sealedIntroPrivHex = if (late && sealedIntroPrivHex.isNotEmpty()) sealedIntroPrivHex else directory.usernameKeyPrivHex.ifEmpty { sealedIntroPrivHex },
        sealedIntroPubHex = if (late && sealedIntroPubHex.isNotEmpty()) sealedIntroPubHex else directory.usernameKeyPubHex.ifEmpty { sealedIntroPubHex },
        appState = before.appState.copy(
            conversations = appState.conversations.withRestoredContacts(directory.contacts, newNames),
            messageBackupEnabled = if (decides) backupOn else appState.messageBackupEnabled,
            lastSyncLabel = if (directory.contacts.isEmpty()) appState.lastSyncLabel else "Restored ${directory.contacts.size} contacts",
        ),
    )
}

/** Adds chats that aren't here yet. One that came back earlier with its messages only gets its name now. [newNames] also replace those that were restored. */
internal fun List<BetaConversation>.withRestoredContacts(contacts: List<RecoveryContactEntry>, newNames: Boolean = false): List<BetaConversation> {
    val byId = associateBy { it.id }.toMutableMap()
    for (entry in contacts) {
        val known = byId[entry.conversationId]
        if (known != null && (known.peerAccountIdHex.isNotEmpty() || known.isGroup || !known.isReadOnlyArchive)) {
            if (newNames && known.isReadOnlyArchive && !known.isLocalCoppiceBacked) {
                byId[entry.conversationId] = known.copy(title = entry.title.ifBlank { known.title }, memberNames = entry.memberNames.ifEmpty { known.memberNames })
            }
            continue
        }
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

/** Until the restore looked at a server, whatever that one has counts as unknown here, also after the app was closed in between. */
internal fun PersistedBetaBundle.withNothingRestoredYet(): PersistedBetaBundle {
    val servers = appState.relayUrls.map { it.trim().trimEnd('/') }
    return copy(directoryUnchecked = servers.associateWith { 0L }, backupUnchecked = servers)
}

/** What the [servers] say, all asked at once, in their order. The ones that fail are left out. */
internal suspend fun <T> answersOf(servers: List<String>, ask: suspend (String) -> T): Map<String, T> = coroutineScope {
    servers.map { server -> async { server to runCatching { ask(server) }.onFailure { if (it is CancellationException) throw it } } }.awaitAll()
}.filter { it.second.isSuccess }.associate { (server, answer) -> server to answer.getOrThrow() }

private suspend fun AndroidHaydnBetaController.restoreMessages(subkeys: RecoveryBackupCrypto.RecoverySubkeys) {
    val account = bundle.appState.meAccountIdHex
    val relay = relayClient()
    val own = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }
    val slotId = subkeys.archiveManifestSlotIdHex
    // A list that doesn't open is no answer, so a later sync looks at that server again.
    val answers = answersOf(own) { server ->
        RelaySlotServer(this, server).get(slotId)?.let { (rev, ct) -> RecoveryBackupCrypto.openArchiveManifest(subkeys.archiveKey, account, slotId, rev, ct) }
    }
    val lists = RestoredLists(own, answers)
    val manifest = lists.newest
    // The user turned the backup off, but a server kept it. It is neither used nor turned on again.
    if (!bundle.appState.messageBackupEnabled && (manifest == null || manifest.updatedAtMs <= bundle.backupSettingAtMs)) {
        commitBundle(
            bundle.copy(
                archiveManifestSlotIdHex = slotId, archivedChunkRefs = manifest?.chunks.orEmpty(),
                restoredBackupRevision = lists.completeUpTo, backupUnchecked = lists.unchecked,
            ).withBackupFoundOff(own, PlatformCrypto.nowEpochMillis()),
        )
        return
    }

    val messages = mutableListOf<ArchivedTextMessage>()
    val missing = mutableMapOf<String, Long>()
    val chunkText = mutableMapOf<String, Map<String, Int>>()
    val chunkBytes = mutableMapOf<String, Int>()
    // What was just read from a server doesn't have to be looked for there again.
    val copies = mutableMapOf<String, BackupCopy>()
    for (some in manifest?.chunks.orEmpty().chunked(4)) {
        val fetched = coroutineScope {
            some.map { ref ->
                async {
                    val id = ref.objectIdHex
                    var server = ""
                    ref to runCatching {
                        relay.getBackupChunk(
                            id, proofSigner("GET", "/v1/backup/chunks/$id"),
                            onFound = { server = it.trim().trimEnd('/') }, expectedSha256Hex = ref.sha256Hex,
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.let { server to it }
                }
            }.awaitAll()
        }
        for ((ref, found) in fetched) {
            val id = ref.objectIdHex
            val opened = runCatching {
                val (server, ct) = requireNotNull(found)
                RecoveryBackupCrypto.openArchiveChunk(subkeys.archiveKey, account, id, ref.sha256Hex, ct).messages
                    .also { copies[server] = (copies[server] ?: BackupCopy()).let { it.copy(chunks = it.chunks + id) } }
            }.getOrNull()
            if (opened == null) missing[id] = PlatformCrypto.nowEpochMillis() else {
                messages += opened
                chunkText[id] = opened.textByChat()
                chunkBytes[id] = RecoveryBackupCrypto.messageBytes(opened)
            }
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
            backupChunkText = chunkText,
            backupChunkBytes = chunkBytes,
            backupCopies = bundle.backupCopies + copies,
            restoredBackupRevision = lists.completeUpTo,
            missingBackupChunks = missing,
            backupUnchecked = lists.unchecked,
            backupSettingAtMs = maxOf(bundle.backupSettingAtMs, manifest?.updatedAtMs ?: 0L),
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
