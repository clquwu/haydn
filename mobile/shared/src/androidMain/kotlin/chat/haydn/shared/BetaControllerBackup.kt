package chat.haydn.shared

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
    )
    // Deterministic change hash ignoring revision & updatedAtMs so idle syncs never upload duplicates!
    val fingerprintInput = backupFingerprintJson.encodeToString(
        payload.copy(revision = 0L, updatedAtMs = 0L),
    )
    val hashHex = PlatformCrypto.sha256(fingerprintInput.encodeToByteArray()).toHexLower()
    return payload to hashHex
}

internal suspend fun AndroidHaydnBetaController.syncRecoveryDirectoryLocked(force: Boolean): Boolean {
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
        val ciphertext = RecoveryBackupCrypto.sealDirectory(
            dirKey = dirKey,
            accountIdHex = app.meAccountIdHex,
            slotIdHex = slotId,
            payload = payload,
        )
        val target = "/v1/backup/slots/$slotId"
        try {
            relayClient().putBackupSlot(
                slotIdHex = slotId,
                revision = payload.revision,
                ciphertext = ciphertext,
                proofForOp = proofSigner("PUT", target, ciphertext),
            )
        } catch (conflict: IllegalStateException) {
            catchUpWithStoredDirectory(dirKey, archiveKey, slotId)
            throw conflict
        }
        commitBundle(
            bundle.copy(
                directorySlotIdHex = slotId,
                directoryRevision = payload.revision,
                directoryLastSyncedHashHex = contentHash,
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
private suspend fun AndroidHaydnBetaController.catchUpWithStoredDirectory(dirKey: ByteArray, archiveKey: ByteArray, slotId: String) {
    if (bundle.directoryRevision == 0L) return restoreLate(dirKey, archiveKey, slotId)
    val stored = relayClient().getBackupSlotCandidates(slotId, proofSigner("GET", "/v1/backup/slots/$slotId"))
        .firstNotNullOfOrNull { (rev, ct) ->
            runCatching { RecoveryBackupCrypto.openDirectory(dirKey, bundle.appState.meAccountIdHex, slotId, rev, ct).revision }.getOrNull()
        } ?: return
    if (stored > bundle.directoryRevision) commitBundle(bundle.copy(directoryRevision = stored))
}

private suspend fun AndroidHaydnBetaController.catchUpWithStoredMessages(dirKey: ByteArray, archiveKey: ByteArray, slotId: String) {
    if (bundle.archiveManifestRevision == 0L) {
        val dirSlotId = RecoveryBackupCrypto.hmacSha256(dirKey, "haydn.recovery.dir.slot.v1".encodeToByteArray()).toHexLower()
        return restoreLate(dirKey, archiveKey, dirSlotId)
    }
    val stored = relayClient().getBackupSlotCandidates(slotId, proofSigner("GET", "/v1/backup/slots/$slotId"))
        .firstNotNullOfOrNull { (rev, ct) ->
            runCatching { RecoveryBackupCrypto.openArchiveManifest(archiveKey, bundle.appState.meAccountIdHex, slotId, rev, ct) }.getOrNull()
        } ?: return
    // Messages it already has are uploaded once more. A restore keeps one of each.
    if (stored.revision > bundle.archiveManifestRevision) {
        commitBundle(bundle.copy(archiveManifestRevision = stored.revision, archivedChunkRefs = stored.chunks))
    }
}

private suspend fun AndroidHaydnBetaController.restoreLate(dirKey: ByteArray, archiveKey: ByteArray, dirSlotId: String) {
    val manifestSlotId = RecoveryBackupCrypto.hmacSha256(archiveKey, "haydn.archive.manifest.slot.v1".encodeToByteArray()).toHexLower()
    restoreDirectoryAndArchiveFromRelayLocked(RecoveryBackupCrypto.RecoverySubkeys(dirKey, dirSlotId, archiveKey, manifestSlotId), late = true)
}

// =============================================================================
// Layer 3: Opt-In Encrypted Message Archive (64 KiB fixed chunks, OFF by default)
// =============================================================================

internal suspend fun AndroidHaydnBetaController.setMessageBackupEnabledLocked(enabled: Boolean) {
    val app = bundle.appState
    require(app.isOnboarded && app.storageInitState == StorageInitState.READY) {
        "Finish setting up your account first."
    }
    if (!enabled) {
        val subkeys = stateStore.readBackupSubkeys(app.meAccountIdHex)
        val relay = relayClient()
        try {
            val manifestSlotId = bundle.archiveManifestSlotIdHex.ifEmpty {
                subkeys?.second?.let { ak ->
                    RecoveryBackupCrypto.hmacSha256(ak, "haydn.archive.manifest.slot.v1".encodeToByteArray())
                        .toHexLower()
                }.orEmpty()
            }
            if (manifestSlotId.length == 64) {
                runCatching {
                    relay.deleteBackupSlot(
                        slotIdHex = manifestSlotId,
                        proofForOp = proofSigner("DELETE", "/v1/backup/slots/$manifestSlotId"),
                    )
                }
            }
            for (chunk in bundle.archivedChunkRefs) {
                runCatching {
                    relay.deleteBackupChunk(
                        objectIdHex = chunk.objectIdHex,
                        proofForOp = proofSigner("DELETE", "/v1/backup/chunks/${chunk.objectIdHex}"),
                    )
                }
            }
        } finally {
            subkeys?.first?.fill(0)
            subkeys?.second?.fill(0)
        }
        commitBundle(
            bundle.copy(
                archivedChunkRefs = emptyList(),
                archivedMessageEventIds = emptyList(),
                appState = bundle.appState.copy(messageBackupEnabled = false),
            ),
        )
        runCatching { syncRecoveryDirectoryLocked(force = false) }
        return
    }

    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(messageBackupEnabled = true),
        ),
    )
    runCatching { syncRecoveryDirectoryLocked(force = false) }
    runCatching { syncMessageArchiveLocked() }
}

internal suspend fun AndroidHaydnBetaController.syncMessageArchiveLocked(): Int {
    val app = bundle.appState
    if (!app.isOnboarded || !app.messageBackupEnabled || !app.relayConnected) return 0
    val subkeys = stateStore.readBackupSubkeys(app.meAccountIdHex) ?: return 0
    val (dirKey, archiveKey) = subkeys
    try {
        val manifestSlotId = bundle.archiveManifestSlotIdHex.ifEmpty {
            RecoveryBackupCrypto.hmacSha256(archiveKey, "haydn.archive.manifest.slot.v1".encodeToByteArray())
                .toHexLower()
        }
        val alreadyArchived = bundle.archivedMessageEventIds.toSet()
        val unarchived = mutableListOf<ArchivedTextMessage>()
        for (chat in app.conversations.filterNot { it.groupOnly }) {
            val allMsgs = (hydratedOlderMessages[chat.id].orEmpty() + chat.messages)
                .distinctBy { it.eventIdHex }
                .sortedBy { it.createdAtMs }
            val disappearing = allMsgs.filter { it.expiresAtMs != null }.map { it.eventIdHex }.toSet()
            for (msg in allMsgs) {
                // Disappearing messages never leave this phone in a backup, not even as a quote.
                if (msg.hiddenLocally || msg.isNotice || msg.expiresAtMs != null) continue
                val body = msg.text?.takeIf { it.isNotBlank() } ?: continue
                if (msg.eventIdHex in alreadyArchived) continue
                unarchived += ArchivedTextMessage(
                    conversationId = chat.id,
                    eventIdHex = msg.eventIdHex,
                    fromMe = msg.fromMe,
                    senderName = msg.senderName,
                    text = body,
                    replyToEventIdHex = msg.replyToEventIdHex,
                    replyPreviewText = msg.replyPreviewText.takeUnless { msg.replyToEventIdHex in disappearing },
                    createdAtMs = msg.createdAtMs,
                )
            }
        }
        if (unarchived.isEmpty()) return 0

        val relay = relayClient()
        // The list of chunks has a fixed size, so fill up the last chunk instead of adding one per sync.
        val refs = bundle.archivedChunkRefs
        val toFill = if (refs.size >= COMPACT_ARCHIVE_AT) (refs.filter { it.messageCount < SMALL_ARCHIVE_CHUNK } + refs.last()).distinct()
            else refs.takeLast(1)
        val reopened = toFill.mapNotNull { ref ->
            lastArchiveChunk?.takeIf { it.first == ref.objectIdHex }?.let { ref to it.second } ?: runCatching {
                val ct = requireNotNull(relay.getBackupChunk(ref.objectIdHex, proofSigner("GET", "/v1/backup/chunks/${ref.objectIdHex}")))
                ref to RecoveryBackupCrypto.openArchiveChunk(archiveKey, app.meAccountIdHex, ref.objectIdHex, ref.sha256Hex, ct).messages
            }.getOrNull()
        }
        val batches = RecoveryBackupCrypto.batchMessagesForChunks((reopened.flatMap { it.second } + unarchived).distinctBy { it.eventIdHex })
        // Before any upload, or every sync would leave behind chunks that nothing refers to.
        check(refs.size - reopened.size + batches.size <= MAX_ARCHIVE_CHUNKS) { "Message backup is full" }
        val newChunkRefs = mutableListOf<ArchiveChunkRef>()
        for (batch in batches) {
            val objId = PlatformCrypto.randomBytes(32).toHexLower()
            val (ct, shaHex) = RecoveryBackupCrypto.sealArchiveChunk(
                archiveKey = archiveKey,
                accountIdHex = app.meAccountIdHex,
                chunkObjectIdHex = objId,
                chunk = ArchiveChunkPayload(version = 1, messages = batch),
            )
            relay.putBackupChunk(
                objectIdHex = objId,
                ciphertext = ct,
                proofForOp = proofSigner("PUT", "/v1/backup/chunks/$objId", ct),
            )
            newChunkRefs += ArchiveChunkRef(
                objectIdHex = objId,
                sha256Hex = shaHex,
                messageCount = batch.size,
                minCreatedAtMs = batch.minOf { it.createdAtMs },
                maxCreatedAtMs = batch.maxOf { it.createdAtMs },
            )
        }

        val combinedChunks = (refs - reopened.map { it.first }.toSet() + newChunkRefs).distinctBy { it.objectIdHex }
        val nextRev = (bundle.archiveManifestRevision + 1L).coerceAtLeast(1L)
        val manifest = ArchiveManifestPayload(
            version = 1,
            revision = nextRev,
            updatedAtMs = PlatformCrypto.nowEpochMillis(),
            chunks = combinedChunks,
        )
        val manifestCt = RecoveryBackupCrypto.sealArchiveManifest(
            archiveKey = archiveKey,
            accountIdHex = app.meAccountIdHex,
            slotIdHex = manifestSlotId,
            manifest = manifest,
        )
        try {
            relay.putBackupSlot(
                slotIdHex = manifestSlotId,
                revision = nextRev,
                ciphertext = manifestCt,
                proofForOp = proofSigner("PUT", "/v1/backup/slots/$manifestSlotId", manifestCt),
            )
        } catch (conflict: IllegalStateException) {
            catchUpWithStoredMessages(dirKey, archiveKey, manifestSlotId)
            throw conflict
        }
        val updatedIds = (bundle.archivedMessageEventIds + unarchived.map { it.eventIdHex }).distinct()
        commitBundle(
            bundle.copy(
                archiveManifestSlotIdHex = manifestSlotId,
                archiveManifestRevision = nextRev,
                archivedChunkRefs = combinedChunks,
                archivedMessageEventIds = updatedIds,
            ),
        )
        lastArchiveChunk = newChunkRefs.last().objectIdHex to batches.last()
        // Only now, so being killed never loses a chunk that the stored list still names.
        for ((ref, _) in reopened) runCatching {
            relay.deleteBackupChunk(ref.objectIdHex, proofSigner("DELETE", "/v1/backup/chunks/${ref.objectIdHex}"))
        }
        return unarchived.size
    } finally {
        dirKey.fill(0)
        archiveKey.fill(0)
    }
}

// =============================================================================
// Automatic Layer 2 + Layer 3 Restore during 24-Word / `.haydn-backup` Recovery
// =============================================================================

internal suspend fun AndroidHaydnBetaController.restoreDirectoryAndArchiveFromRelayLocked(
    subkeys: RecoveryBackupCrypto.RecoverySubkeys,
    late: Boolean = false,
) {
    val app = bundle.appState
    if (!app.isOnboarded || app.meAccountIdHex.isEmpty()) return
    val relay = relayClient()

    // 1. Fetch & authenticate highest valid Layer 2 recovery directory revision
    val dirTarget = "/v1/backup/slots/${subkeys.dirSlotIdHex}"
    val dirCandidates = runCatching {
        relay.getBackupSlotCandidates(
            slotIdHex = subkeys.dirSlotIdHex,
            proofForOp = proofSigner("GET", dirTarget),
        )
    }.getOrDefault(emptyList())

    var recoveredDir: RecoveryDirectoryPayload? = null
    for ((rev, ct) in dirCandidates) {
        val opened = runCatching {
            RecoveryBackupCrypto.openDirectory(
                dirKey = subkeys.dirKey,
                accountIdHex = app.meAccountIdHex,
                slotIdHex = subkeys.dirSlotIdHex,
                revision = rev,
                ciphertext = ct,
            )
        }.getOrNull()
        if (opened != null) {
            recoveredDir = opened
            break
        }
    }

    // 2. Fetch & authenticate highest valid Layer 3 opt-in message archive (if present)
    val manifestTarget = "/v1/backup/slots/${subkeys.archiveManifestSlotIdHex}"
    val manifestCandidates = runCatching {
        relay.getBackupSlotCandidates(
            slotIdHex = subkeys.archiveManifestSlotIdHex,
            proofForOp = proofSigner("GET", manifestTarget),
        )
    }.getOrDefault(emptyList())

    var recoveredManifest: ArchiveManifestPayload? = null
    for ((rev, ct) in manifestCandidates) {
        val opened = runCatching {
            RecoveryBackupCrypto.openArchiveManifest(
                archiveKey = subkeys.archiveKey,
                accountIdHex = app.meAccountIdHex,
                slotIdHex = subkeys.archiveManifestSlotIdHex,
                revision = rev,
                ciphertext = ct,
            )
        }.getOrNull()
        if (opened != null) {
            recoveredManifest = opened
            break
        }
    }

    val messagesByConvo = mutableMapOf<String, MutableList<BetaMessage>>()
    val recoveredEventIds = mutableListOf<String>()
    if (recoveredManifest != null) {
        for (chunkRef in recoveredManifest.chunks) {
            val ct = runCatching {
                relay.getBackupChunk(
                    objectIdHex = chunkRef.objectIdHex,
                    proofForOp = proofSigner("GET", "/v1/backup/chunks/${chunkRef.objectIdHex}"),
                )
            }.getOrNull() ?: continue
            val chunk = runCatching {
                RecoveryBackupCrypto.openArchiveChunk(
                    archiveKey = subkeys.archiveKey,
                    accountIdHex = app.meAccountIdHex,
                    chunkObjectIdHex = chunkRef.objectIdHex,
                    expectedSha256Hex = chunkRef.sha256Hex,
                    ciphertext = ct,
                )
            }.getOrNull() ?: continue
            for (m in chunk.messages) {
                recoveredEventIds += m.eventIdHex
                messagesByConvo.getOrPut(m.conversationId) { mutableListOf() }.add(
                    BetaMessage(
                        eventIdHex = m.eventIdHex,
                        fromMe = m.fromMe,
                        senderName = m.senderName,
                        text = m.text,
                        replyToEventIdHex = m.replyToEventIdHex,
                        replyPreviewText = m.replyPreviewText,
                        createdAtMs = m.createdAtMs,
                        timeLabel = formatTime(m.createdAtMs),
                        delivery = if (m.fromMe) BetaDeliveryStatus.SENT_TO_RELAY else null,
                    ),
                )
            }
        }
    }

    if (recoveredDir == null && recoveredManifest == null) return

    // Honor AGENTS.md §2.5 (no silent group recreation on lost device):
    // Restored conversations appear cleanly as read-only history with contact identity preserved,
    // ready for the user to start a fresh private chat whenever they choose.
    val existingById = bundle.appState.conversations.associateBy { it.id }.toMutableMap()
    val contactsList = recoveredDir?.contacts.orEmpty()
    for (entry in contactsList) {
        if (entry.conversationId in existingById) continue
        val restoredMsgs = messagesByConvo[entry.conversationId]
            .orEmpty()
            .distinctBy { it.eventIdHex }
            .sortedBy { it.createdAtMs }
        existingById[entry.conversationId] = BetaConversation(
            id = entry.conversationId,
            title = entry.title.ifBlank { "Restored contact" },
            coppiceGroupIdHex = entry.conversationId,
            peerAccountIdHex = entry.peerAccountIdHex,
            messages = restoredMsgs,
            isLocalCoppiceBacked = false,
            isReadOnlyArchive = true,
        )
    }
    // If any archived messages belonged to a conversation not listed in directory, still restore them!
    for ((cid, list) in messagesByConvo) {
        val known = existingById[cid]
        if (known != null) {
            // The chats came back earlier and their messages only now.
            if (known.isReadOnlyArchive && !known.isLocalCoppiceBacked) {
                existingById[cid] = known.copy(messages = (known.messages + list).distinctBy { it.eventIdHex }.sortedBy { it.createdAtMs })
            }
            continue
        }
        val sorted = list.distinctBy { it.eventIdHex }.sortedBy { it.createdAtMs }
        val peerName = sorted.firstOrNull { !it.fromMe && !it.senderName.isNullOrBlank() }?.senderName
            ?: "Restored chat"
        existingById[cid] = BetaConversation(
            id = cid,
            title = peerName,
            coppiceGroupIdHex = cid,
            peerAccountIdHex = "",
            messages = sorted,
            isLocalCoppiceBacked = false,
            isReadOnlyArchive = true,
        )
    }

    val mergedConvos = existingById.values.toList()
    val archiveEnabled = when {
        // By now it may have been turned off here, and it may have been off before.
        late -> bundle.appState.messageBackupEnabled && recoveredDir?.messageBackupEnabled != false
        recoveredManifest != null -> true
        recoveredDir != null -> recoveredDir.messageBackupEnabled
        else -> bundle.appState.messageBackupEnabled
    }
    val restoredCount = contactsList.size
    val msgCount = recoveredEventIds.distinct().size
    val restoreNote = when {
        restoredCount > 0 && msgCount > 0 -> "Restored $restoredCount chats · $msgCount messages"
        restoredCount > 0 -> "Restored $restoredCount contacts"
        msgCount > 0 -> "Restored $msgCount messages"
        else -> bundle.appState.lastSyncLabel
    }
    commitBundle(
        bundle.copy(
            directorySlotIdHex = subkeys.dirSlotIdHex,
            directoryRevision = recoveredDir?.revision ?: bundle.directoryRevision,
            archiveManifestSlotIdHex = subkeys.archiveManifestSlotIdHex,
            archiveManifestRevision = recoveredManifest?.revision ?: bundle.archiveManifestRevision,
            archivedChunkRefs = recoveredManifest?.chunks ?: bundle.archivedChunkRefs,
            archivedMessageEventIds = recoveredEventIds.distinct(),
            pendingSpaceRestores = recoveredDir?.spaces ?: bundle.pendingSpaceRestores,
            oldChatsToClose = bundle.withOldChats(contactsList),
            // A key this install made is already published with the username.
            sealedIntroPrivHex = if (late && bundle.sealedIntroPrivHex.isNotEmpty()) bundle.sealedIntroPrivHex
                else recoveredDir?.usernameKeyPrivHex.orEmpty().ifEmpty { bundle.sealedIntroPrivHex },
            sealedIntroPubHex = if (late && bundle.sealedIntroPubHex.isNotEmpty()) bundle.sealedIntroPubHex
                else recoveredDir?.usernameKeyPubHex.orEmpty().ifEmpty { bundle.sealedIntroPubHex },
            appState = bundle.appState.copy(
                conversations = mergedConvos,
                messageBackupEnabled = archiveEnabled,
                lastSyncLabel = restoreNote,
            ),
        ),
    )
    eraseKeysOfOldChats(contactsList.map { it.conversationId })
}

private const val MAX_RECOVERY_SPACES = 32

/** The list of chunks holds about 67. */
private const val MAX_ARCHIVE_CHUNKS = 64
private const val COMPACT_ARCHIVE_AT = 48
private const val SMALL_ARCHIVE_CHUNK = 16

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
                runCatching { joinSpaceLocked(entry.spaceId, manifest.inviteCode, hub) }.isSuccess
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
