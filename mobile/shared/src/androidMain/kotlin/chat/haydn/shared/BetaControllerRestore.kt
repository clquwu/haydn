package chat.haydn.shared

import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceAccount
import org.coppice.client.CoppiceApprovalPolicy
import org.coppice.client.CoppiceBootstrap
import org.coppice.client.CoppiceByteTransport
import org.coppice.client.CoppiceEndpoint
import org.coppice.client.CoppiceFailure
import org.coppice.client.CoppiceIdentity
import org.coppice.client.CoppiceKeyStore
import org.coppice.client.CoppiceOwner
import org.coppice.client.CoppiceStorage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date

/**
 * Audit Codex R10-H01: idempotent, per-destination AccountStatement history backfill!
 * - Queries `donorUrls` best-effort while IMMEDIATELY propagating verified signed forks (`IllegalStateException`).
 * - Inspects each destination operator's current head independently, verifies digest compatibility,
 *   skips already-installed revisions, and publishes ONLY the strictly ascending missing suffix
 *   `(destHeadRev + 1)..maxTargetRev` (never triggering HTTP 409 by replaying rev 1 onto an advanced operator!).
 * - Finally confirms exact `(expectedRevision, expectedDigestHex)` across `targetUrls` when provided.
 */
internal suspend fun AndroidHaydnBetaController.backfillAccountHistoryToOperators(
    accountIdHex: String,
    targetUrls: List<String>,
    donorUrls: List<String>,
    extraKnownStatements: List<String> = emptyList(),
    expectedRevision: Long? = null,
    expectedDigestHex: String? = null,
    requireAllDestinations: Boolean = (targetUrls.size >= 2),
    through: List<String>? = null,
    /** With [requireAllDestinations]: enough that half of them have it. The others get it later, see `refreshOwnStatementsStrict`. */
    allowOutage: Boolean = false,
    /** If set, only these can't be missing. */
    mustAnswer: Set<String>? = null,
): List<String> {
    val historyByRev = java.util.TreeMap<Long, String>()
    val digestByRev = mutableMapOf<Long, String>()

    fun recordStatement(stmtJson: String) {
        val info = verifyStatementJsonAndMeta(accountIdHex, stmtJson, previousJson = null)
        val prevDigest = digestByRev[info.revision]
        if (prevDigest != null && prevDigest != info.digestHex) {
            error("Divergent signed AccountStatements detected at revision ${info.revision}")
        }
        digestByRev[info.revision] = info.digestHex
        historyByRev[info.revision] = stmtJson
    }

    val ownHistory = bundle.myHistory.takeIf { it.accountIdHex == accountIdHex }?.statements.orEmpty()
    for (extra in ownHistory + extraKnownStatements) {
        if (extra.isNotBlank()) recordStatement(extra)
    }

    val distinctDonors = (donorUrls + targetUrls).distinct()
    if (distinctDonors.isNotEmpty()) {
        val donorRelay = relayClientFor(distinctDonors, through = through ?: distinctDonors)
        val donorRes = donorRelay.fetchAccountStatementsFromChecked(
            accountIdHex = accountIdHex,
            fromRevision = 1L,
            verifier = statementVerifier(),
            requireAllOperators = false,
        )
        donorRes.exceptionOrNull()?.let { err ->
            if (err is IllegalStateException) throw err // NEVER swallow a verified signed fork!
        }
        for (stmt in donorRes.getOrElse { emptyList() }) {
            recordStatement(stmt)
        }
    }

    val maxTargetRev = maxOf(
        historyByRev.lastEntry()?.key ?: 0L,
        expectedRevision ?: 0L,
    )

    var destsOk = 0
    var lastDestErr: Throwable? = null
    for (dest in targetUrls.distinct()) {
        try {
            val singleDest = relayClientFor(listOf(dest), through = through ?: targetUrls)
            val destHead = singleDest.fetchLatestAccountStatementChecked(
                accountIdHex = accountIdHex,
                verifier = statementVerifier(),
                requireAllOperators = false,
            )
            val destHeadRev: Long = when (destHead) {
                is StatementFetchResult.Found -> {
                    val expectedAtDest = digestByRev[destHead.revision]
                    if (expectedAtDest != null && expectedAtDest != destHead.verifiedDigestHex) {
                        error("Divergent signed AccountStatement on $dest at revision ${destHead.revision}")
                    }
                    digestByRev[destHead.revision] = destHead.verifiedDigestHex
                    historyByRev.putIfAbsent(destHead.revision, destHead.statementJson)
                    destHead.revision
                }
                StatementFetchResult.NotFound -> 0L
                is StatementFetchResult.Divergent -> error("Divergent account head on $dest: ${destHead.reason}")
                is StatementFetchResult.NetworkError -> throw IOException("Destination $dest unreachable: ${destHead.reason}")
            }
            if (maxTargetRev > destHeadRev) {
                for (rev in (destHeadRev + 1L)..maxTargetRev) {
                    val stmt = historyByRev[rev]
                        ?: throw IOException("Missing AccountStatement revision $rev needed to backfill $dest")
                    singleDest.publishAccountStatement(accountIdHex, stmt, requireAllOperators = true)
                }
            }
            destsOk++
        } catch (t: Throwable) {
            if (t is IllegalStateException) throw t
            lastDestErr = t
            if (requireAllDestinations && !allowOutage || mustAnswer?.contains(dest) == true) throw t
        }
    }
    if (destsOk == 0 || (requireAllDestinations && destsOk * 2 < targetUrls.distinct().size)) {
        throw (lastDestErr ?: IOException("No destination operators accepted account history backfill"))
    }

    val destRelay = relayClientFor(targetUrls, through = through ?: targetUrls)
    if (expectedRevision != null && !expectedDigestHex.isNullOrEmpty()) {
        when (
            val confirm = destRelay.fetchLatestAccountStatementChecked(
                accountIdHex = accountIdHex,
                verifier = statementVerifier(),
                requireAllOperators = requireAllDestinations,
                allowOutage = allowOutage,
            )
        ) {
            is StatementFetchResult.Found -> {
                when {
                    confirm.revision == expectedRevision -> {
                        check(confirm.verifiedDigestHex == expectedDigestHex) {
                            "Divergent AccountStatement digest at revision $expectedRevision"
                        }
                    }
                    confirm.revision > expectedRevision -> {
                        // Audit Codex R12-H05: legitimate monotonic successor revision N+1..M on another device!
                        // Fetch & verify the full consecutive chain from `expectedRevision` through `confirm.revision`
                        // and prove that our staged `(expectedRevision, expectedDigestHex)` IS an ancestor!
                        val chain = destRelay.fetchAccountStatementsFromChecked(
                            accountIdHex = accountIdHex,
                            fromRevision = expectedRevision,
                            verifier = statementVerifier(),
                            requireAllOperators = requireAllDestinations,
                            allowOutage = allowOutage,
                            expectedMinRevision = expectedRevision,
                            expectedDigestAtMinRev = expectedDigestHex,
                        ).getOrThrow()
                        var prevStmt: String? = null
                        var sawExpected = false
                        var lastRev = 0L
                        var lastDig = ""
                        for (s in chain) {
                            val meta = verifyStatementJsonAndMeta(accountIdHex, s, previousJson = prevStmt)
                            if (meta.revision == expectedRevision) {
                                check(meta.digestHex == expectedDigestHex) {
                                    "Divergent AccountStatement history at revision $expectedRevision"
                                }
                                sawExpected = true
                            }
                            historyByRev[meta.revision] = s
                            digestByRev[meta.revision] = meta.digestHex
                            lastRev = meta.revision
                            lastDig = meta.digestHex
                            prevStmt = s
                        }
                        check(sawExpected && lastRev == confirm.revision && lastDig == confirm.verifiedDigestHex) {
                            "Could not verify consecutive successor chain from revision $expectedRevision to ${confirm.revision}"
                        }
                    }
                    else -> {
                        throw IOException("Destination operator lagging behind expected revision (${confirm.revision} < $expectedRevision)")
                    }
                }
            }
            is StatementFetchResult.Divergent -> error("Divergent operator heads after backfill: ${confirm.reason}")
            StatementFetchResult.NotFound -> throw IOException("Account statement missing on destination after backfill")
            is StatementFetchResult.NetworkError -> throw IOException("Destination verification failed: ${confirm.reason}")
        }
    }
    return historyByRev.values.toList()
}

/**
 * Audit R7-H02 / R8-H01 / Neon R8-C01: NEVER check nonexistent `account.lease` file existence,
 * and NEVER match nonexistent SDK error codes (`not_found`/`state`)!
 * First probe `CoppiceKeyStore.read("$stagedNamespace/account-v1")` (returns `null` when absent,
 * throws on locked Android Keystore), then verify via authenticated `existing` open.
 */
internal fun AndroidHaydnBetaController.verifyStagedAccountExists(stagedNamespace: String, accountIdHex: String, expectedDeviceIdHex: String): Boolean {
    val ks = accountKeyStore(stagedNamespace)
    val metaProbe = ks.read("$stagedNamespace/account-v1")
    if (metaProbe == null) return false
    metaProbe.fill(0)

    val lease = accountLeasePath(stagedNamespace)
    if (cachedAccountNs == stagedNamespace) closeCachedAccount()
    val cfg = JSONObject()
        .put("version", 1)
        .put("path", lease.absolutePath)
        .put("namespace", stagedNamespace)
        .put("application", HaydnConstants.IDENTITY_NAMESPACE)
        .put("deployment", deploymentHex)
        .put("mode", JSONObject().put("kind", "existing").put("account", accountIdHex))
        .toString()
        .toByteArray(Charsets.UTF_8)
    return try {
        CoppiceAccount.open(cfg, ks).use { acct ->
            val st = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
            !st.optBoolean("retired", false) && st.optString("device_id") == expectedDeviceIdHex
        }
    } catch (cf: CoppiceFailure) {
        if (cf.code == "unauthorized" || cf.code == "invalid_state" || cf.code == "malformed") false else throw cf
    } catch (ce: CoppiceCommandError) {
        if (ce.code == "unauthorized" || ce.code == "invalid_state" || ce.code == "malformed") false else throw ce
    }
}


/**
 * Audit R5-H07 / Neon R6-M03 / R7-H01 / R7-H02 / R7-H03 / Codex R9-H01 / Neon R9-H01 / Codex R9-H03 / Codex R9-M08:
 * Phase-tracked crash-safe restore & fresh-create reconciliation!
 * - Distinguishes `BundleLoadResult.Absent`, `Present`, and `Unreadable` so transient storage failures NEVER trigger re-init/wipe!
 * - Treats `RestorePhase.PROMOTED` strictly as cleanup-only (NEVER re-runs `wipeAll` or initialization).
 * - Tracks `publicationConfirmed` orthogonally to `RestorePhase` so offline fresh-create recovery NEVER drops rev-1 publication.
 * - Preserves fresh 24-word recovery words across `wipeAll(..., preserveRecoveryWords = tx.isFreshCreate)`.
 * - Backfills history `[1..expectedRevision-1]` from `previousRelayUrls + relayUrls` before publishing `expectedRevision > 1` onto new empty operators!
 */
/**
 * Audit Codex R13-H02 / R14-M01 / R15-H02 / Neon R15-I01: erase staged namespace, lease file,
 * and any unpromoted active state pointing at `tx.stagedNamespace` WITHOUT clearing the witness yet.
 */
internal fun AndroidHaydnBetaController.executeStagedNamespaceCleanupOnly(tx: PendingRestoreTransaction) {
    if (tx.stagedNamespace.isBlank()) return
    if (cachedAccountNs == tx.stagedNamespace) closeCachedAccount()
    invalidateCachedKeyStore(tx.stagedNamespace)
    CoppiceKeyStore.eraseNamespace(appContext, tx.stagedNamespace)
    val lease = accountLeasePath(tx.stagedNamespace)
    if (lease.exists()) {
        check(lease.delete() || !lease.exists()) {
            "Failed to delete staged account lease file"
        }
    }
    val probe = accountKeyStore(tx.stagedNamespace).read("${tx.stagedNamespace}/account-v1")
    if (probe != null) {
        probe.fill(0)
        error("Staged account credential still present after eraseNamespace")
    }
    // Audit Codex R14-M01 / Neon R15-I01 / Neon R16-H01:
    // Propagate BundleLoadResult.Unreadable when restoring over normal state, but when `tx.wasLockedOrCorrupted`
    // is true, pre-existing stateStore has NOT been wiped yet and may be permanently corrupted — do NOT deadlock
    // cleanup (`tx.stagedNamespace` is already verified erased above so any bundle referencing it fails closed!).
    when (val activeRes = stateStore.loadResult()) {
        is BundleLoadResult.Unreadable -> {
            if (!tx.wasLockedOrCorrupted) {
                throw activeRes.cause
            }
        }
        is BundleLoadResult.Present -> {
            if (activeRes.bundle.activeAccountNamespace == tx.stagedNamespace) {
                stateStore.wipeAll(preserveRestoreTransaction = true, preserveRecoveryWords = false)
            }
        }
        is BundleLoadResult.Absent -> Unit
    }
}

/**
 * Audit Codex R13-H02: restartable, fail-closed cleanup for `RestorePhase.REVOKED_CLEANUP`!
 * Verifies BOTH Keystore namespace erasure AND lease file deletion BEFORE clearing the pending
 * restore transaction witness so a crash at any point resumes cleanly without stranding!
 */
internal fun AndroidHaydnBetaController.executeRevokedRestoreCleanup(tx: PendingRestoreTransaction) {
    executeStagedNamespaceCleanupOnly(tx)
    val ownedId = tx.txId.ifBlank { error("Missing txId on revoked restore transaction") }
    stateStore.clearPendingRestoreTransaction(expectedTxId = ownedId)
}

/**
 * Audit Codex R14-H02 / R15-H02 / Neon R15-I01: for an UNCONFIRMED PUBLISHING restore proposal, check whether
 * ALL relevant operators (including any explicitly selected replacement operators) unanimously agree on a
 * sequentially-linked root-signed remote history that superseded our unsubmitted proposal at `tx.expectedRevision`
 * (with `tx.deviceIdHex` absent from the remote head).
 * - If operators disagree or any operator is unreachable -> returns null (caller continues blocking!).
 * - If unanimous & superseded on background startup (`!allowAbandon`) -> preserves proposal and prompts
 *   the owner to re-enter their 24 recovery words to explicitly confirm abandoning it.
 * - If unanimous & superseded with explicit owner confirmation (`allowAbandon`) -> durably journals
 *   `SUPERSEDED_CLEANUP` with `(agreedRemoteRevision, agreedRemoteDigestHex, agreedRemoteStatementJson,
 *   agreedOperatorUrls)`, erases staged namespace while KEEPING the checkpoint witness intact for atomic
 *   replacement staging, and returns the durable `SUPERSEDED_CLEANUP` transaction!
 */
internal suspend fun AndroidHaydnBetaController.checkAndMaybeAbandonSupersededRestore(
    tx: PendingRestoreTransaction,
    extraTargetRelays: List<String> = emptyList(),
    allowAbandon: Boolean,
): PendingRestoreTransaction? {
    if (tx.isFreshCreate || tx.publicationConfirmed || tx.phase > RestorePhase.PUBLISHING) {
        return null
    }
    val relevantRelays = (tx.relayUrls + tx.previousRelayUrls + extraTargetRelays)
        .filter { it.isNotBlank() }
        .distinct()
    if (relevantRelays.isEmpty()) return null
    val remoteOnlyRes = relayClientFor(relevantRelays).fetchAccountStatementsFromChecked(
        accountIdHex = tx.accountIdHex,
        fromRevision = 1L,
        verifier = statementVerifier(),
        requireAllOperators = true,
    )
    remoteOnlyRes.exceptionOrNull()?.let { err ->
        if (err is IllegalStateException) throw err // Real remote equivocation -> fail closed!
    }
    val remoteChain = remoteOnlyRes.getOrNull() ?: return null
    if (remoteChain.isEmpty()) return null
    // Verify sequential previous-digest linkage across the entire remote chain (Neon R15-I01)
    var prevStmtJson: String? = null
    val verifiedChain = mutableListOf<Pair<VerifiedStatementInfo, String>>()
    for (stmtJson in remoteChain) {
        val info = verifyStatementJsonAndMeta(tx.accountIdHex, stmtJson, previousJson = prevStmtJson)
        verifiedChain += (info to stmtJson)
        prevStmtJson = stmtJson
    }
    val remoteAtExpected = verifiedChain.firstOrNull { it.first.revision == tx.expectedRevision }?.first ?: return null
    val (remoteHead, remoteHeadJson) = verifiedChain.lastOrNull() ?: return null
    if (remoteAtExpected.digestHex == tx.expectedDigestHex || tx.deviceIdHex in remoteHead.deviceIds) {
        return null
    }
    if (!allowAbandon) {
        error(
            HaydnErrorCopy.RESTORED_ELSEWHERE,
        )
    }
    val nextRelays = extraTargetRelays.ifEmpty { tx.relayUrls }
    val cleanupTx = stateStore.savePendingRestoreTransaction(
        tx.copy(
            phase = RestorePhase.SUPERSEDED_CLEANUP,
            relayUrls = nextRelays,
            previousRelayUrls = relevantRelays,
            agreedRemoteRevision = remoteHead.revision,
            agreedRemoteDigestHex = remoteHead.digestHex,
            agreedRemoteStatementJson = remoteHeadJson,
            agreedOperatorUrls = relevantRelays,
        ),
        expectedExistingTxId = tx.txId,
    )
    executeStagedNamespaceCleanupOnly(cleanupTx)
    return cleanupTx
}

/**
 * The backup keys of an account whose setup was interrupted. Older versions of the app didn't keep them with the transaction.
 * Without them, a restored account would never get its chats back, so its restore waits until the user enters the words again.
 */
internal fun PendingRestoreTransaction.backupKeys(
    saved: () -> Pair<ByteArray, ByteArray>?,
    words: () -> List<String>?,
): Pair<ByteArray, ByteArray>? {
    val keys = backupKeysHex.takeIf { it.isNotEmpty() }?.hexToBytes()?.let { it.copyOf(32) to it.copyOfRange(32, 64) }
        ?: saved() ?: words()?.let { RecoveryBackupCrypto.deriveSubkeys(Bip39.toSeed64(it)).run { dirKey to archiveKey } }
    check(keys != null || isFreshCreate) { HaydnErrorCopy.ACCOUNT_UNAVAILABLE }
    return keys
}

internal suspend fun AndroidHaydnBetaController.resumePendingRestoreTransaction(
    initialTx: PendingRestoreTransaction,
    allowAbandonSuperseded: Boolean = false,
): Boolean {
    var tx = initialTx
    // Audit Codex R13-H02: finish any interrupted REVOKED_CLEANUP transaction cleanly before anything else!
    if (tx.phase == RestorePhase.REVOKED_CLEANUP) {
        executeRevokedRestoreCleanup(tx)
        return false
    }
    // Audit Codex R15-H02: finish idempotent namespace erasure for SUPERSEDED_CLEANUP while KEEPING the
    // durable agreed remote checkpoint witness intact until replacement onboarding stages from it!
    if (tx.phase == RestorePhase.SUPERSEDED_CLEANUP) {
        executeStagedNamespaceCleanupOnly(tx)
        if (!allowAbandonSuperseded) {
            error(
                HaydnErrorCopy.RESTORED_ELSEWHERE,
            )
        }
        return false
    }
    var existingMatchedPrePromoted: PersistedBetaBundle? = null
    when (val loadRes = stateStore.loadResult()) {
        is BundleLoadResult.Unreadable -> {
            // If already marked PROMOTED, fail closed WITHOUT re-running wipeAll or re-initialization!
            if (tx.phase == RestorePhase.PROMOTED) {
                throw loadRes.cause
            }
            // For non-PROMOTED transactions from a corrupted-storage recovery (`wasLockedOrCorrupted`),
            // unreadable old state is expected and will be wiped only AFTER staged verification & observation.
            if (!tx.wasLockedOrCorrupted) {
                throw loadRes.cause
            }
        }
        is BundleLoadResult.Present -> {
            val existing = loadRes.bundle
            val matchesPromoted = existing.appState.isOnboarded &&
                existing.appState.meAccountIdHex == tx.accountIdHex &&
                existing.activeAccountNamespace == tx.stagedNamespace
            // Audit Codex R14-M01 / R15-M01: only take the local shortcut once PROMOTED (or fresh create);
            // an interrupted pre-PROMOTED restore MUST still run remote head reconciliation below, and if
            // still valid, preserve `existing.generation` during final commit!
            if (matchesPromoted && (tx.phase == RestorePhase.PROMOTED || tx.isFreshCreate)) {
                reopenExistingAccountStatus(existing)
                val ownedId = tx.txId.ifBlank { error("Missing txId on pending restore transaction") }
                stateStore.clearPendingRestoreTransaction(expectedTxId = ownedId)
                return true
            }
            if (matchesPromoted) {
                existingMatchedPrePromoted = existing
            }
            if (tx.phase == RestorePhase.PROMOTED) {
                // Never overwrite a different promoted account during cleanup!
                error("Promoted restore transaction does not match active encrypted account state")
            }
        }
        is BundleLoadResult.Absent -> {
            if (tx.phase == RestorePhase.PROMOTED) {
                // PROMOTED is strictly a cleanup phase — do not re-initialize blindly if promoted state disappeared!
                error("Promoted account state is missing during restore transaction cleanup")
            }
        }
    }

    if (!verifyStagedAccountExists(tx.stagedNamespace, tx.accountIdHex, tx.deviceIdHex)) {
        // Only clear if the staged credential genuinely does not exist in CoppiceKeyStore (and we never confirmed it)
        if (tx.phase == RestorePhase.STAGED && tx.txId.isNotBlank()) {
            stateStore.clearPendingRestoreTransaction(expectedTxId = tx.txId)
        }
        return false
    }

    val requireAll = tx.relayUrls.size >= 2
    if (checkAndMaybeAbandonSupersededRestore(tx, allowAbandon = allowAbandonSuperseded) != null) {
        return false
    }
    // Audit Codex R10-H01 / R12-H05 / Neon+Codex R13-H01 / R13-H02 / R13-H03:
    // 1. Reconcile the current verified account head for EVERY unpromoted non-fresh restore (INCLUDING
    //    CONFIRMED and OBSERVED!) so a device revoked after CONFIRMED is NEVER promoted as READY!
    // 2. Persist the complete ordered `pendingObserveStatements` chain [rev_N..rev_M] DURABLY BEFORE
    //    advancing `expectedRevision` / `publicationConfirmed = true` so a crash mid-observe never jumps!
    // 3. If a successor revision revoked our staged credential, persist `RestorePhase.REVOKED_CLEANUP`
    //    FIRST, then execute verified namespace erasure + witness clear so cleanup is 100% restartable!
    val shouldCheckRemoteHead = !tx.publicationConfirmed || (!tx.isFreshCreate && tx.phase < RestorePhase.PROMOTED)
    if (shouldCheckRemoteHead) {
        val extraKnown = (tx.pendingObserveStatements + tx.statementJson).filter { it.isNotBlank() }.distinct()
        val confirmedHistory = try {
            backfillAccountHistoryToOperators(
                accountIdHex = tx.accountIdHex,
                targetUrls = tx.relayUrls,
                donorUrls = tx.previousRelayUrls,
                extraKnownStatements = extraKnown,
                expectedRevision = tx.expectedRevision,
                expectedDigestHex = tx.expectedDigestHex,
                requireAllDestinations = requireAll,
                allowOutage = !tx.isFreshCreate,
            )
        } catch (fork: IllegalStateException) {
            throw fork
        } catch (_: Throwable) {
            null
        }
        if (confirmedHistory == null && !tx.isFreshCreate) return false
        if (confirmedHistory != null) {
            val orderedAll = (confirmedHistory + extraKnown)
                .map { s -> verifyStatementJsonAndMeta(tx.accountIdHex, s, previousJson = null) to s }
                .associateBy { it.first.revision }
                .toSortedMap()
            val successors = orderedAll.values.filter { (info, _) -> info.revision > tx.expectedRevision }
            val latestPair = orderedAll.values.lastOrNull()
            if (latestPair != null && tx.deviceIdHex !in latestPair.first.deviceIds) {
                // Audit Codex R13-H02: persist REVOKED_CLEANUP FIRST so namespace erasure is restartable!
                tx = stateStore.savePendingRestoreTransaction(
                    tx.copy(phase = RestorePhase.REVOKED_CLEANUP),
                    expectedExistingTxId = tx.txId,
                )
                executeRevokedRestoreCleanup(tx)
                error(HaydnErrorCopy.DEVICE_REMOVED)
            }
            if (successors.isNotEmpty() && latestPair != null) {
                val (latestInfo, latestStmtJson) = latestPair
                // Preserve full consecutive chain from earliest pending revision through latestInfo.revision!
                val minChainRev = orderedAll.keys.firstOrNull { it >= tx.expectedRevision } ?: tx.expectedRevision
                val earliestPersistedRev = tx.pendingObserveStatements
                    .mapNotNull { runCatching { verifyStatementJsonAndMeta(tx.accountIdHex, it, null).revision }.getOrNull() }
                    .minOrNull() ?: minChainRev
                val chainStartRev = minOf(earliestPersistedRev, minChainRev)
                val durableChain = orderedAll.values
                    .filter { (info, _) -> info.revision >= chainStartRev }
                    .map { it.second }
                val nextPhase = if (tx.phase < RestorePhase.CONFIRMED) RestorePhase.CONFIRMED else RestorePhase.CONFIRMED
                tx = stateStore.savePendingRestoreTransaction(
                    tx.copy(
                        phase = nextPhase,
                        publicationConfirmed = true,
                        statementJson = latestStmtJson,
                        expectedRevision = latestInfo.revision,
                        expectedDigestHex = latestInfo.digestHex,
                        pendingObserveStatements = durableChain,
                    ),
                    expectedExistingTxId = tx.txId,
                )
            } else if (!tx.publicationConfirmed) {
                val nextPhase = if (tx.phase < RestorePhase.CONFIRMED) RestorePhase.CONFIRMED else tx.phase
                val durableChain = (tx.pendingObserveStatements + tx.statementJson).filter { it.isNotBlank() }.distinct()
                tx = stateStore.savePendingRestoreTransaction(
                    tx.copy(
                        phase = nextPhase,
                        publicationConfirmed = true,
                        pendingObserveStatements = durableChain,
                    ),
                    expectedExistingTxId = tx.txId,
                )
            }
        }
    }

    // Phase CONFIRMED -> OBSERVED: observe strictly consecutive revisions `(curLocalRev + 1)..tx.expectedRevision`!
    val lease = accountLeasePath(tx.stagedNamespace)
    if (cachedAccountNs == tx.stagedNamespace) closeCachedAccount()
    val cfg = JSONObject()
        .put("version", 1)
        .put("path", lease.absolutePath)
        .put("namespace", tx.stagedNamespace)
        .put("application", HaydnConstants.IDENTITY_NAMESPACE)
        .put("deployment", deploymentHex)
        .put("mode", JSONObject().put("kind", "existing").put("account", tx.accountIdHex))
        .toString()
        .toByteArray(Charsets.UTF_8)
    CoppiceAccount.open(cfg, accountKeyStore(tx.stagedNamespace)).use { acct ->
        val st = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
        var curLocalRev = st.optLong("revision", 0L)
        if (curLocalRev < tx.expectedRevision) {
            val stmtByRev = java.util.TreeMap<Long, String>()
            for (s in (tx.pendingObserveStatements + tx.statementJson)) {
                if (s.isNotBlank()) {
                    val m = verifyStatementJsonAndMeta(tx.accountIdHex, s, previousJson = null)
                    stmtByRev[m.revision] = s
                }
            }
            // Audit Neon/Codex R13-H01: if any consecutive intermediate revision `(curLocalRev + 1)..tx.expectedRevision`
            // is absent from persisted `pendingObserveStatements`, reconstruct the exact missing suffix from relays!
            val missingIntermediate = ((curLocalRev + 1L)..tx.expectedRevision).any { it !in stmtByRev }
            if (missingIntermediate) {
                val fetchOrigins = (tx.relayUrls + tx.previousRelayUrls).distinct()
                if (fetchOrigins.isNotEmpty()) {
                    val suffix = relayClientFor(fetchOrigins).fetchAccountStatementsFromChecked(
                        accountIdHex = tx.accountIdHex,
                        fromRevision = curLocalRev + 1L,
                        verifier = statementVerifier(),
                        requireAllOperators = false,
                    ).getOrThrow()
                    for (s in suffix) {
                        val m = verifyStatementJsonAndMeta(tx.accountIdHex, s, previousJson = null)
                        stmtByRev[m.revision] = s
                    }
                }
            }
            for (targetRev in (curLocalRev + 1L)..tx.expectedRevision) {
                val stmtToObs = stmtByRev[targetRev]
                    ?: error("Missing consecutive AccountStatement revision $targetRev required for native observe")
                decodeOk(
                    acct.call(
                        JSONObject().put("op", "observe").put("statement", JSONObject(stmtToObs))
                            .toString().toByteArray(),
                    ),
                )
                curLocalRev = targetRev
            }
        }
        val post = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
        check(post.optLong("revision", 0L) == tx.expectedRevision && post.optString("digest") == tx.expectedDigestHex) {
            "Staged restore native account pin mismatch after observe"
        }
    }
    if (tx.phase < RestorePhase.OBSERVED || tx.pendingObserveStatements.isNotEmpty()) {
        tx = stateStore.savePendingRestoreTransaction(
            tx.copy(phase = RestorePhase.OBSERVED, pendingObserveStatements = emptyList()),
            expectedExistingTxId = tx.txId,
        )
    }

    val cleanName = DisplayNamePolicy.requireValid(tx.displayName)
    // Audit R8-H03 / Neon R8-H01 / Neon R9-H01 / Codex R15-M01:
    val backupKeys = tx.backupKeys(
        saved = { runCatching { stateStore.readBackupSubkeys(tx.accountIdHex) }.getOrNull() },
        words = { runCatching { stateStore.readPendingRecoveryWords(tx.accountIdHex) }.getOrNull() },
    )
    // If an interrupted pre-PROMOTED promotion already wrote an active bundle matching `tx.stagedNamespace`
    // (and remote reconciliation above confirmed it is NOT revoked!), preserve its committed `generation` so
    // `commitBundle` cleanly writes `generation + 1` instead of colliding on `generation = 1`!
    val promotedBundle: PersistedBetaBundle = if (existingMatchedPrePromoted != null) {
        if (!tx.isFreshCreate) {
            stateStore.erasePendingRecoveryWords()
        }
        syncHandleDiscoveryFields(
            existingMatchedPrePromoted.copy(
                myLatestStatementJson = tx.statementJson,
                appState = existingMatchedPrePromoted.appState.copy(
                    storageInitState = StorageInitState.READY,
                    hasPendingRestore = false,
                    isOnboarded = true,
                    meName = cleanName,
                    relayUrls = tx.relayUrls,
                ),
            ),
        )
    } else {
        if (tx.wasLockedOrCorrupted) {
            stateStore.wipeAll(
                preserveRestoreTransaction = true,
                preserveRecoveryWords = tx.isFreshCreate,
            )
        }
        if (!tx.isFreshCreate) {
            stateStore.erasePendingRecoveryWords()
        }
        val chosenHandle = HandlePolicy.onboardingUsername(tx.publicUsername, restoring = !tx.isFreshCreate)
        syncHandleDiscoveryFields(
            PersistedBetaBundle(
                generation = 1L,
                activeAccountNamespace = tx.stagedNamespace,
                appState = newAccountState(
                    cleanName, chosenHandle, tx.accountIdHex, tx.deviceIdHex, tx.relayUrls, restored = !tx.isFreshCreate, serverList,
                ).copy(requestNotSent = tx.withInvite),
                myLatestStatementJson = tx.statementJson,
                // Audit Neon R9-H01 / Codex R9-H03: check independent `publicationConfirmed` flag (NEVER `phase < CONFIRMED`)!
                pendingStatementPublicationJson = if (tx.isFreshCreate && !tx.publicationConfirmed) tx.statementJson else null,
                pendingHandlePublications = onboardingPublications(chosenHandle, cleanName, tx.relayUrls),
                // Audit Codex R12-H04: restored accounts start with handleDiscoveryReconciled=false so we never falsely report invitation-only!
                handleDiscoveryReconciled = tx.isFreshCreate,
            ).let { if (tx.isFreshCreate) it else it.withNothingRestoredYet() }
                .let { if (tx.isFreshCreate || !tx.revokeOtherDevices) it else it.withOtherDevicesRemoved() },
        )
    }
    // The account can't make these again, so it only counts as ready once they are saved.
    backupKeys?.let { (dir, archive) ->
        stateStore.saveBackupSubkeys(tx.accountIdHex, dir, archive)
        dir.fill(0)
        archive.fill(0)
    }
    liveFencedConversations.clear()
    forgetLoadedHistory()
    if (existingMatchedPrePromoted != null) {
        bundle = existingMatchedPrePromoted
    }
    commitBundle(promotedBundle)
    val cold = stateStore.load()
    check(cold.appState.meAccountIdHex == tx.accountIdHex && cold.appState.isOnboarded)
    reopenExistingAccountStatus(cold)
    tx = stateStore.savePendingRestoreTransaction(
        tx.copy(phase = RestorePhase.PROMOTED),
        expectedExistingTxId = tx.txId,
    )
    stateStore.clearPendingRestoreTransaction(expectedTxId = tx.txId.ifBlank { error("Missing txId on restore tx") })
    return true
}


/**
 * Audit H-07, H-04, R4-H03, Neon M-05: verify reopened native CoppiceAccount is NOT retired,
 * matches device_id, and has compatible `(revision, digest)` with `loaded.myLatestStatementJson`
 * (reconciling any `pendingOwnAccountStatements` from an interrupted refresh!).
 */
internal fun AndroidHaydnBetaController.reopenExistingAccountStatus(loaded: PersistedBetaBundle): PersistedBetaBundle {
    if (loaded.appState.meAccountIdHex.isEmpty()) return loaded
    val ns = loaded.activeAccountNamespace.ifBlank { "haydn.beta.account.v1" }
    return withAccountClosed(ns) { checkAccount(loaded, ns) }
}

private fun AndroidHaydnBetaController.checkAccount(loaded: PersistedBetaBundle, ns: String): PersistedBetaBundle {
    val app = loaded.appState
    val cfg = JSONObject()
        .put("version", 1)
        .put("path", accountLeasePath(ns).absolutePath)
        .put("namespace", ns)
        .put("application", HaydnConstants.IDENTITY_NAMESPACE)
        .put("deployment", deploymentHex)
        .put("mode", JSONObject().put("kind", "existing").put("account", app.meAccountIdHex))
        .toString()
        .toByteArray(Charsets.UTF_8)
    return CoppiceAccount.open(cfg, accountKeyStore(ns)).use { acct ->
        var status = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
        check(!status.optBoolean("retired", false)) {
            "Local Coppice account credential is retired; restore with your 24 recovery words."
        }
        check(status.optString("device_id") == app.meDeviceIdHex) {
            "Device credential mismatch with encrypted state; failing closed."
        }
        var nativeRev = status.optLong("revision", 0L)
        var nativeDigest = status.optString("digest", "")

        // Reconcile any persisted pendingOwnAccountStatements from an interrupted refresh (Audit R4-H03)
        var reconciled = loaded
        if (loaded.pendingOwnAccountStatements.isNotEmpty()) {
            val sortedPending = loaded.pendingOwnAccountStatements
                .map { it to JSONObject(it).optLong("revision", 0L) }
                .sortedBy { (_, r) -> r }
                .distinctBy { (_, r) -> r }
                .map { (s, _) -> s }
            var prevStmt = loaded.myLatestStatementJson
            var revDetected = false
            for (s in sortedPending) {
                val info = verifyStatementJsonAndMeta(app.meAccountIdHex, s, previousJson = prevStmt)
                if (app.meDeviceIdHex !in info.deviceIds) revDetected = true
                prevStmt = s
                if (info.revision > nativeRev) {
                    decodeOk(acct.call(JSONObject().put("op", "observe").put("statement", JSONObject(s)).toString().toByteArray()))
                }
            }
            status = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
            nativeRev = status.optLong("revision", 0L)
            nativeDigest = status.optString("digest", "")
            val finalJson = prevStmt ?: sortedPending.last()
            val finalInfo = verifyStatementJsonAndMeta(app.meAccountIdHex, finalJson, null)
            check(nativeRev == finalInfo.revision && nativeDigest == finalInfo.digestHex) {
                "Reconciled native account pin mismatch (rev=$nativeRev vs ${finalInfo.revision})"
            }
            val revokeReason = "Own account device authorization revoked. Egress fenced."
            // Audit Neon R5-M04: quarantine pending drafts & outgoing queued messages on startup revocation recovery!
            val reconciledOutbox = if (revDetected) {
                loaded.outboxDrafts.mapValues { (_, drafts) ->
                    drafts.map { d ->
                        if (d.status == "queued" || d.status == "prepared") {
                            d.copy(status = "quarantined", quarantineReason = revokeReason)
                        } else d
                    }
                }
            } else {
                loaded.outboxDrafts
            }
            reconciled = loaded.copy(
                myLatestStatementJson = finalJson,
                pendingOwnAccountStatements = emptyList(),
                conversationMeta = loaded.conversationMeta.mapValues { (_, m) ->
                    val existing = m.pendingEndpointStatements[app.meAccountIdHex].orEmpty()
                    m.copy(
                        pendingEndpointStatements = m.pendingEndpointStatements +
                            (app.meAccountIdHex to (existing + sortedPending)),
                        egressFenced = if (revDetected) true else m.egressFenced,
                    )
                },
                outboxDrafts = reconciledOutbox,
                appState = if (revDetected) {
                    loaded.appState.copy(
                        conversations = loaded.appState.conversations.map { chat ->
                            chat.copy(
                                trustStatus = BetaTrustStatus.KEY_CHANGED,
                                messages = chat.messages.map { m ->
                                    if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                                        m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                                    } else m
                                },
                            )
                        },
                    )
                } else loaded.appState,
            )
        } else {
            val cachedJson = loaded.myLatestStatementJson
            if (!cachedJson.isNullOrBlank()) {
                val cachedInfo = verifyStatementJsonAndMeta(app.meAccountIdHex, cachedJson, previousJson = null)
                check(nativeRev == cachedInfo.revision && nativeDigest == cachedInfo.digestHex) {
                    "Native account statement pin mismatch (native=$nativeRev/$nativeDigest vs state=${cachedInfo.revision}/${cachedInfo.digestHex}); failing closed."
                }
            }
        }
        reconciled
    }
}

/** Fills [PersistedBetaBundle.myHistory] while there are servers that still know everything. */
internal suspend fun AndroidHaydnBetaController.keepOwnHistory() {
    val me = bundle.appState.meAccountIdHex
    val latest = bundle.myLatestStatementJson ?: return
    val last = verifyStatementJsonAndMeta(me, latest, previousJson = null)
    val known = bundle.myHistory.with(me, latest, last.revision)
    if (known != null) {
        if (known != bundle.myHistory) commitBundle(bundle.copy(myHistory = known))
        return
    }
    val now = PlatformCrypto.nowEpochMillis()
    if (now < nextHistoryAtMs) return
    nextHistoryAtMs = now + 10 * 60_000L
    val all = relayClientForOwnRecord().fetchAccountStatementsFromChecked(
        accountIdHex = me, fromRevision = 1L, verifier = statementVerifier(), requireAllOperators = false,
    ).getOrThrow()
    var history = OwnHistory(me)
    var before: String? = null
    for (statement in all) {
        val info = verifyStatementJsonAndMeta(me, statement, previousJson = before)
        if (info.revision > last.revision) break
        history = history.with(me, statement, info.revision) ?: return
        before = statement
    }
    if (before?.let { verifyStatementJsonAndMeta(me, it, previousJson = null) }?.digestHex == last.digestHex) {
        commitBundle(bundle.copy(myHistory = history))
    }
}
