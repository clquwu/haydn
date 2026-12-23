package chat.haydn.shared

import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CancellationException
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

// --- Internal Cryptographic & Protocol Helpers ---

/**
 * Local sendability check (no network I/O) so offline drafts can be durably persisted first (Audit R2-M04 / R8-H02).
 * Excludes permanently archived read-only chats' already-uploaded drafts from the active outbox byte budget,
 * and checks projected aggregate bytes INCLUDING [candidateDraftB64Len].
 */
internal fun AndroidHaydnBetaController.ensureConversationLocallySendable(
    conversationId: String,
    candidateDraftB64Len: Int = 0,
): ConversationCryptoMeta {
    val convo = bundle.appState.conversations.firstOrNull { it.id == conversationId }
        ?: error("Unknown conversation")
    require(!convo.isReadOnlyArchive) {
        convo.archiveDividerNote?.takeIf { it == HaydnErrorCopy.CONTACT_DELETED } ?: HaydnErrorCopy.ARCHIVED
    }
    require(convo.trustStatus != BetaTrustStatus.KEY_CHANGED) {
        HaydnErrorCopy.SENDING_PAUSED
    }
    val meta = bundle.conversationMeta[conversationId]
        ?: error("Missing Coppice session metadata for conversation")
    require(!isConversationFenced(conversationId)) {
        HaydnErrorCopy.SENDING_PAUSED
    }
    // Audit R7-M14 / R8-H02: enforce both per-chat count AND projected global active byte budget!
    val chatDrafts = bundle.outboxDrafts[conversationId].orEmpty()
    require(chatDrafts.size < ANDROID_MAX_DRAFTS_PER_CHAT && chatDrafts.size < HaydnConstants.MAX_UNRETIRED_SENDS) {
        HaydnErrorCopy.FULL_QUEUE
    }
    val archivedIds = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    val totalActiveOutboxBytes = bundle.outboxDrafts.entries.sumOf { (cid, list) ->
        if (cid in archivedIds) 0 else list.sumOf { it.eventBytesB64.length }
    }
    require(totalActiveOutboxBytes + candidateDraftB64Len <= ANDROID_MAX_OUTBOX_BYTES) {
        HaydnErrorCopy.FULL_QUEUE
    }
    return meta
}

/**
 * Audit R8-H02: retire contiguous resolved (`uploaded`/`abandoned`) draft prefixes during normal reconciliation
 * AND proactively before rejecting new sends for capacity!
 * Uses threshold 32 (strictly below the 256 per-chat ceiling!) or [forceIfAny] when near capacity,
 * and propagates retirement errors explicitly instead of swallowing them.
 */
internal suspend fun AndroidHaydnBetaController.retireResolvedPrefixIfNeeded(
    conversationId: String,
    forceIfAny: Boolean = false,
) {
    if (isConversationFenced(conversationId)) return
    val mNow = bundle.conversationMeta[conversationId] ?: return
    if (!mNow.enrollmentComplete) return
    val updatedDrafts = bundle.outboxDrafts[conversationId].orEmpty().sortedBy { it.sequence }
    if (updatedDrafts.isEmpty()) return
    var retirableThrough: Long? = null
    var retirableCount = 0
    var retirableBytes = 0
    for (d in updatedDrafts) {
        if (d.status == "uploaded" || d.status == "abandoned") {
            retirableThrough = d.sequence
            retirableCount++
            retirableBytes += d.eventBytesB64.length
        } else {
            break
        }
    }
    val shouldRetire = retirableThrough != null &&
        retirableThrough > mNow.retiredThroughSequence &&
        (forceIfAny || retirableCount >= ANDROID_OUTBOX_RETIRE_THRESHOLD || retirableBytes >= 512 * 1024)
    if (!shouldRetire || retirableThrough == null) return

    retireContiguousPrefixOnEndpoint(mNow, retirableThrough)
    val remaining = updatedDrafts.filter { it.sequence > retirableThrough }
    val latestMeta = bundle.conversationMeta[conversationId] ?: mNow
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (
                conversationId to latestMeta.copy(
                    retiredThroughSequence = retirableThrough,
                    unretiredSinceLastRetire = remaining.size,
                )
            ),
            outboxDrafts = bundle.outboxDrafts + (conversationId to remaining),
        ),
    )
}

internal fun AndroidHaydnBetaController.totalActiveOutboxBytes(): Int {
    val archivedIds = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    return bundle.outboxDrafts.entries.sumOf { (cid, list) ->
        if (cid in archivedIds) 0 else list.sumOf { it.eventBytesB64.length }
    }
}

/**
 * Audit Neon R9-M02 / Codex R9-M01: sweep and retire contiguous resolved prefixes across ALL active
 * unfenced enrolled conversations whenever global active bytes + [candidateBytes] exceed [pressureThresholdBytes].
 * Propagates the first retirement error if global pressure still remains above threshold after sweeping!
 */
internal suspend fun AndroidHaydnBetaController.retireAcrossActiveChatsIfNearByteBudget(
    candidateBytes: Int,
    pressureThresholdBytes: Int = ANDROID_MAX_OUTBOX_BYTES,
) {
    if (totalActiveOutboxBytes() + candidateBytes <= pressureThresholdBytes) return
    val archivedIds = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    var firstErr: Throwable? = null
    val activeIds = bundle.outboxDrafts.keys
        .filter { it !in archivedIds && !isConversationFenced(it) }
        .sortedByDescending { cid -> bundle.outboxDrafts[cid].orEmpty().sumOf { it.eventBytesB64.length } }
    for (cid in activeIds) {
        if (totalActiveOutboxBytes() + candidateBytes <= pressureThresholdBytes) break
        runCatching { retireResolvedPrefixIfNeeded(cid, forceIfAny = true) }
            .onFailure { if (firstErr == null) firstErr = it }
    }
    if (firstErr != null && totalActiveOutboxBytes() + candidateBytes > pressureThresholdBytes) {
        throw firstErr!!
    }
}

/**
 * Audit R8-H02 / Neon R9-M02 / Codex R9-M01: centralized outbox admission helper for BOTH normal messages
 * and control events (`sendEventInternal` & `enqueueAndTransmitControlEvent`).
 * Proactively retires local chat prefix (if at threshold) AND sweeps cross-chat resolved prefixes under global
 * 4 MiB pressure BEFORE checking capacity, surfacing cleanup failures if capacity remains blocked!
 */
internal suspend fun AndroidHaydnBetaController.prepareOutboxAdmission(
    conversationId: String,
    candidateDraftB64Len: Int,
): ConversationCryptoMeta {
    var cleanupErr: Throwable? = null
    val currentDrafts = bundle.outboxDrafts[conversationId].orEmpty()
    if (currentDrafts.size >= ANDROID_OUTBOX_RETIRE_THRESHOLD) {
        runCatching { retireResolvedPrefixIfNeeded(conversationId, forceIfAny = true) }
            .onFailure { cleanupErr = it }
    }
    if (totalActiveOutboxBytes() + candidateDraftB64Len > ANDROID_MAX_OUTBOX_BYTES) {
        runCatching {
            retireAcrossActiveChatsIfNearByteBudget(
                candidateBytes = candidateDraftB64Len,
                pressureThresholdBytes = ANDROID_MAX_OUTBOX_BYTES,
            )
        }.onFailure { if (cleanupErr == null) cleanupErr = it }
    }
    return try {
        ensureConversationLocallySendable(conversationId, candidateDraftB64Len = candidateDraftB64Len)
    } catch (capErr: IllegalArgumentException) {
        if (cleanupErr != null) {
            throw IllegalStateException(
                "${capErr.message} (outbox retirement failed: ${cleanupErr!!.message})",
                cleanupErr,
            )
        }
        throw capErr
    }
}


internal suspend fun AndroidHaydnBetaController.sendEventInternal(
    conversationId: String,
    event: HaydnEvent,
    asyncTransmit: Boolean = false,
    /** Saved in the same step as the message, so there is never one without the other. */
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
    localPreviewMessage: (seq: Long, delivery: BetaDeliveryStatus, replyPreview: String?) -> BetaMessage,
): Result<Unit> = runCatching {
    val encodedBytes = event.encode()
    val encodedB64 = Base64.encodeToString(encodedBytes, Base64.NO_WRAP)
    // Audit R8-H02 / Neon R9-M02 / Codex R9-M01: centralized proactive local + cross-chat outbox retirement
    // BEFORE checking capacity, surfacing cleanup failures if capacity remains blocked!
    val meta = prepareOutboxAdmission(conversationId, candidateDraftB64Len = encodedB64.length)
    val convo = bundle.appState.conversations.first { it.id == conversationId }

    val seq = meta.nextOutboxSequence

    // Audit H-03: persist immutable encoded event bytes BEFORE calling Coppice send!
    val draft = PersistedOutboxDraft(
        sequence = seq,
        eventIdHex = event.eventIdHex,
        eventBytesB64 = encodedB64,
        status = "queued",
        expiresAtMs = event.expiresAtMs,
    )
    val updatedMeta = meta.copy(
        nextOutboxSequence = seq + 1,
        unretiredSinceLastRetire = meta.unretiredSinceLastRetire + 1,
    )
    val quoted = (event.kind as? EventKind.Text)?.replyToHex?.let { targetId ->
        convo.messages.firstOrNull { it.eventIdHex == targetId }
    }
    val initialDelivery = if (updatedMeta.enrollmentComplete && bundle.appState.relayConnected) {
        BetaDeliveryStatus.SENDING
    } else {
        BetaDeliveryStatus.QUEUED_OFFLINE
    }
    val queuedMsg = localPreviewMessage(seq, initialDelivery, quoted?.summary()?.take(80)).copy(replyExpiresAtMs = quoted?.expiresAtMs)
    // Audit Codex R11-M06: distinguish uncertain durable witness commit from ordinary pre-commit rejection!
    try {
        persistDraftAndMessage(conversationId, draft, queuedMsg, updatedMeta, alongside)
    } catch (uncertain: UncertainWitnessCommitException) {
        throw UncertainAdmissionException(
            eventIdHex = event.eventIdHex,
            message = "Checking whether this phone saved your message…",
            cause = uncertain,
        )
    }

    // Audit Codex R10-M07: once `persistDraftAndMessage` succeeds, the message is DURABLY ADMITTED!
    // Any post-admission transmission or outcome-save failure is non-fatal (returns Result.success so the
    // composer clears and never duplicates the admitted message; syncNow() reconciles the exact draft!).
    val expectedAccountIdHex = bundle.appState.meAccountIdHex
    if (asyncTransmit) {
        controllerScope.launch {
            serializedTx {
                runCatching {
                    transmitAdmittedDraftLocked(
                        conversationId = conversationId,
                        seq = seq,
                        queuedMsg = queuedMsg,
                        expectedAccountIdHex = expectedAccountIdHex,
                    )
                }
            }
        }
    } else {
        runCatching {
            transmitAdmittedDraftLocked(
                conversationId = conversationId,
                seq = seq,
                queuedMsg = queuedMsg,
                expectedAccountIdHex = expectedAccountIdHex,
            )
        }
    }
}

internal suspend fun AndroidHaydnBetaController.transmitAdmittedDraftLocked(
    conversationId: String,
    seq: Long,
    queuedMsg: BetaMessage,
    expectedAccountIdHex: String,
) {
    if (bundle.appState.meAccountIdHex != expectedAccountIdHex) return
    val pendingDrafts = bundle.outboxDrafts[conversationId]
        .orEmpty()
        .filter { it.status == "queued" || it.status == "prepared" }
        .sortedBy { it.sequence }
    if (pendingDrafts.isEmpty()) return
    val currentMeta = bundle.conversationMeta[conversationId] ?: return
    if (!currentMeta.enrollmentComplete) return

    // Gate actual cryptographic send/upload strictly on statement freshness (Audit H-01, R2-C02)
    val freshOk = runCatching {
        refreshOwnStatementsStrict()
        refreshPeerStatementsStrict(currentMeta.peerAccountIdHex)
    }.isSuccess
    if (!freshOk) {
        // Downgrade any optimistic SENDING indicators to honest QUEUED_OFFLINE if statements couldn't refresh
        val latestChat = bundle.appState.conversations.firstOrNull { it.id == conversationId }
        for (d in pendingDrafts) {
            val msg = latestChat?.messages?.firstOrNull { it.eventIdHex == d.eventIdHex }
                ?: if (d.sequence == seq) queuedMsg else null
            if (msg?.delivery == BetaDeliveryStatus.SENDING) {
                updateDraftAndMessageOutcome(
                    conversationId = conversationId,
                    sequence = d.sequence,
                    baseMessage = msg,
                    delivery = BetaDeliveryStatus.QUEUED_OFFLINE,
                    msgIdHex = d.coppiceMessageIdHex,
                )
            }
        }
        return // Safely queued offline; will reconcile once statements refresh
    }

    if (isConversationFenced(conversationId)) {
        val latestChat = bundle.appState.conversations.firstOrNull { it.id == conversationId }
        val anchor = latestChat?.messages?.firstOrNull { it.eventIdHex == queuedMsg.eventIdHex } ?: queuedMsg
        updateDraftAndMessageOutcome(
            conversationId = conversationId,
            sequence = seq,
            baseMessage = anchor,
            delivery = BetaDeliveryStatus.QUARANTINED_REVOKED,
            msgIdHex = null,
            fenceReason = "Device authorization revoked. Egress fenced.",
        )
        return
    }

    // Strict FIFO sequence drain so rapid typing bursts can NEVER reorder messages under async scheduling!
    var anySent = false
    for (draft in pendingDrafts) {
        val freshMeta = bundle.conversationMeta[conversationId] ?: currentMeta
        if (isConversationFenced(conversationId)) break
        val latestDraft = bundle.outboxDrafts[conversationId]?.firstOrNull { it.sequence == draft.sequence }
            ?: continue
        if (latestDraft.status != "queued" && latestDraft.status != "prepared") continue

        val (finalDelivery, msgIdHex) = transmitImmutableDraft(freshMeta, latestDraft)
        // Audit R4-H01: engage live in-memory fence BEFORE atomic commit when QUARANTINED_REVOKED!
        if (finalDelivery == BetaDeliveryStatus.QUARANTINED_REVOKED) {
            liveFencedConversations.add(conversationId)
        }
        val baseMsg = bundle.appState.conversations
            .firstOrNull { it.id == conversationId }
            ?.messages
            ?.firstOrNull { it.eventIdHex == latestDraft.eventIdHex }
            ?: if (latestDraft.sequence == seq) queuedMsg else null
        val fenceReason = if (finalDelivery == BetaDeliveryStatus.QUARANTINED_REVOKED) {
            "Peer device authorization failed or revoked"
        } else null
        if (baseMsg != null) {
            updateDraftAndMessageOutcome(
                conversationId = conversationId,
                sequence = latestDraft.sequence,
                baseMessage = baseMsg,
                delivery = finalDelivery,
                msgIdHex = msgIdHex,
                fenceReason = fenceReason,
            )
        } else {
            updateDraftStatusOnly(
                conversationId = conversationId,
                sequence = latestDraft.sequence,
                delivery = finalDelivery,
                msgIdHex = msgIdHex,
                fenceReason = fenceReason,
            )
        }
        if (finalDelivery == BetaDeliveryStatus.QUARANTINED_REVOKED) {
            return
        }
        if (finalDelivery == BetaDeliveryStatus.SENT_TO_RELAY) {
            anySent = true
        }
    }
    // Audit R8-H02 / Codex R9-M01: retire resolved prefix promptly during ordinary sending;
    // surface any cleanup error in `appState.lastError` WITHOUT rolling back/duplicating the committed send!
    if (anySent) {
        runCatching { retireResolvedPrefixIfNeeded(conversationId, forceIfAny = false) }
            .onFailure {
                runCatching {
                    commitBundle(
                        bundle.copy(
                            appState = bundle.appState.copy(
                                lastError = "Message sent. Haydn couldn’t clear the sending record yet. Don’t send it again.",
                            ),
                        ),
                    )
                }
            }
    }
}

internal suspend fun AndroidHaydnBetaController.enqueueAndTransmitControlEvent(
    meta: ConversationCryptoMeta,
    event: HaydnEvent,
    /** Otherwise it waits for [reconcileOutboxDrafts]. */
    now: Boolean = true,
    /** Saved in the same step that puts the event into the outbox. */
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
): BetaDeliveryStatus {
    val encodedBytes = event.encode()
    val encodedB64 = Base64.encodeToString(encodedBytes, Base64.NO_WRAP)
    // Audit R3-H02 / R8-H02 / Neon R9-M02 / Codex R9-M01: centralized admission + cross-chat 4 MiB pressure trigger!
    val freshMeta = prepareOutboxAdmission(meta.groupIdHex, candidateDraftB64Len = encodedB64.length)
    val existingDrafts = bundle.outboxDrafts[freshMeta.groupIdHex].orEmpty()
    val seq = freshMeta.nextOutboxSequence
    val draft = PersistedOutboxDraft(
        sequence = seq,
        eventIdHex = event.eventIdHex,
        eventBytesB64 = encodedB64,
        status = "queued",
        expiresAtMs = event.expiresAtMs,
    )
    val nextMeta = freshMeta.copy(
        nextOutboxSequence = seq + 1,
        unretiredSinceLastRetire = freshMeta.unretiredSinceLastRetire + 1,
    )
    commitBundle(
        alongside(
            bundle.copy(
                conversationMeta = bundle.conversationMeta + (freshMeta.groupIdHex to nextMeta),
                outboxDrafts = bundle.outboxDrafts + (freshMeta.groupIdHex to (existingDrafts + draft)),
            ),
        ),
    )
    if (now && nextMeta.enrollmentComplete && !isConversationFenced(freshMeta.groupIdHex)) {
        val (delivery, msgId) = transmitImmutableDraft(nextMeta, draft)
        if (delivery == BetaDeliveryStatus.QUARANTINED_REVOKED) {
            liveFencedConversations.add(freshMeta.groupIdHex)
        }
        updateDraftStatusOnly(
            conversationId = freshMeta.groupIdHex,
            sequence = seq,
            delivery = delivery,
            msgIdHex = msgId,
            fenceReason = if (delivery == BetaDeliveryStatus.QUARANTINED_REVOKED) {
                "Authorization rejected on control event"
            } else null,
        )
        if (delivery == BetaDeliveryStatus.SENT_TO_RELAY) {
            runCatching { retireResolvedPrefixIfNeeded(freshMeta.groupIdHex, forceIfAny = false) }
                .onFailure {
                    runCatching {
                        commitBundle(
                            bundle.copy(
                                appState = bundle.appState.copy(
                                    lastError = "Haydn couldn’t clear old sending records yet.",
                                ),
                            ),
                        )
                    }
                }
        }
        return delivery
    }
    return BetaDeliveryStatus.QUEUED_OFFLINE
}

/**
 * Audit H-03, H-04, R4-H01: reconcile pending/prepared encrypted drafts on startup/sync via
 * Coppice `send_operation(sequence, bytes)` without re-encoding, and retire ONLY the
 * contiguous resolved prefix! Returns `true` ONLY when freshness succeeded and fence remains clear.
 */
internal suspend fun AndroidHaydnBetaController.reconcileOutboxDrafts(meta: ConversationCryptoMeta): Boolean {
    if (isConversationFenced(meta.groupIdHex)) return false
    val drafts = bundle.outboxDrafts[meta.groupIdHex].orEmpty()
    if (drafts.isEmpty()) return true

    // Fail closed if statement freshness cannot be established
    val freshOk = runCatching {
        refreshOwnStatementsStrict()
        refreshPeerStatementsStrict(meta.peerAccountIdHex)
    }.isSuccess
    if (!freshOk) return false

    val currentMeta = bundle.conversationMeta[meta.groupIdHex] ?: meta
    if (isConversationFenced(meta.groupIdHex)) return false
    for (draft in drafts.sortedBy { it.sequence }) {
        if (draft.status == "queued" || draft.status == "prepared") {
            val (delivery, msgId) = transmitImmutableDraft(currentMeta, draft)
            val isRevoked = delivery == BetaDeliveryStatus.QUARANTINED_REVOKED
            if (isRevoked) liveFencedConversations.add(meta.groupIdHex)
            val existingMsg = bundle.appState.conversations
                .firstOrNull { it.id == meta.groupIdHex }
                ?.messages
                ?.firstOrNull { it.eventIdHex == draft.eventIdHex }
            val reason = if (isRevoked) "Authorization rejected during retry" else null
            if (existingMsg != null) {
                updateDraftAndMessageOutcome(meta.groupIdHex, draft.sequence, existingMsg, delivery, msgId, reason)
            } else {
                updateDraftStatusOnly(meta.groupIdHex, draft.sequence, delivery, msgId, reason)
            }
            if (isRevoked) {
                return false
            }
        }
    }

    // Audit R8-H02: retire contiguous resolved prefix during normal reconciliation (propagating errors!)
    retireResolvedPrefixIfNeeded(meta.groupIdHex, forceIfAny = false)
    // Audit R7-H07: return true ONLY when NO draft remains unresolved (queued/prepared/quarantined) AND unfenced,
    // so pollConversationMessages NEVER runs over unresolved/unreconciled sends!
    val postDrafts = bundle.outboxDrafts[meta.groupIdHex].orEmpty()
    val hasUnresolved = postDrafts.any {
        it.status == "queued" || it.status == "prepared" || it.status == "quarantined"
    }
    return !hasUnresolved && !isConversationFenced(meta.groupIdHex)
}

/**
 * Audit M-02 / R3-M02 / R4-H03 / R5-H09: verify & reconcile native endpoint pins for BOTH self & peer
 * BEFORE any flush-capable endpoint operation (`send`, `poll_delivery`, `retire_sends`), observing any
 * strictly newer revisions and verifying EXACT post-observe `(revision, digest)` via `account_status`!
 * Returns `true` if `meta.pendingEndpointStatements` was non-empty and can now be safely cleared.
 */
internal fun AndroidHaydnBetaController.reconcileEndpointAccountPins(
    ep: CoppiceEndpoint,
    meta: ConversationCryptoMeta,
    myStmt: String,
    peerStmt: String,
): Boolean {
    val meAcct = bundle.appState.meAccountIdHex
    val myLatestMeta = verifyStatementJsonAndMeta(meAcct, myStmt, previousJson = null)
    val peerLatestMeta = verifyStatementJsonAndMeta(meta.peerAccountIdHex, peerStmt, previousJson = null)

    val mePinObj = decodeOk(
        ep.call(JSONObject().put("op", "account_status").put("account", meAcct).toString().toByteArray()),
    ).optJSONObject("pin")
    val meNativeRev = mePinObj?.optLong("revision", 0L) ?: 0L
    val meNativeDigest = mePinObj?.optString("digest", "").orEmpty()

    val peerPinObj = decodeOk(
        ep.call(JSONObject().put("op", "account_status").put("account", meta.peerAccountIdHex).toString().toByteArray()),
    ).optJSONObject("pin")
    val peerNativeRev = peerPinObj?.optLong("revision", 0L) ?: 0L
    val peerNativeDigest = peerPinObj?.optString("digest", "").orEmpty()

    if (meNativeRev > myLatestMeta.revision ||
        (meNativeRev == myLatestMeta.revision && meNativeDigest.isNotEmpty() && meNativeDigest != myLatestMeta.digestHex)
    ) {
        throw CoppiceCommandError("conflict")
    }
    if (peerNativeRev > peerLatestMeta.revision ||
        (peerNativeRev == peerLatestMeta.revision && peerNativeDigest.isNotEmpty() && peerNativeDigest != peerLatestMeta.digestHex)
    ) {
        throw CoppiceCommandError("conflict")
    }

    val pendingForMe = meta.pendingEndpointStatements[meAcct].orEmpty()
    val pendingForPeer = meta.pendingEndpointStatements[meta.peerAccountIdHex].orEmpty()
    val myChain = (if (pendingForMe.isNotEmpty()) pendingForMe + myStmt else listOf(myStmt))
        .map { it to JSONObject(it).optLong("revision", 0L) }
        .filter { (_, rev) -> rev > meNativeRev }
        .sortedBy { (_, rev) -> rev }
        .distinctBy { (_, rev) -> rev }
        .map { (s, _) -> s }
    val peerChain = (if (pendingForPeer.isNotEmpty()) pendingForPeer + peerStmt else listOf(peerStmt))
        .map { it to JSONObject(it).optLong("revision", 0L) }
        .filter { (_, rev) -> rev > peerNativeRev }
        .sortedBy { (_, rev) -> rev }
        .distinctBy { (_, rev) -> rev }
        .map { (s, _) -> s }

    if (myChain.isEmpty() && peerChain.isEmpty()) {
        // Fast-path (zero security tradeoff): when ZERO new statements needed observation and BOTH
        // native pins ALREADY matched exact `(revision, digest)` above, skip 2 redundant `account_status` JNI calls!
        if (meNativeRev == myLatestMeta.revision &&
            meNativeDigest == myLatestMeta.digestHex &&
            peerNativeRev == peerLatestMeta.revision &&
            peerNativeDigest == peerLatestMeta.digestHex
        ) {
            return meta.pendingEndpointStatements.isNotEmpty()
        }
    }

    for (s in myChain) {
        decodeOk(ep.call(JSONObject().put("op", "observe_account").put("statement", JSONObject(s)).toString().toByteArray()))
    }
    for (s in peerChain) {
        decodeOk(ep.call(JSONObject().put("op", "observe_account").put("statement", JSONObject(s)).toString().toByteArray()))
    }

    // Audit R5-H09: mandatory post-observe exact `(revision, digest)` verification!
    val mePostPin = decodeOk(
        ep.call(JSONObject().put("op", "account_status").put("account", meAcct).toString().toByteArray()),
    ).optJSONObject("pin")
    val mePostRev = mePostPin?.optLong("revision", 0L) ?: 0L
    val mePostDigest = mePostPin?.optString("digest", "").orEmpty()
    if (mePostRev != myLatestMeta.revision || mePostDigest != myLatestMeta.digestHex) {
        throw CoppiceCommandError("conflict")
    }
    val peerPostPin = decodeOk(
        ep.call(JSONObject().put("op", "account_status").put("account", meta.peerAccountIdHex).toString().toByteArray()),
    ).optJSONObject("pin")
    val peerPostRev = peerPostPin?.optLong("revision", 0L) ?: 0L
    val peerPostDigest = peerPostPin?.optString("digest", "").orEmpty()
    if (peerPostRev != peerLatestMeta.revision || peerPostDigest != peerLatestMeta.digestHex) {
        throw CoppiceCommandError("conflict")
    }
    return meta.pendingEndpointStatements.isNotEmpty()
}

internal suspend fun AndroidHaydnBetaController.retireContiguousPrefixOnEndpoint(meta: ConversationCryptoMeta, throughSeq: Long) {
    if (isConversationFenced(meta.groupIdHex)) return
    val myStmt = bundle.myLatestStatementJson ?: error("Missing own statement for retire_sends")
    val peerStmt = bundle.peerStatementsJson[meta.peerAccountIdHex] ?: error("Missing peer statement for retire_sends")
    val relay = relayClient()
    // Audit M-05: pre-fetch Owner RPC session OUTSIDE CoppiceEndpoint to avoid FFI reentry!
    val ownerSession = preFetchOwnerSession(meta.groupIdHex, meta.originOperatorUrl)
    val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
    val epKs = keyStoreFor(epNs)
    val epCfg = existingEndpointConfig(meta, epNs)
    val transport = makeEndpointTransport(meta, relay, allowEgress = !meta.egressFenced, ownerSession = ownerSession)
    var shouldClearPending = false
    try {
        withEndpoint(meta, epCfg, epKs, transport) { ep ->
            // Audit R5-H09: verify & reconcile exact endpoint account pins BEFORE retire_sends!
            shouldClearPending = reconcileEndpointAccountPins(ep, meta, myStmt, peerStmt)
            decodeOk(ep.call(JSONObject().put("op", "retire_sends").put("through", throughSeq).toString().toByteArray()))
        }
    } catch (cf: CoppiceFailure) {
        if (cf.code == "unauthorized" || cf.code == "conflict") {
            engageEgressFenceAndKeyChanged(meta.groupIdHex, "Account pin conflict during retire_sends")
        }
        throw cf
    } catch (ce: CoppiceCommandError) {
        if (ce.code == "unauthorized" || ce.code == "conflict") {
            engageEgressFenceAndKeyChanged(meta.groupIdHex, "Account pin conflict during retire_sends")
        }
        throw ce
    } finally {
        if (shouldClearPending) {
            val latestMeta = bundle.conversationMeta[meta.groupIdHex] ?: meta
            runCatching {
                commitBundle(
                    bundle.copy(
                        conversationMeta = bundle.conversationMeta + (
                            meta.groupIdHex to latestMeta.copy(pendingEndpointStatements = emptyMap())
                        ),
                    ),
                )
            }
        }
    }
}

/** Debug builds only. Logs the error code, never message content, keys or account IDs. */
private fun AndroidHaydnBetaController.logSendFailure(sequence: Long, error: Throwable) {
    if (isDebuggableBuild()) android.util.Log.w("HaydnSend", "send $sequence: ${error.javaClass.simpleName}: ${error.message}")
}

internal suspend fun AndroidHaydnBetaController.transmitImmutableDraft(
    meta: ConversationCryptoMeta,
    draft: PersistedOutboxDraft,
): Pair<BetaDeliveryStatus, String?> {
    if (isConversationFenced(meta.groupIdHex)) {
        return BetaDeliveryStatus.QUARANTINED_REVOKED to draft.coppiceMessageIdHex
    }
    val myStmt = bundle.myLatestStatementJson ?: return BetaDeliveryStatus.QUEUED_OFFLINE to null
    val peerStmt = bundle.peerStatementsJson[meta.peerAccountIdHex]
        ?: return BetaDeliveryStatus.QUEUED_OFFLINE to null
    if (meta.myOfferHex.isEmpty() || meta.peerOfferHex.isEmpty()) {
        return BetaDeliveryStatus.QUEUED_OFFLINE to null
    }

    val exactEventBytes = Base64.decode(draft.eventBytesB64, Base64.DEFAULT)
    var observedApplied = false
    return try {
        val relay = relayClient()
        // Audit M-05: pre-fetch Owner RPC session OUTSIDE CoppiceEndpoint so transport callbacks NEVER reenter FFI!
        val ownerSession = preFetchOwnerSession(meta.groupIdHex, meta.originOperatorUrl)
        val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
        val epKs = keyStoreFor(epNs)
        val epCfg = existingEndpointConfig(meta, epNs)
        val deliveryTransport = makeEndpointTransport(meta, relay, allowEgress = true, ownerSession = ownerSession)

        val auth = JSONObject()
            .put("statements", JSONArray().put(JSONObject(myStmt)).put(JSONObject(peerStmt)))
            .put(
                "members",
                JSONArray()
                    .put(JSONObject().put("binding", JSONObject(meta.myBindingJson)).put("offer", meta.myOfferHex))
                    .put(JSONObject().put("binding", JSONObject(meta.peerBindingJson)).put("offer", meta.peerOfferHex)),
            )

        val sendCmd = JSONObject()
            .put("op", "send")
            .put("sequence", draft.sequence)
            .put("bytes", exactEventBytes.toHexLower())
            .put("authorization", auth)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val reply = withEndpoint(meta, epCfg, epKs, deliveryTransport) { ep ->
            // Audit M-02 / R3-M02 / R4-H03 / R5-H09: reconcile & verify EXACT post-observe pins BEFORE send!
            observedApplied = reconcileEndpointAccountPins(ep, meta, myStmt, peerStmt)

            // Audit H-03 / Neon M-04 / R7-H07: query `send_operation` WITHOUT swallowing errors!
            // Only treat explicit `operation == null` as absent; propagate any state/conflict/storage error
            // so unreadable or mismatched operations fail closed instead of silently calling `send` again.
            val existingRes = decodeOk(
                ep.call(
                    JSONObject()
                        .put("op", "send_operation")
                        .put("sequence", draft.sequence)
                        .put("bytes", exactEventBytes.toHexLower())
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                ),
            )
            val existingOp = if (existingRes.isNull("operation")) null else existingRes.getJSONObject("operation")
            if (existingOp != null && existingOp.optBoolean("abandoned", false)) {
                throw CoppiceCommandError("conflict")
            }
            val existingMsgId = if (existingOp != null && !existingOp.isNull("message_id")) {
                existingOp.optString("message_id", "")
            } else ""
            if (existingOp != null &&
                Regex("^[0-9a-f]{64}$").matches(existingMsgId) &&
                !existingOp.optBoolean("upload_pending", true) &&
                !existingOp.optBoolean("abandoned", false)
            ) {
                JSONObject().put("operation", existingOp)
            } else {
                decodeOk(ep.call(sendCmd))
            }
        }
        val op = reply.getJSONObject("operation")
        val msgId = if (op.isNull("message_id")) null else op.optString("message_id", "").ifEmpty { null }
        val pending = op.optBoolean("upload_pending", true)
        val status = if (!pending) BetaDeliveryStatus.SENT_TO_RELAY else BetaDeliveryStatus.QUEUED_OFFLINE
        if (!pending) wakePeer(meta, exactEventBytes)
        status to msgId
    } catch (cf: CoppiceFailure) {
        logSendFailure(draft.sequence, cf)
        if (cf.code == "unauthorized" || cf.code == "conflict") {
            BetaDeliveryStatus.QUARANTINED_REVOKED to draft.coppiceMessageIdHex
        } else {
            BetaDeliveryStatus.QUEUED_OFFLINE to draft.coppiceMessageIdHex
        }
    } catch (ce: CoppiceCommandError) {
        logSendFailure(draft.sequence, ce)
        if (ce.code == "unauthorized" || ce.code == "conflict") {
            BetaDeliveryStatus.QUARANTINED_REVOKED to draft.coppiceMessageIdHex
        } else {
            BetaDeliveryStatus.QUEUED_OFFLINE to draft.coppiceMessageIdHex
        }
    } catch (t: Throwable) {
        logSendFailure(draft.sequence, t)
        BetaDeliveryStatus.QUEUED_OFFLINE to draft.coppiceMessageIdHex
    } finally {
        // Audit M-02 / R3-M02: persist cleared pendingEndpointStatements IMMEDIATELY once observed
        // (even if sendCmd threw a transient network error) so older revisions are NEVER replayed!
        if (observedApplied && meta.pendingEndpointStatements.isNotEmpty()) {
            val latestMeta = bundle.conversationMeta[meta.groupIdHex] ?: meta
            runCatching {
                commitBundle(
                    bundle.copy(
                        conversationMeta = bundle.conversationMeta + (
                            meta.groupIdHex to latestMeta.copy(pendingEndpointStatements = emptyMap())
                        ),
                    ),
                )
            }
        }
    }
}


/** Throws only if [handle] was cancelled or if [failedSaves] went up meanwhile. */
internal suspend fun skipUnless(failedSaves: () -> Int, handle: suspend () -> Unit) {
    val before = failedSaves()
    try {
        handle()
    } catch (e: Throwable) {
        if (e is CancellationException || failedSaves() != before) throw e
    }
}

/** True when everything on the server was read. */
internal suspend fun AndroidHaydnBetaController.pollConversationMessages(meta: ConversationCryptoMeta): Boolean {
    if (isConversationFenced(meta.groupIdHex)) return true // Audit H-04 / R4-H01: never invoke delivery transport while fenced!
    val myStmt = bundle.myLatestStatementJson ?: return false
    val peerStmt = bundle.peerStatementsJson[meta.peerAccountIdHex] ?: return false
    val relay = relayClient()
    // Audit M-05: pre-fetch Owner RPC session OUTSIDE CoppiceEndpoint!
    val ownerSession = preFetchOwnerSession(meta.groupIdHex, meta.originOperatorUrl)
    val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
    val epKs = keyStoreFor(epNs)
    val epCfg = existingEndpointConfig(meta, epNs)
    val transport = makeEndpointTransport(meta, relay, allowEgress = true, ownerSession = ownerSession)

    var shouldClearPending = false
    var allRead = false
    val page = try {
        withEndpoint(meta, epCfg, epKs, transport) { ep ->
            // Audit R5-H09: verify & reconcile exact endpoint account pins BEFORE poll_delivery!
            shouldClearPending = reconcileEndpointAccountPins(ep, meta, myStmt, peerStmt)
            val report = decodeOk(ep.call("""{"op":"poll_delivery"}""".toByteArray()))
            allRead = !report.optBoolean("mailbox_more") && report.optInt("unavailable") == 0
            decodeOk(
                ep.call(
                    JSONObject().put("op", "messages").put("after", meta.messageCursor).put("limit", 32)
                        .toString().toByteArray(),
                ),
            )
        }
    } catch (cf: CoppiceFailure) {
        if (cf.code == "unauthorized" || cf.code == "conflict") {
            engageEgressFenceAndKeyChanged(meta.groupIdHex, "Account pin conflict during message poll")
        }
        throw cf
    } catch (ce: CoppiceCommandError) {
        if (ce.code == "unauthorized" || ce.code == "conflict") {
            engageEgressFenceAndKeyChanged(meta.groupIdHex, "Account pin conflict during message poll")
        }
        throw ce
    } finally {
        if (shouldClearPending) {
            val latestMeta = bundle.conversationMeta[meta.groupIdHex] ?: meta
            runCatching {
                commitBundle(
                    bundle.copy(
                        conversationMeta = bundle.conversationMeta + (
                            meta.groupIdHex to latestMeta.copy(pendingEndpointStatements = emptyMap())
                        ),
                    ),
                )
            }
        }
    }

    val liveMeta = bundle.conversationMeta[meta.groupIdHex] ?: meta
    val nextCursor = page.getLong("after")
    val msgs = page.getJSONArray("messages")
    if (msgs.length() == 0 && nextCursor == liveMeta.messageCursor) return allRead

    val convo = bundle.appState.conversations.firstOrNull { it.id == meta.groupIdHex } ?: return false
    val existingIds = convo.messages.map { it.eventIdHex }.toMutableSet()
    val mutableMsgs = convo.messages.toMutableList()
    var newUnread = convo.unreadCount
    var receivedUserMessage = false
    val newUnnotifiedMsgKeys = mutableListOf<String>()
    var nextChatReactionIdx = bundle.reactionIndex[convo.id].orEmpty()
    val deferredHydratedReactions = mutableMapOf<String, Map<String, String>>()
    var reactionsMutated = false
    var decryptedPeerMessage = false
    val newExpiringRows = mutableMapOf<String, Long>()
    var timed = convo
    /** Why reading stopped halfway. Everything after [readTo] is read again next time. */
    var stoppedBy: Throwable? = null
    var readTo = liveMeta.messageCursor
    val nowMs = PlatformCrypto.nowEpochMillis()

    var peerName = convo.title
    var newName: Pair<String, Long>? = null
    var servers = liveMeta

    fun addNotice(notice: BetaMessage) {
        mutableMsgs.add(notice)
        if (foregroundThreadConversationId != convo.id) {
            newUnread++
            newUnnotifiedMsgKeys += "msg|${convo.id}|${notice.eventIdHex}"
        }
    }

    for (i in 0 until msgs.length()) {
        val m = msgs.getJSONObject(i)
        if (i > 0) msgs.getJSONObject(i - 1).optLong("cursor", 0L).takeIf { it > 0L }?.let { readTo = it }
        val senderMember = m.getString("sender")
        if (senderMember == meta.myMemberIdHex) {
            // Own rows need deleting on time too.
            val own = runCatching { HaydnEvent.decode(m.getString("bytes").hexToBytes()) }.getOrNull()
            own?.expiresAtMs?.let { newExpiringRows[m.getString("id")] = it }
            continue
        }
        // Audit H-05: fail closed if DM peerMemberIdHex is missing or mismatched!
        if (!convo.isGroup && (meta.peerMemberIdHex.isEmpty() || senderMember != meta.peerMemberIdHex)) {
            continue
        }
        val rawBytes = m.getString("bytes").hexToBytes()
        val decoded = runCatching { HaydnEvent.decode(rawBytes) }.getOrNull() ?: continue
        decryptedPeerMessage = true
        val expiresAt = DisappearingMessages.localDeadline(decoded, nowMs)
        if (expiresAt != null) {
            newExpiringRows[m.getString("id")] = expiresAt
            if (expiresAt <= nowMs) continue
        }
        if (!existingIds.add(decoded.eventIdHex)) continue

        // Nobody accepted a chat with this person, so only their group messages count.
        if (convo.groupOnly && decoded.kind !is EventKind.GroupSync && decoded.kind !is EventKind.Profile && decoded.kind !is EventKind.ChatServers) continue

        val safeTs = messageTime(decoded.createdAtMs, nowMs)
        val msgCursor = m.optLong("cursor", 0L).takeIf { it > 0L }
        val isHidden = decoded.eventIdHex in liveMeta.hiddenEventIds

        when (val k = decoded.kind) {
            is EventKind.Text -> {
                val quoted = k.replyToHex?.let { tid -> mutableMsgs.firstOrNull { it.eventIdHex == tid } }
                mutableMsgs.add(
                    BetaMessage(
                        eventIdHex = decoded.eventIdHex,
                        coppiceMessageIdHex = m.optString("id", ""),
                        coppiceCursor = msgCursor,
                        fromMe = false,
                        senderName = convo.title,
                        text = k.body,
                        replyToEventIdHex = k.replyToHex,
                        replyPreviewText = quoted?.summary()?.take(80),
                        replyExpiresAtMs = quoted?.expiresAtMs,
                        createdAtMs = safeTs,
                        timeLabel = formatTime(safeTs),
                        hiddenLocally = isHidden,
                        expiresAtMs = expiresAt,
                    ),
                )
                receivedUserMessage = true
                if (!isHidden && foregroundThreadConversationId != convo.id) {
                    newUnread++
                    newUnnotifiedMsgKeys += "msg|${convo.id}|${decoded.eventIdHex}"
                }
            }
            is EventKind.Reaction -> {
                // Audit Codex R11-M08: persist incoming reactions in durable reactionIndex AND update BOTH
                // recent projection AND hydrated older pages so reactions on older messages are NEVER lost!
                nextChatReactionIdx = nextChatReactionIdx.withReaction(
                    target = k.targetIdHex,
                    actor = meta.peerAccountIdHex,
                    emoji = k.emoji,
                    known = knownMessageIds(convo.id),
                    before = mutableMsgs.firstOrNull { it.eventIdHex == k.targetIdHex }?.reactions
                        ?: hydratedOlderMessages[convo.id]?.firstOrNull { it.eventIdHex == k.targetIdHex }?.reactions
                        ?: emptyMap(),
                )
                val nextReactions = nextChatReactionIdx[k.targetIdHex].orEmpty()
                reactionsMutated = true
                val idx = mutableMsgs.indexOfFirst { it.eventIdHex == k.targetIdHex }
                if (idx >= 0) {
                    mutableMsgs[idx] = mutableMsgs[idx].copy(reactions = nextReactions)
                }
                // Audit Codex R12-M08: defer hydratedOlderMessages mutation until AFTER commitBundle succeeds!
                deferredHydratedReactions[k.targetIdHex] = nextReactions
            }
            is EventKind.VoiceNote -> {
                mutableMsgs.add(
                    BetaMessage(
                        eventIdHex = decoded.eventIdHex,
                        coppiceMessageIdHex = m.optString("id", ""),
                        coppiceCursor = msgCursor,
                        fromMe = false,
                        senderName = convo.title,
                        voiceDurationMs = k.durationMs,
                        voiceObjectIdHex = k.objectRef.objectId,
                        voiceKeyHex = k.objectRef.keyHex,
                        voiceSha256Hex = k.objectRef.ciphertextSha256Hex,
                        voiceCaption = k.caption,
                        mediaMirrors = k.objectRef.mirrors,
                        createdAtMs = safeTs,
                        timeLabel = formatTime(safeTs),
                        hiddenLocally = isHidden,
                        expiresAtMs = expiresAt,
                    ),
                )
                receivedUserMessage = true
                if (!isHidden && foregroundThreadConversationId != convo.id) {
                    newUnread++
                    newUnnotifiedMsgKeys += "msg|${convo.id}|${decoded.eventIdHex}"
                }
            }
            is EventKind.FileCard -> {
                mutableMsgs.add(
                    BetaMessage(
                        eventIdHex = decoded.eventIdHex,
                        coppiceMessageIdHex = m.optString("id", ""),
                        coppiceCursor = msgCursor,
                        fromMe = false,
                        senderName = convo.title,
                        fileName = sanitizeAttachmentName(k.displayName),
                        fileMimeType = k.mimeType,
                        fileSizeLabel = formatBytes(k.sizeBytes),
                        fileObjectIdHex = k.objectRef.objectId,
                        fileKeyHex = k.objectRef.keyHex,
                        fileSha256Hex = k.objectRef.ciphertextSha256Hex,
                        mediaMirrors = k.objectRef.mirrors,
                        createdAtMs = safeTs,
                        timeLabel = formatTime(safeTs),
                        hiddenLocally = isHidden,
                        expiresAtMs = expiresAt,
                    ),
                )
                receivedUserMessage = true
                if (!isHidden && foregroundThreadConversationId != convo.id) {
                    newUnread++
                    newUnnotifiedMsgKeys += "msg|${convo.id}|${decoded.eventIdHex}"
                }
            }
            is EventKind.CallOffer -> {
                // Audit R2-M10: ignore stale call offers older than 60 seconds
                val incoming = if (kotlin.math.abs(nowMs - decoded.createdAtMs) > 60_000L) null else {
                    synchronized(callSm) {
                        callSm.onIncomingOffer(
                            callIdHex = k.callIdHex,
                            conversationId = convo.id,
                            peerName = convo.title,
                            video = k.video,
                            peerRequestsRelayOnly = k.relayOnly,
                            localHideIp = bundle.appState.hideIpFromContacts,
                            sdp = k.sdp,
                        )
                    }
                }
                if (incoming != null) {
                    _activeCall.value = incoming
                } else {
                    // Too late, or on another call.
                    addNotice(missedCallNotice(decoded.eventIdHex, k.video, safeTs))
                }
            }
            is EventKind.CallAnswer -> {
                // Audit R2-M10 / Neon L-02 / R7-M18: enforce peer's RELAY_ONLY requirement & fail closed without TURN!
                if (synchronized(callSm) { callSm.state.conversationId } != convo.id) continue
                val nextCall = synchronized(callSm) {
                    callSm.onRemoteAnswerConnecting(k.callIdHex, peerRequestsRelayOnly = k.relayOnly)
                }
                _activeCall.value = nextCall
                // Turns the camera and microphone off and tells the other phone, once this chat has been read.
                if (nextCall.phase == CallPhase.ENDED) controllerScope.launch { endActiveCall(nextCall.endReason ?: "hangup") }
                if (nextCall.phase == CallPhase.CONNECTING && k.sdp.startsWith("v=")) {
                    runCatching {
                        webRtcEngine.applyRemoteAnswerSdp(k.callIdHex, meta.peerAccountIdHex, k.sdp)
                    }.onFailure { controllerScope.launch { endActiveCall("connection failed") } }
                }
            }
            is EventKind.CallIce -> {
                webRtcEngine.addRemoteIceCandidate(
                    callIdHex = k.callIdHex,
                    peerKey = meta.peerAccountIdHex,
                    sdpMid = k.sdpMid,
                    sdpMLineIndex = k.sdpMlineIndex,
                    candidateSdp = k.candidate,
                )
            }
            is EventKind.CallEnd -> {
                // Everyone in a group call knows its ID, so an end only counts in the chat the call is in.
                val ended = if (synchronized(callSm) { callSm.state.conversationId } == convo.id) endCallFromPeer(k) else null
                if (ended?.phase == CallPhase.INCOMING_RINGING) {
                    addNotice(missedCallNotice(decoded.eventIdHex, ended.videoEnabled, safeTs))
                }
            }
            is EventKind.DisappearingTimer -> {
                mutableMsgs.add(timerNotice(decoded.eventIdHex, convo.title, k.seconds, safeTs))
                timed = timed.withTimer(k.seconds, safeTs, decoded.eventIdHex)
            }
            is EventKind.Unknown -> if (decoded.important) addNotice(updateNeededNotice(decoded.eventIdHex, peerName, safeTs))
            is EventKind.ChatServers -> servers = servers.withServersFrom(k, testBuild, ::mayContact)
            is EventKind.Profile -> if (k.displayName != peerName) {
                if (!convo.groupOnly && peerName != NEW_CONTACT) mutableMsgs.add(newNameNotice(decoded.eventIdHex, peerName, k.displayName, safeTs))
                peerName = k.displayName
                newName = decoded.eventIdHex to safeTs
            }
            is EventKind.GroupSync -> {
                try {
                    skipUnlessUnsaved {
                        handleIncomingGroupSync(
                            senderAccountIdHex = meta.peerAccountIdHex,
                            senderDisplayName = convo.title,
                            syncEvent = k,
                            createdAtMs = safeTs,
                        )
                    }
                } catch (e: Throwable) {
                    stoppedBy = e
                }
            }
            else -> Unit
        }
        if (stoppedBy != null) break
    }
    val updatedMeta = liveMeta.copy(messageCursor = if (stoppedBy == null) nextCursor else readTo)

    val updatedConvos = bundle.appState.conversations.map {
        if (it.id != convo.id) it
        else it.copy(
            title = peerName,
            messages = mutableMsgs,
            unreadCount = newUnread,
            unreadIds = it.unreadIds + newUnnotifiedMsgKeys.map { key -> key.substringAfterLast('|') },
            disappearingSeconds = timed.disappearingSeconds,
            disappearingSetAtMs = timed.disappearingSetAtMs,
            disappearingSetBy = timed.disappearingSetBy,
            offeredServer = servers.offeredServers.firstOrNull { server -> !mayContact(server) }.orEmpty(),
        )
    }
    val hasConfirmedOutgoing = mutableMsgs.any {
        it.fromMe && (it.delivery == BetaDeliveryStatus.SENT_TO_RELAY || it.delivery == BetaDeliveryStatus.DELIVERED_TO_DEVICE)
    }
    val triggerNudge = receivedUserMessage && hasConfirmedOutgoing && !bundle.appState.wordsSaved
    val updatedReactionIndex = if (!reactionsMutated) {
        bundle.reactionIndex
    } else if (nextChatReactionIdx.isEmpty()) {
        bundle.reactionIndex - convo.id
    } else {
        bundle.reactionIndex + (convo.id to nextChatReactionIdx)
    }
    // Audit Neon R12-L02: if owner decrypted any authentic peer message, joiner is confirmed active!
    val finalUpdatedMeta = if (updatedMeta.isOwner && decryptedPeerMessage && !updatedMeta.joinerFinalizedAcked) {
        updatedMeta.copy(joinerFinalizedAcked = true, pendingFinalizedNotifyJson = "")
    } else {
        updatedMeta
    }
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (meta.groupIdHex to finalUpdatedMeta.withServersOf(servers)),
            reactionIndex = updatedReactionIndex,
            expiringRows = if (newExpiringRows.isEmpty()) bundle.expiringRows
            else bundle.expiringRows + (convo.id to bundle.expiringRows[convo.id].orEmpty() + newExpiringRows),
            unnotifiedIncomingKeys = (bundle.unnotifiedIncomingKeys + newUnnotifiedMsgKeys).distinct(),
            appState = bundle.appState.copy(
                conversations = updatedConvos,
                twoWayExchangesCompleted = if (triggerNudge) bundle.appState.twoWayExchangesCompleted + 1 else bundle.appState.twoWayExchangesCompleted,
                showProgressiveRecoveryNudge = if (triggerNudge) true else bundle.appState.showProgressiveRecoveryNudge,
            ),
        ).let {
            val (id, at) = newName ?: return@let it
            it.withNameInGroups(meta.peerAccountIdHex, peerName) { before, now -> newNameNotice(id, before, now, at) }
        },
    )
    // Audit Codex R12-M08: apply hydrated older reaction updates ONLY AFTER durable commitBundle succeeds!
    if (deferredHydratedReactions.isNotEmpty()) {
        hydratedOlderMessages[convo.id]?.let { older ->
            hydratedOlderMessages[convo.id] = older.map { om ->
                deferredHydratedReactions[om.eventIdHex]?.let { om.copy(reactions = it) } ?: om
            }
            publishUiState(bundle)
        }
    }
    stoppedBy?.let { throw it }
    return allRead && msgs.length() < 32
}


internal fun AndroidHaydnBetaController.persistDraftAndMessage(
    conversationId: String,
    draft: PersistedOutboxDraft,
    message: BetaMessage,
    meta: ConversationCryptoMeta,
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle,
) {
    val updatedConvos = bundle.appState.conversations.map { chat ->
        if (chat.id != conversationId) chat
        else chat.copy(messages = chat.messages + message)
    }
    val existingDrafts = bundle.outboxDrafts[conversationId].orEmpty()
    commitBundle(
        alongside(
            bundle.copy(
                conversationMeta = bundle.conversationMeta + (conversationId to meta),
                outboxDrafts = bundle.outboxDrafts + (conversationId to (existingDrafts + draft)),
                appState = bundle.appState.copy(conversations = updatedConvos),
            ),
        ),
    )
}

/**
 * Audit R4-H01: atomically commit draft + message outcome AND (when `fenceReason != null`)
 * egress fence + quarantine remaining drafts + KEY_CHANGED in ONE SINGLE `commitBundle`!
 */
internal fun AndroidHaydnBetaController.updateDraftAndMessageOutcome(
    conversationId: String,
    sequence: Long,
    baseMessage: BetaMessage,
    delivery: BetaDeliveryStatus,
    msgIdHex: String?,
    fenceReason: String? = null,
) {
    val shouldFence = fenceReason != null || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED
    if (shouldFence) liveFencedConversations.add(conversationId)
    val draftStatus = when (delivery) {
        BetaDeliveryStatus.SENT_TO_RELAY -> "uploaded"
        BetaDeliveryStatus.QUARANTINED_REVOKED -> "quarantined"
        else -> if (msgIdHex != null) "prepared" else "queued"
    }
    val updatedDrafts = bundle.outboxDrafts[conversationId].orEmpty().map { d ->
        when {
            d.sequence == sequence -> d.copy(
                status = draftStatus,
                coppiceMessageIdHex = msgIdHex ?: d.coppiceMessageIdHex,
                quarantineReason = if (shouldFence) (fenceReason ?: d.quarantineReason) else d.quarantineReason,
            )
            shouldFence && (d.status == "queued" || d.status == "prepared") -> d.copy(
                status = "quarantined",
                quarantineReason = fenceReason ?: "Authorization revoked",
            )
            else -> d
        }
    }
    val nextMessage = baseMessage.copy(coppiceMessageIdHex = msgIdHex ?: baseMessage.coppiceMessageIdHex, delivery = delivery)
    val updatedConvos = bundle.appState.conversations.map { chat ->
        if (chat.id != conversationId) chat
        else {
            val idx = chat.messages.indexOfFirst { it.eventIdHex == baseMessage.eventIdHex }
            val baseList = if (idx >= 0) {
                chat.messages.toMutableList().also { it[idx] = nextMessage }
            } else if (nextMessage.isExpired(PlatformCrypto.nowEpochMillis())) {
                chat.messages // It disappeared while waiting to be sent. Do not bring it back.
            } else {
                chat.messages + nextMessage
            }
            // Audit Neon R7-L02: when fencing, also quarantine sibling queued/sending UI bubbles!
            val nextList = if (shouldFence) {
                baseList.map { m ->
                    if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                        m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                    } else m
                }
            } else baseList
            chat.copy(
                messages = nextList,
                trustStatus = if (shouldFence) BetaTrustStatus.KEY_CHANGED else chat.trustStatus,
            )
        }
    }
    val nextMetaMap = if (shouldFence) {
        val curMeta = bundle.conversationMeta[conversationId]
        if (curMeta != null) bundle.conversationMeta + (conversationId to curMeta.copy(egressFenced = true))
        else bundle.conversationMeta
    } else {
        bundle.conversationMeta
    }
    // Audit R7-L02 / R8-L02: centralize idempotent two-way exchange nudge on ANY durable transition
    // to SENT_TO_RELAY (including offline retries!) whenever an incoming message exists in this chat!
    val updatedChat = updatedConvos.firstOrNull { it.id == conversationId }
    val wasAlreadySent = baseMessage.delivery == BetaDeliveryStatus.SENT_TO_RELAY ||
        baseMessage.delivery == BetaDeliveryStatus.DELIVERED_TO_DEVICE
    val triggerNudge = !wasAlreadySent &&
        delivery == BetaDeliveryStatus.SENT_TO_RELAY &&
        updatedChat?.messages?.any { !it.fromMe } == true &&
        !bundle.appState.wordsSaved
    commitBundle(
        bundle.copy(
            conversationMeta = nextMetaMap,
            outboxDrafts = bundle.outboxDrafts + (conversationId to updatedDrafts),
            appState = bundle.appState.copy(
                conversations = updatedConvos,
                twoWayExchangesCompleted = if (triggerNudge) bundle.appState.twoWayExchangesCompleted + 1 else bundle.appState.twoWayExchangesCompleted,
                showProgressiveRecoveryNudge = if (triggerNudge) true else bundle.appState.showProgressiveRecoveryNudge,
            ),
        ),
    )
}

internal fun AndroidHaydnBetaController.updateDraftStatusOnly(
    conversationId: String,
    sequence: Long,
    delivery: BetaDeliveryStatus,
    msgIdHex: String?,
    fenceReason: String? = null,
) {
    val shouldFence = fenceReason != null || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED
    if (shouldFence) liveFencedConversations.add(conversationId)
    val draftStatus = when (delivery) {
        BetaDeliveryStatus.SENT_TO_RELAY -> "uploaded"
        BetaDeliveryStatus.QUARANTINED_REVOKED -> "quarantined"
        else -> if (msgIdHex != null) "prepared" else "queued"
    }
    val updatedDrafts = bundle.outboxDrafts[conversationId].orEmpty().map { d ->
        when {
            d.sequence == sequence -> d.copy(
                status = draftStatus,
                coppiceMessageIdHex = msgIdHex ?: d.coppiceMessageIdHex,
                quarantineReason = if (shouldFence) (fenceReason ?: d.quarantineReason) else d.quarantineReason,
            )
            shouldFence && (d.status == "queued" || d.status == "prepared") -> d.copy(
                status = "quarantined",
                quarantineReason = fenceReason ?: "Authorization revoked",
            )
            else -> d
        }
    }
    val nextMetaMap = if (shouldFence) {
        val curMeta = bundle.conversationMeta[conversationId]
        if (curMeta != null) bundle.conversationMeta + (conversationId to curMeta.copy(egressFenced = true))
        else bundle.conversationMeta
    } else {
        bundle.conversationMeta
    }
    val nextConvos = if (shouldFence) {
        bundle.appState.conversations.map { chat ->
            if (chat.id == conversationId) {
                chat.copy(
                    trustStatus = BetaTrustStatus.KEY_CHANGED,
                    messages = chat.messages.map { m ->
                        if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                            m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                        } else m
                    },
                )
            } else chat
        }
    } else {
        bundle.appState.conversations
    }
    val next = bundle.copy(
        conversationMeta = nextMetaMap,
        outboxDrafts = bundle.outboxDrafts + (conversationId to updatedDrafts),
        appState = bundle.appState.copy(conversations = nextConvos),
    )
    val sent = updatedDrafts.firstOrNull { it.sequence == sequence && delivery == BetaDeliveryStatus.SENT_TO_RELAY }
    val account = bundle.conversationMeta[conversationId]?.peerAccountIdHex
    // Here, so that every way of sending also counts for the group message this may be a copy of.
    commitBundle(if (sent == null || account == null) next else next.withCopySent(Base64.decode(sent.eventBytesB64, Base64.NO_WRAP), account))
}

internal fun AndroidHaydnBetaController.applyReactionLocally(
    conversationId: String,
    targetEventIdHex: String,
    actorAccountId: String,
    emoji: String?,
) {
    val updatedConvos = bundle.appState.conversations.map { chat ->
        if (chat.id != conversationId) chat
        else chat.copy(
            messages = chat.messages.map { m ->
                if (m.eventIdHex != targetEventIdHex) m
                else {
                    val next = m.reactions.toMutableMap()
                    if (emoji == null) next.remove(actorAccountId) else next[actorAccountId] = emoji
                    m.copy(reactions = next)
                }
            },
        )
    }
    commitBundle(bundle.copy(appState = bundle.appState.copy(conversations = updatedConvos)))
}

