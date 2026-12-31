package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceAccount
import org.coppice.client.CoppiceKeyStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/** The state of an account that was just made or restored. Hubs for Spaces come from the server [list]. */
internal fun newAccountState(
    name: String,
    username: String?,
    accountIdHex: String,
    deviceIdHex: String,
    relayUrls: List<String>,
    restored: Boolean,
    list: ServerList?,
    proxy: String,
) = HaydnAppState(
    storageInitState = StorageInitState.READY,
    isOnboarded = true,
    meName = name,
    meHandle = username ?: HandlePolicy.normalizeExact(name.lowercase().replace(Regex("[^a-z0-9]+"), "."))
        ?: "haydn.${accountIdHex.take(6)}",
    meAccountIdHex = accountIdHex,
    meDeviceIdHex = deviceIdHex,
    wordsSaved = restored,
    relayUrls = relayUrls,
    socks5ProxyAddress = proxy,
    lastSyncLabel = if (restored) "Account restored" else "Account ready",
).withServersFrom(list)

private fun RecoveryBackupCrypto.RecoverySubkeys.hex() = (dirKey + archiveKey).toHexLower()

/** Which of the [servers] know an account, by what they answer to [status], and whether some gave no clear answer. */
internal suspend fun findAccount(servers: List<String>, status: suspend (String) -> Int?): Pair<List<String>, Boolean> {
    val answers = servers.chunked(8).flatMap { some -> coroutineScope { some.map { async { it to status(it) } }.awaitAll() } }
    return answers.filter { it.second == 200 }.map { it.first } to answers.any { it.second !in listOf(200, 404, 410) }
}

/**
 * The account that somebody is about to make. Its words already exist while they still choose a name, so the phone can begin
 * with what servers want for a new account. They are only in memory, and gone when the person goes back or leaves the setup.
 */
internal class ComingAccount(private val works: AccountWorks, private val accountOf: suspend (List<String>) -> String) {
    private class Made(val words: List<String>, val accountIdHex: String)
    private val made = AtomicReference<Made?>()

    /** Going on after a pause keeps the same account. */
    suspend fun prepare() {
        val account = made.get() ?: withContext(Dispatchers.Default) { Bip39.generate24Words().let { Made(it, accountOf(it)) } }.also(made::set)
        works.compute(account.accountIdHex, AccountWork.USUAL_BITS)
    }

    /** From now on it is the real one. */
    fun take(): List<String>? = made.getAndSet(null)?.words

    fun forget() { made.getAndSet(null)?.let { works.forget(it.accountIdHex) } }
}

internal suspend fun AndroidHaydnBetaController.completeOnboardingInternal(
    displayName: String,
    restoreWords: List<String>?,
    inviteToken: String?,
    introText: String?,
    relayUrls: List<String>?,
    revokeOtherDevicesOnRestore: Boolean,
    forceResetCorruptedStorage: Boolean,
    publicUsername: String?,
    spaceToJoin: String?,
): Result<Unit> = serializedTx {
    runCatching {
        // Audit H-04: prohibit silently overwriting an already-READY onboarded account!
        if (_state.value.storageInitState == StorageInitState.READY && _state.value.isOnboarded) {
            error(HaydnErrorCopy.ALREADY_OPEN)
        }
        if (_state.value.storageInitState == StorageInitState.INITIALIZING) {
            error(HaydnErrorCopy.STILL_OPENING)
        }
        if (screenLockMissing(appContext)) error(HaydnErrorCopy.NEEDS_SCREEN_LOCK)
        // Even a restore with the right words would erase the chats that are still on this phone.
        if (_state.value.storageInitState == StorageInitState.WAITS_FOR_UNLOCK) error(HaydnErrorCopy.UNLOCK_ONCE)
        // The next start would erase the new account too.
        if (erasure.unfinished) error(HaydnErrorCopy.STILL_ERASING)
        val proxy = WayOut.current().proxy
        savedProxy.write(proxy)
        val wasLockedOrCorrupted = _state.value.storageInitState == StorageInitState.LOCKED_OR_CORRUPTED
        // Audit H-07: block accidental destructive account replacement when storage is locked/corrupted
        if (wasLockedOrCorrupted &&
            restoreWords == null &&
            !forceResetCorruptedStorage
        ) {
            error(HaydnErrorCopy.ACCOUNT_UNAVAILABLE)
        }

        val cleanName = DisplayNamePolicy.requireValid(displayName)
        val chosenHandle = HandlePolicy.onboardingUsername(publicUsername, restoring = restoreWords != null)

        // Audit Neon R6-M03 / R7-H02 / R7-H03 / R8-H04 / Codex R10-H02 / Codex R11-M01 / R11-M02:
        // Read any existing PendingRestoreTransaction BEFORE validating/mutating relay URLs!
        // That guarantees untouched pending HTTPS restores NEVER fail release validation against the default
        // HTTP emulator URL, AND ensures `forceResetCorruptedStorage=true` NEVER overwrites another tx!
        if (wasLockedOrCorrupted && restoreWords != null && Bip39.validate24Words(restoreWords)) stateStore.forgetUnreadableRestore()
        val existingPendingTxRaw = stateStore.readPendingRestoreTransaction()
        // Audit Codex R13-H02: if an interrupted REVOKED_CLEANUP transaction is present, complete its
        // verified namespace erasure & clear BEFORE onboarding proceeds!
        val existingPendingTx = if (existingPendingTxRaw?.phase == RestorePhase.REVOKED_CLEANUP) {
            executeRevokedRestoreCleanup(existingPendingTxRaw)
            null
        } else {
            existingPendingTxRaw
        }

        val words = if (restoreWords != null) {
            require(Bip39.validate24Words(restoreWords)) {
                HaydnErrorCopy.CHECK_WORDS
            }
            restoreWords.map { it.trim().lowercase() }
        } else {
            comingAccount.take() ?: Bip39.generate24Words()
        }

        val seedBytes = Bip39.toSeed64(words)
        val backupSubkeys = RecoveryBackupCrypto.deriveSubkeys(seedBytes)
        val lockKey = AccountLock.privateHalf(seedBytes)
        val accountLockHex = AccountLock.publicHalf(lockKey)
        val seedHex = seedBytes.toHexLower()
        seedBytes.fill(0)
        try {
        val derived = p0Engine.deriveIdentity(HaydnConstants.IDENTITY_NAMESPACE, seedHex)

        // Audit Codex R15-H02: track any durable SUPERSEDED_CLEANUP checkpoint transaction so replacement
        // onboarding enforces strict continuity from its agreed remote head and replaces it via atomic CAS!
        var replacementParentTx: PendingRestoreTransaction? = null
        if (existingPendingTx != null) {
            if (existingPendingTx.phase == RestorePhase.SUPERSEDED_CLEANUP) {
                require(restoreWords != null && existingPendingTx.accountIdHex == derived.accountIdHex) {
                    HaydnErrorCopy.OTHER_ACCOUNT
                }
                executeStagedNamespaceCleanupOnly(existingPendingTx)
                replacementParentTx = existingPendingTx
            } else if (existingPendingTx.phase == RestorePhase.PROMOTED) {
                val cleaned = resumePendingRestoreTransaction(existingPendingTx)
                check(cleaned) {
                    HaydnErrorCopy.ACCOUNT_UNAVAILABLE
                }
                val promotedBundle = stateStore.load()
                val reconciled = reopenExistingAccountStatus(promotedBundle)
                forgetLoadedHistory()
                bundle = reconciled.copy(
                    appState = reconciled.appState.copy(
                        storageInitState = StorageInitState.READY,
                        hasPendingRestore = false,
                        socks5ProxyAddress = proxy,
                        lastError = null,
                    ),
                )
                publishUiState(bundle)
                return@runCatching
            } else {
                val sameAccountRestore = restoreWords != null &&
                    !existingPendingTx.isFreshCreate &&
                    existingPendingTx.accountIdHex == derived.accountIdHex &&
                    verifyStagedAccountExists(
                        existingPendingTx.stagedNamespace,
                        existingPendingTx.accountIdHex,
                        existingPendingTx.deviceIdHex,
                    )
                val matchesIntent = sameAccountRestore &&
                    existingPendingTx.revokeOtherDevices == revokeOtherDevicesOnRestore
                val resolvedTargetRelays = if (!relayUrls.isNullOrEmpty()) {
                    canonicalizeConfiguredRelayUrls(relayUrls)
                } else {
                    canonicalizeConfiguredRelayUrls(existingPendingTx.relayUrls)
                }
                if (sameAccountRestore) {
                    // Audit Codex R14-H02 / R15-H02: check unanimous supersession INCLUDING any explicitly
                    // selected replacement operators (`resolvedTargetRelays`) BEFORE deciding whether to
                    // resume the old proposal or transition to durable `SUPERSEDED_CLEANUP`!
                    val supersededCleanupTx = checkAndMaybeAbandonSupersededRestore(
                        tx = existingPendingTx,
                        extraTargetRelays = resolvedTargetRelays,
                        allowAbandon = true,
                    )
                    if (supersededCleanupTx != null) {
                        replacementParentTx = supersededCleanupTx
                    } else if (matchesIntent) {
                        val relaysChanged = existingPendingTx.relayUrls != resolvedTargetRelays
                        val nextPhase = if (relaysChanged && existingPendingTx.phase >= RestorePhase.CONFIRMED) {
                            RestorePhase.PUBLISHING
                        } else {
                            existingPendingTx.phase
                        }
                        val preservedDonors = if (relaysChanged) {
                            (existingPendingTx.previousRelayUrls + existingPendingTx.relayUrls).distinct()
                        } else {
                            existingPendingTx.previousRelayUrls
                        }
                        val updatedTx = stateStore.savePendingRestoreTransaction(
                            existingPendingTx.copy(
                                phase = nextPhase,
                                publicationConfirmed = if (relaysChanged) false else existingPendingTx.publicationConfirmed,
                                displayName = cleanName,
                                withInvite = false,
                                relayUrls = resolvedTargetRelays,
                                socks5ProxyAddress = proxy,
                                previousRelayUrls = preservedDonors,
                                wasLockedOrCorrupted = existingPendingTx.wasLockedOrCorrupted || wasLockedOrCorrupted,
                            ),
                            expectedExistingTxId = existingPendingTx.txId,
                        )
                        val resumed = resumePendingRestoreTransaction(
                            updatedTx,
                            allowAbandonSuperseded = false,
                        )
                        if (resumed) {
                            stateStore.saveBackupSubkeys(derived.accountIdHex, backupSubkeys.dirKey, backupSubkeys.archiveKey)
                            if (restoreWords != null) keyForLateLists.keep(lockKey, SystemClock.elapsedRealtime())
                            return@runCatching
                        }
                        error(HaydnErrorCopy.SETUP_PENDING)
                    } else {
                        error(
                            HaydnErrorCopy.SETUP_PENDING,
                        )
                    }
                } else {
                    // Audit Codex R11-M01: universal exclusivity — NEVER let forceResetCorruptedStorage overwrite an active tx!
                    error(
                        HaydnErrorCopy.SETUP_PENDING,
                    )
                }
            }
        }

        // Audit Neon H-09 / R2-H07 / R7-M15 / R8-M13 / Codex R11-M02 / Codex R15-H02 / Neon R15-I01:
        // Stage validated relay URLs locally (preserving replacementParentTx.relayUrls if user didn't pass new ones!)
        // WITHOUT mutating `bundle` until onboarding actually succeeds!
        var effectiveRelayUrls = if (!relayUrls.isNullOrEmpty()) {
            canonicalizeConfiguredRelayUrls(relayUrls)
        } else if (replacementParentTx != null && replacementParentTx.relayUrls.isNotEmpty()) {
            canonicalizeConfiguredRelayUrls(replacementParentTx.relayUrls)
        } else {
            canonicalizeConfiguredRelayUrls(bundle.appState.relayUrls)
        }
        // The user asked for it, so a server that didn't answer a moment ago is asked again. It may be back.
        if (restoreWords != null) (effectiveRelayUrls + serverList?.servers.orEmpty().map { it.address.trim().trimEnd('/') })
            .forEach { serverOutages.forget(OhttpRoutingPolicy.normalizeOrigin(it)) }
        var onboardingRelay = relayClientFor(effectiveRelayUrls)
        var someDidNotAnswer = false

        val priorStatementJson: String? = if (replacementParentTx != null) {
            // Audit Codex R15-H02: MANDATORY continuity from the durably preserved superseded checkpoint!
            // NEVER allow NotFound / null prior statement, backfill agreed history onto any edited target
            // operators first, and verify full sequential chain continuity through agreedRemoteRevision!
            val reqRev = replacementParentTx.agreedRemoteRevision
            val reqDigest = replacementParentTx.agreedRemoteDigestHex
            val reqStmt = replacementParentTx.agreedRemoteStatementJson
            val agreedOps = replacementParentTx.agreedOperatorUrls
            check(reqRev > 0L && reqDigest.isNotBlank() && reqStmt.isNotBlank()) {
                "Superseded restore checkpoint is incomplete; cannot verify replacement continuity."
            }
            val verifiedCheckpoint = verifyStatementJsonAndMeta(derived.accountIdHex, reqStmt, previousJson = null)
            check(verifiedCheckpoint.revision == reqRev && verifiedCheckpoint.digestHex == reqDigest) {
                "Superseded restore checkpoint signature/digest mismatch."
            }
            backfillAccountHistoryToOperators(
                accountIdHex = derived.accountIdHex,
                targetUrls = effectiveRelayUrls,
                donorUrls = (agreedOps + replacementParentTx.previousRelayUrls).distinct(),
                extraKnownStatements = listOf(reqStmt),
                expectedRevision = reqRev,
                expectedDigestHex = reqDigest,
                requireAllDestinations = true,
            )
            val fullChain = onboardingRelay.fetchAccountStatementsFromChecked(
                accountIdHex = derived.accountIdHex,
                fromRevision = 1L,
                verifier = statementVerifier(),
                requireAllOperators = true,
                expectedMinRevision = reqRev,
                expectedDigestAtMinRev = reqDigest,
            ).getOrThrow()
            check(fullChain.isNotEmpty()) {
                "Replacement operators did not return agreed account history at revision $reqRev."
            }
            var prevJson: String? = null
            var sawCheckpoint = false
            var headStmt: String? = null
            var headRev = 0L
            for (stmt in fullChain) {
                val info = verifyStatementJsonAndMeta(derived.accountIdHex, stmt, previousJson = prevJson)
                if (info.revision == reqRev) {
                    check(info.digestHex == reqDigest) {
                        "Replacement operator history diverged from agreed checkpoint at revision $reqRev."
                    }
                    sawCheckpoint = true
                }
                prevJson = stmt
                headStmt = stmt
                headRev = info.revision
            }
            check(sawCheckpoint && headRev >= reqRev && headStmt != null) {
                "Replacement operator history is missing agreed checkpoint revision $reqRev."
            }
            headStmt
        } else {
            // Audit H-02 & R3-M04: on restore, require ALL configured anchor operators to respond cleanly
            // so a withholding operator + transient outage can NEVER cause an identity fork!
            var remoteCheck = onboardingRelay.fetchLatestAccountStatementChecked(
                derived.accountIdHex,
                statementVerifier(),
                requireAllOperators = (restoreWords != null),
            )
            if (restoreWords != null && remoteCheck is StatementFetchResult.NetworkError) {
                // One server that is down doesn't stop a restore, as long as another one has the account.
                (onboardingRelay.fetchLatestAccountStatementChecked(
                    derived.accountIdHex,
                    statementVerifier(),
                    requireAllOperators = true,
                    allowOutage = true,
                ) as? StatementFetchResult.Found)?.let { remoteCheck = it }
            }
            val isDown = remoteCheck is StatementFetchResult.NetworkError && !onboardingRelay.saysDeleted(derived.accountIdHex)
            if (restoreWords != null && relayUrls.isNullOrEmpty() && (remoteCheck is StatementFetchResult.NotFound || isDown)) {
                // The app may have come with other servers when the account was made. One that is down now doesn't matter if the account isn't there.
                val listed = serverList?.servers.orEmpty().map { it.address.trim().trimEnd('/') }
                val asked = if (isDown) (listed + effectiveRelayUrls).distinct() else listed - effectiveRelayUrls.toSet()
                var anyAnswered = !isDown
                val (there, silent) = findAccount(asked) { server -> onboardingRelay.accountStatus(server, derived.accountIdHex).also { if (it != null) anyAnswered = true } }
                someDidNotAnswer = silent && anyAnswered
                if (there.isNotEmpty()) {
                    effectiveRelayUrls = canonicalizeConfiguredRelayUrls(there)
                    onboardingRelay = relayClientFor(effectiveRelayUrls)
                    remoteCheck = onboardingRelay.fetchLatestAccountStatementChecked(derived.accountIdHex, statementVerifier(), requireAllOperators = true)
                }
            }
            when (val remote = remoteCheck) {
                is StatementFetchResult.Found -> {
                    verifyStatementJsonAndMeta(derived.accountIdHex, remote.statementJson, previousJson = null)
                    remote.statementJson
                }
                StatementFetchResult.NotFound -> null
                is StatementFetchResult.Divergent -> {
                    error(HaydnErrorCopy.CONFLICTING_RECORDS)
                }
                is StatementFetchResult.NetworkError -> {
                    if (someDidNotAnswer) {
                        null
                    } else if (restoreWords != null) {
                        error(if (onboardingRelay.saysDeleted(derived.accountIdHex)) HaydnErrorCopy.ACCOUNT_DELETED else HaydnErrorCopy.CHECK_CONNECTION)
                    } else {
                        null // Freshly generated 256-bit random seed cannot have prior remote history
                    }
                }
            }
        }

        // Going on would start a second history of the same account, which its contacts refuse for good. A new account is better.
        require(restoreWords == null || priorStatementJson != null) {
            if (someDidNotAnswer) HaydnErrorCopy.ACCOUNT_NOT_FOUND_YET
            else if (relayUrls.isNullOrEmpty()) HaydnErrorCopy.ACCOUNT_FORGOTTEN
            else HaydnErrorCopy.ACCOUNT_NOT_ON_SERVERS
        }

        // Audit R2-H06 & R2-H07: stage new/restored account in a FRESH namespace so a failed restore
        // NEVER wipes an existing working account namespace!
        val previousAccountNs = currentAccountNamespace()
        val stagedNs = "haydn.beta.account.${PlatformCrypto.randomBytes(6).toHexLower()}"
        val lease = accountLeasePath(stagedNs)
        val ks = accountKeyStore(stagedNs)
        val createCfg = JSONObject()
            .put("version", 1)
            .put("path", lease.absolutePath)
            .put("namespace", stagedNs)
            .put("application", HaydnConstants.IDENTITY_NAMESPACE)
            .put("deployment", deploymentHex)
            .put("mode", JSONObject().put("kind", "create").put("seed", seedHex))
            .toString()
            .toByteArray(Charsets.UTF_8)

        var deviceId = ""
        var statementJson = ""
        var stagedSucceeded = false
        var preserveRestoreOnError = false
        var activeRestoreTx: PendingRestoreTransaction? = null
        var pubConfirmed = false
        closeOpenAccounts()
        try {
            sdkRoom.use("new account", make = { CoppiceAccount.open(createCfg, ks) }) { acct ->
                val status = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
                deviceId = status.getString("device_id")

                if (priorStatementJson != null) {
                    val priorObj = JSONObject(priorStatementJson)
                    decodeOk(
                        acct.call(
                            JSONObject().put("op", "observe").put("statement", priorObj)
                                .toString().toByteArray(),
                        ),
                    )
                }

                val stmtObj: JSONObject = if (restoreWords != null && revokeOtherDevicesOnRestore) {
                    // Audit R2-H06: use `status.device` directly (works even at MAX_DEVICES = 64!)
                    val myDeviceAuth = status.getJSONObject("device")
                    val onlyMe = JSONArray().put(myDeviceAuth)
                    val revokeCmd = JSONObject()
                        .put("op", "change_devices")
                        .put("seed", seedHex)
                        .put("devices", onlyMe)
                    if (priorStatementJson != null) revokeCmd.put("previous", JSONObject(priorStatementJson))
                    val revokeBytes = revokeCmd.toString().toByteArray(Charsets.UTF_8)
                    try {
                        decodeOk(acct.call(revokeBytes)).getJSONObject("statement")
                    } finally {
                        revokeBytes.fill(0)
                    }
                } else {
                    val enrollCmd = JSONObject()
                        .put("op", "enrollment")
                        .put("seed", seedHex)
                    if (priorStatementJson != null) enrollCmd.put("previous", JSONObject(priorStatementJson))
                    val enrollBytes = enrollCmd.toString().toByteArray(Charsets.UTF_8)
                    try {
                        decodeOk(acct.call(enrollBytes)).getJSONObject("statement")
                    } finally {
                        enrollBytes.fill(0)
                    }
                }

                statementJson = stmtObj.toString()
                val expectedMeta = verifyStatementJsonAndMeta(
                    derived.accountIdHex,
                    statementJson,
                    previousJson = priorStatementJson,
                )

                // Audit R8-M01: stage account-bound pending recovery words BEFORE rev-1 remote publication
                // AND journal BOTH fresh account creations AND restores as encrypted PendingRestoreTransaction!
                if (restoreWords == null) {
                    stateStore.savePendingRecoveryWords(derived.accountIdHex, words)
                }
                val txId = replacementParentTx?.txId?.takeIf { it.isNotBlank() }
                    ?: PlatformCrypto.randomBytes(16).toHexLower()
                // Audit Codex R11-H01 / R15-H02: if replacing a durable SUPERSEDED_CLEANUP checkpoint,
                // atomically CAS-replace it under the same `txId` with ZERO window without a witness!
                activeRestoreTx = try {
                    stateStore.savePendingRestoreTransaction(
                        PendingRestoreTransaction(
                            txId = txId,
                            phase = RestorePhase.PUBLISHING,
                            isFreshCreate = (restoreWords == null),
                            publicUsername = chosenHandle,
                            withInvite = !inviteToken.isNullOrBlank(),
                            // A setup that is interrupted from here on is finished without the words.
                            backupKeysHex = backupSubkeys.hex(),
                            accountLockHex = accountLockHex,
                            stagedNamespace = stagedNs,
                            accountIdHex = derived.accountIdHex,
                            deviceIdHex = deviceId,
                            displayName = cleanName,
                            statementJson = statementJson,
                            expectedRevision = expectedMeta.revision,
                            expectedDigestHex = expectedMeta.digestHex,
                            relayUrls = effectiveRelayUrls,
                            socks5ProxyAddress = proxy,
                            previousRelayUrls = replacementParentTx?.let {
                                (it.agreedOperatorUrls + it.previousRelayUrls).distinct()
                            } ?: emptyList(),
                            revokeOtherDevices = revokeOtherDevicesOnRestore,
                            wasLockedOrCorrupted = wasLockedOrCorrupted ||
                                forceResetCorruptedStorage ||
                                (replacementParentTx?.wasLockedOrCorrupted == true),
                            agreedRemoteRevision = replacementParentTx?.agreedRemoteRevision ?: 0L,
                            agreedRemoteDigestHex = replacementParentTx?.agreedRemoteDigestHex.orEmpty(),
                            agreedRemoteStatementJson = replacementParentTx?.agreedRemoteStatementJson.orEmpty(),
                            agreedOperatorUrls = replacementParentTx?.agreedOperatorUrls ?: emptyList(),
                        ),
                        expectedExistingTxId = replacementParentTx?.txId?.takeIf { it.isNotBlank() },
                    )
                } catch (uncertain: UncertainWitnessCommitException) {
                    preserveRestoreOnError = true
                    throw uncertain
                }
                preserveRestoreOnError = true
                val requireAllOps = restoreWords != null || effectiveRelayUrls.size >= 2
                val pubResult = runCatching {
                    onboardingRelay.publishAccountStatement(
                        derived.accountIdHex,
                        statementJson,
                        requireAllOperators = (restoreWords != null && effectiveRelayUrls.size >= 2),
                        allowOutage = true,
                    )
                    // Only fetch confirmation when publish succeeded (avoids double timeout on unreachable relay!)
                    when (
                        val confirm = onboardingRelay.fetchLatestAccountStatementChecked(
                            derived.accountIdHex,
                            statementVerifier(),
                            requireAllOperators = requireAllOps,
                            allowOutage = (restoreWords != null),
                        )
                    ) {
                        is StatementFetchResult.Found ->
                            confirm.revision == expectedMeta.revision &&
                                confirm.verifiedDigestHex == expectedMeta.digestHex
                        else -> false
                    }
                }
                pubConfirmed = pubResult.getOrDefault(false)
                if (restoreWords != null && !pubConfirmed) {
                    error(HaydnErrorCopy.SETUP_PENDING)
                }
                if (activeRestoreTx != null && pubConfirmed) {
                    activeRestoreTx = stateStore.savePendingRestoreTransaction(
                        activeRestoreTx!!.copy(
                            phase = RestorePhase.CONFIRMED,
                            publicationConfirmed = true,
                        ),
                        expectedExistingTxId = activeRestoreTx!!.txId,
                    )
                }
                if (pubConfirmed || restoreWords == null) {
                    decodeOk(
                        acct.call(
                            JSONObject().put("op", "observe").put("statement", stmtObj)
                                .toString().toByteArray(),
                        ),
                    )
                    if (activeRestoreTx != null) {
                        activeRestoreTx = stateStore.savePendingRestoreTransaction(
                            activeRestoreTx!!.copy(phase = RestorePhase.OBSERVED),
                            expectedExistingTxId = activeRestoreTx!!.txId,
                        )
                    }
                }
                stagedSucceeded = true
            }
        } finally {
            createCfg.fill(0)
            // Audit R7-H03 / R8-H04 / Codex R10-H02 / Codex R11-H01:
            // NEVER erase `stagedNs` unless we POSITIVELY confirm no durable witness references it
            // (fail-closed if reading the witness throws or returns a tx pointing at `stagedNs`!).
            if (!stagedSucceeded && !preserveRestoreOnError) {
                val witnessProbe = runCatching { stateStore.readPendingRestoreTransaction() }
                val referencedByDurableTx = witnessProbe.isFailure ||
                    witnessProbe.getOrNull()?.stagedNamespace == stagedNs
                if (!referencedByDurableTx) {
                    invalidateCachedKeyStore(stagedNs)
                    runCatching { CoppiceKeyStore.eraseNamespace(appContext, stagedNs) }
                    runCatching { lease.delete() }
                    val ownedTxId = activeRestoreTx?.txId
                    if (!ownedTxId.isNullOrBlank()) {
                        runCatching { stateStore.clearPendingRestoreTransaction(expectedTxId = ownedTxId) }
                    }
                }
            }
        }

        // Audit R3-M05 / R4-H07 / R8-H03 / Neon R8-H01 / Neon R9-H01: wipe corrupted old state/witness WHILE PRESERVING
        // BOTH PendingRestoreTransaction AND fresh 24-word recovery words so crash recovery never loses the seed!
        if (forceResetCorruptedStorage || ((wasLockedOrCorrupted || replacementParentTx?.wasLockedOrCorrupted == true) && restoreWords != null)) {
            stateStore.wipeAll(
                preserveRestoreTransaction = true,
                preserveRecoveryWords = (restoreWords == null),
            )
        }

        // Audit C-03 & R4-H08: verify pending recovery words are sealed for fresh accounts (or erased on restore)
        if (restoreWords == null) {
            if (!stateStore.hasPendingRecoveryWords(derived.accountIdHex)) {
                stateStore.savePendingRecoveryWords(derived.accountIdHex, words)
            }
        } else {
            stateStore.erasePendingRecoveryWords()
        }
        // Seal hardware-backed derived backup subkeys (dirKey + archiveKey — NEVER the 24-word seed!)
        stateStore.saveBackupSubkeys(derived.accountIdHex, backupSubkeys.dirKey, backupSubkeys.archiveKey)

        // Reuse exact (revision, digest)-verified `pubConfirmed` from lines 1600-1619 — zero duplicate network round-trip!
        val freshPubConfirmedNow = activeRestoreTx?.publicationConfirmed == true || pubConfirmed
        val pendingPubJson = if (restoreWords == null && !freshPubConfirmedNow) statementJson else null

        // Audit H-04: construct a BRAND-NEW account-scoped PersistedBetaBundle (NEVER retain prior account data!)
        // The request counts as not sent until it is saved, because the app can be ended before.
        val freshApp = newAccountState(
            cleanName, chosenHandle, derived.accountIdHex, deviceId, effectiveRelayUrls, restored = restoreWords != null, serverList, proxy,
        ).copy(requestNotSent = !inviteToken.isNullOrBlank())
        val freshBundle = syncHandleDiscoveryFields(
            PersistedBetaBundle(
                generation = 1L,
                activeAccountNamespace = stagedNs,
                appState = freshApp,
                myLatestStatementJson = statementJson,
                pendingStatementPublicationJson = pendingPubJson,
                pendingHandlePublications = onboardingPublications(chosenHandle, cleanName, effectiveRelayUrls),
                handleDiscoveryReconciled = (restoreWords == null),
                askedOwnAccountAtMs = PlatformCrypto.nowEpochMillis(),
                archiveManifestSlotIdHex = backupSubkeys.archiveManifestSlotIdHex,
                spaceToJoin = spaceToJoin.orEmpty(),
                accountLockHex = accountLockHex,
            ).withTurns(listOfNotNull(JOIN_CHOSEN.takeIf { !spaceToJoin.isNullOrEmpty() }), System.currentTimeMillis(), ::laterMs).let { if (restoreWords != null) it.withNothingRestoredYet() else it }
                .let { if (restoreWords == null) it else if (revokeOtherDevicesOnRestore) it.withOtherDevicesRemoved() else it.copy(oldPhoneStays = true) },
        )
        liveFencedConversations.clear()
        cachedOwnerSessions.clear()
        closeCachedEndpoint()
        clearCachedKeyStores()
        verifiedStatementCache.clear()
        lastFullHousekeepingAtMs = 0L
        forgetOwnAccount()
        forgetLoadedHistory()
        cachedRelayClient = null
        commitBundle(freshBundle)
        // Audit R4-H07 / R5-H07 / R8-H03: verify immediate cold readback & native account reopen,
        // mark tx PROMOTED, and ONLY THEN atomically clear witness + files!
        val coldCheck = stateStore.load()
        check(coldCheck.appState.meAccountIdHex == derived.accountIdHex && coldCheck.appState.isOnboarded) {
            "Cold encrypted state readback verification failed after onboarding"
        }
        reopenExistingAccountStatus(coldCheck)
        activeRestoreTx?.let { tx ->
            val promoted = stateStore.savePendingRestoreTransaction(
                tx.copy(phase = RestorePhase.PROMOTED),
                expectedExistingTxId = tx.txId,
            )
            stateStore.clearPendingRestoreTransaction(expectedTxId = promoted.txId.ifBlank { error("Missing promoted txId") })
        }

        // Erase old account namespace ONLY AFTER staged namespace & encrypted bundle committed & cold-verified!
        if (previousAccountNs != stagedNs) {
            closeOpenAccount(previousAccountNs)
            invalidateCachedKeyStore(previousAccountNs)
            runCatching { CoppiceKeyStore.eraseNamespace(appContext, previousAccountNs) }
            runCatching { accountLeasePath(previousAccountNs).delete() }
        }

        // The account and per-origin intents are durable. A failed PUT leaves them queued for sync.
        if (chosenHandle != null) {
            // Its key goes into the backup first, and that needs a connection.
            runCatching { checkRelayHealthInternal() }
            runCatching { publishQueuedHandleInternal(chosenHandle) }
        }

        if (!inviteToken.isNullOrBlank()) {
            // Audit R7-M23: account promotion already succeeded; surface any reservation failure in appState.lastError
            // (while keeping PendingOutgoingInvite saved if ambiguous!) instead of discarding the error!
            val greeting = introText?.trim()?.ifEmpty { "Hi, I'm $cleanName!" } ?: "Hi, I'm $cleanName!"
            runCatching {
                val parsed = parseInviteLinkPins(inviteToken, requirePins = true)
                val reserved = reserveInviteInternal(
                    token = parsed.token,
                    introText = greeting,
                    expectedCreatorAccount = parsed.accountPin!!,
                    expectedOfferSha256 = parsed.offerSha256Pin!!,
                    strictOriginUrl = parsed.strictOriginUrl,
                    creatorReal = parsed.realAccount,
                    atSetup = true,
                )
                if (!reserved) {
                    error("Invitation was already used or expired")
                }
            }.onFailure {
                // Debug builds only. Never the link, a name or an account ID.
                if (testBuild) android.util.Log.w("HaydnSetup", "request not sent: ${it.javaClass.simpleName}: ${it.message}")
                commitBundle(
                    bundle.copy(
                        appState = bundle.appState.copy(
                            requestNotSent = false,
                            lastError = if (it is OtherServerException) {
                                "Your account is ready. This invite uses another server. Send your request again to see which one."
                            } else {
                                "Your account is ready. We couldn’t confirm your request. Check the link and try again."
                            },
                        ),
                    ),
                )
            }
        }
        runCatching { checkRelayHealthInternal() }
        runCatching { checkRemovalEverywhere() }
        // Layer 2 + Layer 3 automatic restore (on 24-word / .haydn-backup restore) or initial directory sync!
        if (restoreWords != null) {
            keyForLateLists.keep(lockKey, SystemClock.elapsedRealtime())
            runCatching { restoreDirectoryAndArchiveFromRelayLocked(backupSubkeys) }
        } else {
            runCatching { syncRecoveryDirectoryLocked(force = false) }
        }
        Unit
        } finally {
            backupSubkeys.zeroize()
            lockKey.fill(0)
        }
    }
}

