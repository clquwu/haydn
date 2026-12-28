package chat.haydn.shared

import android.content.Context
import android.os.Build
import android.os.SystemClock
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
 * Checks projected aggregate bytes INCLUDING [candidateDraftB64Len].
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
    require(totalActiveOutboxBytes() + candidateDraftB64Len <= ANDROID_MAX_OUTBOX_BYTES) {
        HaydnErrorCopy.FULL_QUEUE
    }
    return meta
}

/**
 * Audit R8-H02: retire contiguous resolved (`uploaded`/`abandoned`) draft prefixes during normal reconciliation
 * AND proactively before rejecting new sends for capacity!
 * Uses threshold 32 (strictly below [ANDROID_MAX_DRAFTS_PER_CHAT]!) or [forceIfAny] when near capacity,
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
    val retirableThrough = updatedDrafts.retirableThrough(mNow.retiredThroughSequence, forceIfAny) ?: return

    // Once the SDK forgot them, only the saved state can say that they were sent.
    saveOutcomes()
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

/**
 * Up to which one the drafts, in their order, are done with, so the SDK can forget them. Never past one that still waits.
 * Null while they are too few for the work, unless [forceIfAny].
 */
internal fun List<PersistedOutboxDraft>.retirableThrough(retired: Long, forceIfAny: Boolean): Long? {
    val done = takeWhile { it.status == "uploaded" || it.status == "abandoned" }
    val enough = forceIfAny || done.size >= ANDROID_OUTBOX_RETIRE_THRESHOLD || done.sumOf { it.eventBytesB64.length } >= 512 * 1024
    return done.lastOrNull()?.sequence?.takeIf { enough && it > retired }
}

/** What waits in a stopped chat doesn't count, see [withoutStoppedText]. */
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
    typing.sent(conversationId)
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
    val quoted = bundle.quotedMessage(conversationId, (event.kind as? EventKind.Text)?.replyToHex, hydratedOlderMessages)
    val initialDelivery = if (updatedMeta.enrollmentComplete && bundle.appState.relayConnected) {
        BetaDeliveryStatus.SENDING
    } else {
        BetaDeliveryStatus.QUEUED_OFFLINE
    }
    val queuedMsg = localPreviewMessage(seq, initialDelivery, quoted?.summary()?.take(80)).copy(replyExpiresAtMs = quoted?.expiresAtMs)
    val expectedAccountIdHex = bundle.appState.meAccountIdHex
    saveThenDeliver(event.eventIdHex, { persistDraftAndMessage(conversationId, draft, queuedMsg, updatedMeta, alongside) }) {
        suspend fun transmit() = transmitAdmittedDraftLocked(
            conversationId = conversationId,
            seq = seq,
            queuedMsg = queuedMsg,
            expectedAccountIdHex = expectedAccountIdHex,
        )
        if (asyncTransmit) controllerScope.launch { urgentTx { runCatching { transmit() } } } else transmit()
    }
}

/**
 * Only [save] decides whether a message counts as sent. What fails later is made up for by the next sync, and saying
 * that it failed would make the user send it twice.
 */
internal suspend fun saveThenDeliver(eventIdHex: String, save: () -> Unit, deliver: suspend () -> Unit) {
    try {
        save()
    } catch (uncertain: UncertainWitnessCommitException) {
        throw UncertainAdmissionException(
            eventIdHex = eventIdHex,
            message = "Checking whether this phone saved your message…",
            cause = uncertain,
        )
    }
    runCatching { deliver() }
}

internal suspend fun AndroidHaydnBetaController.transmitAdmittedDraftLocked(
    conversationId: String,
    seq: Long,
    queuedMsg: BetaMessage,
    expectedAccountIdHex: String,
) {
    if (bundle.appState.meAccountIdHex != expectedAccountIdHex) return
    if (bundle.outboxDrafts[conversationId].orEmpty().none { it.isWaiting }) return
    val currentMeta = bundle.conversationMeta[conversationId] ?: return
    if (!currentMeta.enrollmentComplete) return

    // Gate actual cryptographic send/upload strictly on statement freshness (Audit H-01, R2-C02)
    if (!areAccountsChecked(currentMeta)) {
        // Safely queued offline; will reconcile once statements refresh
        val waiting = bundle.withWaitingShown(conversationId)
        if (waiting != bundle) commitBundle(waiting)
        return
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

    val anySent = sendWaiting(conversationId)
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

/**
 * Sends what waits in a chat, oldest first, or [only] one. True if something was sent. The caller has just checked both accounts.
 * A long queue takes several turns: [onMore] gets what the next one has to pass as [after]. Without it, the next sync goes on.
 */
internal suspend fun AndroidHaydnBetaController.sendWaiting(
    conversationId: String,
    only: Long? = null,
    after: Long? = null,
    /** False if [saveOutcomes] follows later. Any other save includes them too. */
    saveNow: Boolean = true,
    onMore: (Long) -> Unit = {},
): Boolean {
    var anySent = false
    val waiting = bundle.outboxDrafts[conversationId].orEmpty().filter { it.isWaiting && (only == null || it.sequence == only) }
    val goOnAfter = waiting.sendInOrder(after) { saved ->
        val meta = bundle.conversationMeta[conversationId]
        val draft = bundle.outboxDrafts[conversationId]?.firstOrNull { it.sequence == saved.sequence && it.isWaiting }
        if (meta == null || draft == null || isConversationFenced(conversationId)) return@sendInOrder false
        val tried = transmitImmutableDraft(meta, draft)
        val reason = if (tried.delivery == BetaDeliveryStatus.QUARANTINED_REVOKED) "Authorization rejected while sending" else null
        val message = bundle.appState.conversations.firstOrNull { it.id == conversationId }?.messages?.firstOrNull { it.eventIdHex == draft.eventIdHex }
        if (message != null) {
            updateDraftAndMessageOutcome(conversationId, draft.sequence, message, tried.delivery, tried.messageIdHex, reason, savedLater = true)
        } else {
            updateDraftStatusOnly(conversationId, draft.sequence, tried.delivery, tried.messageIdHex, reason, savedLater = true)
        }
        if (tried.delivery == BetaDeliveryStatus.SENT_TO_RELAY) anySent = true
        holdUps.holds(draft.eventIdHex, waits = tried.isNotEncrypted)
    }
    if (only == null) {
        val shown = bundle.withWaitingShown(conversationId)
        if (shown != bundle) commitBundle(shown)
    }
    if (saveNow) saveOutcomes()
    goOnAfter?.let(onMore)
    return anySent
}

/** What came of trying to send one event. */
internal class SendTry(val delivery: BetaDeliveryStatus, val messageIdHex: String?) {
    /** What is sent now would arrive before it. Once it is encrypted, the SDK keeps the order. */
    val isNotEncrypted get() = delivery == BetaDeliveryStatus.QUEUED_OFFLINE && messageIdHex == null
}

/** One that never works, whatever the reason, must not hold up a chat for good. */
internal class HoldUps(private val mostTries: Int = 10) {
    private val tries = HashMap<String, Int>()
    val size get() = tries.size

    fun holds(eventIdHex: String, waits: Boolean): Boolean {
        if (!waits) tries -= eventIdHex
        return waits && tries.merge(eventIdHex, 1, Int::plus)!! <= mostTries
    }

    /** A message can also disappear or be archived while it waits. */
    fun keepOnly(waiting: () -> Set<String>) {
        if (tries.isNotEmpty()) tries.keys.retainAll(waiting())
    }

    fun clear() = tries.clear()
}

/** Whatever else the user does has to wait for one turn. */
private const val SENT_PER_TURN = 10

/** [send] says whether the ones behind it have to wait. If only the turn is over, this returns what the next one goes on [after]. */
internal suspend fun List<PersistedOutboxDraft>.sendInOrder(after: Long? = null, send: suspend (PersistedOutboxDraft) -> Boolean): Long? {
    val left = sortedBy { it.sequence }.filter { after == null || it.sequence > after }
    for (draft in left.take(SENT_PER_TURN)) if (send(draft)) return null
    return if (left.size > SENT_PER_TURN) left[SENT_PER_TURN - 1].sequence else null
}

/** A message that has to wait says so, instead of seeming to be on its way. */
internal fun PersistedBetaBundle.withWaitingShown(conversationId: String): PersistedBetaBundle {
    val waiting = outboxDrafts[conversationId].orEmpty().filter { it.isWaiting }.mapTo(HashSet()) { it.eventIdHex }
    fun isShownAsSending(message: BetaMessage) = message.delivery == BetaDeliveryStatus.SENDING && message.eventIdHex in waiting
    if (appState.conversations.none { it.id == conversationId && it.messages.any(::isShownAsSending) }) return this
    return copy(appState = appState.copy(conversations = appState.conversations.map { chat ->
        if (chat.id != conversationId) chat
        else chat.copy(messages = chat.messages.map { if (isShownAsSending(it)) it.copy(delivery = BetaDeliveryStatus.QUEUED_OFFLINE) else it })
    }))
}

/** These are worth nothing once a long queue is through, and their order doesn't matter. */
internal val HaydnEvent.isForConnecting: Boolean
    get() = when (val k = kind) {
        is EventKind.CallOffer, is EventKind.CallAnswer, is EventKind.CallIce, is EventKind.CallEnd -> true
        is EventKind.FileOffer, is EventKind.FileAnswer -> true
        is EventKind.GroupSync -> k.action == "call" || k.action == "call_join"
        else -> false
    }

internal suspend fun AndroidHaydnBetaController.enqueueAndTransmitControlEvent(
    meta: ConversationCryptoMeta,
    event: HaydnEvent,
    /** Otherwise it waits for [reconcileOutboxDrafts]. */
    now: Boolean = true,
    /** See [sendWaiting]. */
    saveNow: Boolean = true,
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
        sendWaiting(freshMeta.groupIdHex, only = seq.takeIf { event.isForConnecting }, saveNow = saveNow)
        val delivery = when (bundle.outboxDrafts[freshMeta.groupIdHex]?.firstOrNull { it.sequence == seq }?.status) {
            "uploaded" -> BetaDeliveryStatus.SENT_TO_RELAY
            "quarantined" -> BetaDeliveryStatus.QUARANTINED_REVOKED
            "abandoned" -> BetaDeliveryStatus.FAILED
            else -> BetaDeliveryStatus.QUEUED_OFFLINE
        }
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
 * contiguous resolved prefix! Returns `true` ONLY when freshness succeeded and fence remains clear: then new messages may
 * be fetched, also while a server doesn't take ours yet.
 */
internal suspend fun AndroidHaydnBetaController.reconcileOutboxDrafts(
    meta: ConversationCryptoMeta,
    after: Long? = null,
    onMore: (Long) -> Unit = {},
): Boolean {
    if (isConversationFenced(meta.groupIdHex)) return false
    val drafts = bundle.outboxDrafts[meta.groupIdHex].orEmpty()
    if (drafts.isEmpty()) return true

    // Fail closed if statement freshness cannot be established
    if (!areAccountsChecked(meta)) return false

    if (isConversationFenced(meta.groupIdHex)) return false
    sendWaiting(meta.groupIdHex, after = after, onMore = onMore)
    // Audit R8-H02: retire contiguous resolved prefix during normal reconciliation (propagating errors!)
    retireResolvedPrefixIfNeeded(meta.groupIdHex, forceIfAny = false)
    // Fetching also sends what still waits, so it must not run over anything that is quarantined.
    val isQuarantined = bundle.outboxDrafts[meta.groupIdHex].orEmpty().any { it.status == "quarantined" }
    return !isQuarantined && !isConversationFenced(meta.groupIdHex)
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
    val ownerSession = ownerSessionFor(meta)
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
): SendTry {
    fun failed(code: String) =
        if (code == "unauthorized" || code == "conflict") SendTry(BetaDeliveryStatus.QUARANTINED_REVOKED, draft.coppiceMessageIdHex)
        else SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, draft.coppiceMessageIdHex)
    if (isConversationFenced(meta.groupIdHex)) {
        return SendTry(BetaDeliveryStatus.QUARANTINED_REVOKED, draft.coppiceMessageIdHex)
    }
    // The chat may be archived on the disk already.
    if (stateStore.needsReload) return SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, draft.coppiceMessageIdHex)
    val myStmt = bundle.myLatestStatementJson ?: return SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, null)
    val peerStmt = bundle.peerStatementsJson[meta.peerAccountIdHex]
        ?: return SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, null)
    if (meta.myOfferHex.isEmpty() || meta.peerOfferHex.isEmpty()) {
        return SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, null)
    }

    val exactEventBytes = Base64.decode(draft.eventBytesB64, Base64.DEFAULT)
    var observedApplied = false
    return try {
        val relay = relayClient()
        // Audit M-05: pre-fetch Owner RPC session OUTSIDE CoppiceEndpoint so transport callbacks NEVER reenter FFI!
        val ownerSession = ownerSessionFor(meta)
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

        val eventHex = exactEventBytes.toHexLower()
        val sendCmd = JSONObject()
            .put("op", "send")
            .put("sequence", draft.sequence)
            .put("bytes", eventHex)
            .put("authorization", auth)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val reply = withEndpoint(meta, epCfg, epKs, deliveryTransport) { ep ->
            // Audit M-02 / R3-M02 / R4-H03 / R5-H09: reconcile & verify EXACT post-observe pins BEFORE send!
            observedApplied = reconcileEndpointAccountPins(ep, meta, myStmt, peerStmt)

            // All of them first, because sending one message also sends every other one that is encrypted already.
            var stopped = false
            for (copy in bundle.copiesToStop(meta.groupIdHex)) {
                val takenBack = takeBack(ep, copy.sequence)
                if (copy.sequence == draft.sequence) stopped = takenBack
            }
            if (stopped) return@withEndpoint null

            // Audit H-03 / Neon M-04 / R7-H07: query `send_operation` WITHOUT swallowing errors!
            // Only treat explicit `operation == null` as absent; propagate any state/conflict/storage error
            // so unreadable or mismatched operations fail closed instead of silently calling `send` again.
            val existingRes = decodeOk(
                ep.call(
                    JSONObject()
                        .put("op", "send_operation")
                        .put("sequence", draft.sequence)
                        .put("bytes", eventHex)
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
        // Never sent, and never will be.
        if (reply == null) return SendTry(BetaDeliveryStatus.FAILED, null)
        val op = reply.getJSONObject("operation")
        val msgId = if (op.isNull("message_id")) null else op.optString("message_id", "").ifEmpty { null }
        val pending = op.optBoolean("upload_pending", true)
        // So far a chat over Quilibrium only left it on this phone. It is tried again like any other that isn't sent.
        if (!pending && meta.isOnQuilibrium() && wakesPeer(meta, exactEventBytes)) runCatching { quilibrium.alert(meta.groupIdHex) }
        val sent = !pending && (!meta.isOnQuilibrium() || sendOverQuilibrium(meta))
        val status = if (sent) BetaDeliveryStatus.SENT_TO_RELAY else BetaDeliveryStatus.QUEUED_OFFLINE
        if (sent) wakePeer(meta, exactEventBytes)
        SendTry(status, msgId)
    } catch (cf: CoppiceFailure) {
        logSendFailure(draft.sequence, cf)
        failed(cf.code)
    } catch (ce: CoppiceCommandError) {
        logSendFailure(draft.sequence, ce)
        failed(ce.code)
    } catch (t: Throwable) {
        logSendFailure(draft.sequence, t)
        SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, draft.coppiceMessageIdHex)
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

/** Works offline. False if a server has the message already. */
internal fun AndroidHaydnBetaController.takeBack(ep: CoppiceEndpoint, sequence: Long): Boolean {
    fun call(op: String) = decodeOk(ep.call(JSONObject().put("op", op).put("sequence", sequence).toString().toByteArray(Charsets.UTF_8)))
    if (call("send_operation").isNull("operation")) return true
    return try {
        call("cancel_prepared_send")
        true
    } catch (e: CoppiceFailure) {
        if (e.code != "conflict") throw e
        false
    } catch (e: CoppiceCommandError) {
        if (e.code != "conflict") throw e
        false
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

private const val SKIP_MISSING = "skip_missing"

/**
 * Reads one page of a chat's messages. The SDK keeps 256 messages that wait for earlier ones. If the earlier ones are
 * lost, that queue stays full and nothing can be read any more. Then it gives up on them and reads again.
 */
internal fun <T> readMailboxPage(endpoint: (String) -> T): T {
    val poll = "poll_delivery"
    return try {
        endpoint(poll)
    } catch (e: Exception) {
        if (((e as? CoppiceFailure)?.code ?: (e as? CoppiceCommandError)?.code) != "limit") throw e
        endpoint(SKIP_MISSING)
        endpoint(poll)
    }
}

/**
 * Goes on with what the SDK put off, because it does only so much at once. Otherwise a message that needs something else
 * first would wait for the next one in this chat. If that fails, the message only comes later.
 */
internal fun <T> finishWork(report: T, isUnfinished: (T) -> Boolean, endpoint: (String) -> T) {
    var last = report
    repeat(4) {
        if (!isUnfinished(last)) return
        last = try { endpoint("retry") } catch (e: Exception) { if (e.isPinProblem()) throw e else return }
    }
}

private fun Throwable.isPinProblem(): Boolean =
    ((this as? CoppiceFailure)?.code ?: (this as? CoppiceCommandError)?.code) in setOf("unauthorized", "conflict")

/**
 * After [first], the messages of a chat's first server, asks the other server for the missing ones before they are given
 * up. [again] gives them up at the first one, because the other server [forgotIt]: it doesn't know the chat any more.
 * One that doesn't answer may still have them, so they are looked for again later.
 */
internal fun <T> readOther(first: T, other: () -> T, again: () -> T, forgotIt: () -> Boolean): T = try {
    other()
} catch (e: Exception) {
    if (e.isPinProblem()) throw e
    if (forgotIt()) again() else first
}

/** Whether messages came for which more than 256 earlier ones from the same person are missing. */
internal fun JSONObject.waitsForLostMessages(): Boolean = says("budget_limited")

/** Whether the SDK's report has an event of this [kind]. */
private fun JSONObject.says(kind: String): Boolean {
    val events = optJSONArray("events") ?: return false
    return (0 until events.length()).any { events.optJSONObject(it)?.optString("kind") == kind }
}

/** The SDK gives at most 32 messages or 2 MiB at once, and none is larger than 1 MiB. */
internal fun isFullPage(sizes: List<Int>): Boolean = sizes.size >= 32 || sizes.sum() > 1024 * 1024

/** True when everything on the server was read. */
internal suspend fun AndroidHaydnBetaController.pollConversationMessages(meta: ConversationCryptoMeta): Boolean {
    if (isConversationFenced(meta.groupIdHex)) return true // Audit H-04 / R4-H01: never invoke delivery transport while fenced!
    val myStmt = bundle.myLatestStatementJson ?: return false
    val peerStmt = bundle.peerStatementsJson[meta.peerAccountIdHex] ?: return false
    val relay = relayClient()
    // Audit M-05: pre-fetch Owner RPC session OUTSIDE CoppiceEndpoint!
    val ownerSession = ownerSessionFor(meta)
    val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
    val epKs = keyStoreFor(epNs)
    var shouldClearPending = false
    var allRead = false
    var hasGap = meta.groupIdHex in bundle.chatsWithGap
    /** Of the servers that didn't answer, whether they don't know the chat any more. */
    val without = mutableListOf<Boolean>()
    /** With [others], every other server has been read, so what is missing now is lost. */
    fun readFrom(server: String?, isLast: Boolean, others: Boolean): JSONObject {
        var atServer = false
        val epCfg = existingEndpointConfig(meta, epNs, server)
        val transport = makeEndpointTransport(meta, relay, allowEgress = true, ownerSession, onNoInbox = { without += it }) { atServer }
        return withEndpoint(meta, epCfg, epKs, transport) { ep ->
            // Audit R5-H09: verify & reconcile exact endpoint account pins BEFORE poll_delivery!
            if (reconcileEndpointAccountPins(ep, meta, myStmt, peerStmt)) shouldClearPending = true
            val endpoint = { op: String -> decodeOk(ep.call(JSONObject().put("op", op).toString().toByteArray())) }
            fun readAll(): Boolean {
                val report = readMailboxPage(endpoint)
                if (report.waitsForLostMessages()) hasGap = true
                finishWork(report, { it.says("work_remaining") }, endpoint)
                return !report.optBoolean("mailbox_more") && report.optInt("unavailable") == 0
            }
            allRead = readAll()
            var everyoneAnswered = true
            if (meta.readsQuilibrium() && serverMayHaveMore(meta)) {
                atServer = true
                try {
                    allRead = readAll() && allRead
                } catch (e: CoppiceFailure) {
                    if (!isLast || e.code == "unauthorized" || e.code == "conflict") throw e
                    everyoneAnswered = false
                    // Once it is back, it says whether it has anything.
                    allRead = allRead && serverOutages.isSilent(OhttpRoutingPolicy.normalizeOrigin(server ?: meta.originOperatorUrl))
                } finally {
                    atServer = false
                }
            }
            if (allRead && everyoneAnswered && others && hasGap) {
                endpoint(SKIP_MISSING)
                hasGap = false
            }
            decodeOk(
                ep.call(
                    JSONObject().put("op", "messages").put("after", meta.messageCursor).put("limit", 32)
                        .toString().toByteArray(),
                ),
            )
        }
    }
    val inboxes = inboxServers(meta)
    val page = try {
        try {
            val other = inboxes.getOrNull(1)?.takeUnless { isGivenUp(it.trim().trimEnd('/')) }
            val page = readFrom(inboxes.firstOrNull(), isLast = inboxes.size < 2, others = other == null)
            if (other == null || !hasGap || !allRead) page else readOther(
                page, { readFrom(other, isLast = true, others = true) }, { readFrom(inboxes[0], isLast = false, others = true) },
            ) { without.lastOrNull() == true }
        } catch (e: Exception) {
            if (inboxes.size < 2 || without.isEmpty() || e.isPinProblem()) throw e
            val page = runCatching { readFrom(inboxes[1], isLast = true, others = without.last() || isGivenUp(inboxes[0].trim().trimEnd('/'))) }
            when {
                without == listOf(true, true) -> refusedChats += meta.groupIdHex
                without == listOf(false, true) || (without == listOf(true) && page.isSuccess) -> chatsLostByServer += meta.groupIdHex
            }
            page.getOrThrow()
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
        // Saved, because the SDK only says it once.
        if (hasGap != (meta.groupIdHex in bundle.chatsWithGap)) runCatching {
            val known = bundle.chatsWithGap.filterTo(mutableSetOf()) { it in bundle.conversationMeta }
            commitBundle(bundle.copy(chatsWithGap = if (hasGap) known + meta.groupIdHex else known - meta.groupIdHex))
        }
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
    var quietGroups: List<String>? = null
    val newUnnotifiedMsgKeys = mutableListOf<String>()
    var reactions = bundle.reactionIndex[convo.id].orEmpty()
    var decryptedPeerMessage = false
    val newExpiringRows = mutableMapOf<String, Long>()
    var timed = convo
    /** Why reading stopped halfway. Everything after [readTo] is read again next time. */
    var stoppedBy: Throwable? = null
    var readTo = liveMeta.messageCursor
    val nowMs = PlatformCrypto.nowEpochMillis()

    var peerName = convo.title
    var newNameAtMs: Long? = null
    var newPicture: ByteArray? = null
    var servers = liveMeta
    var ringing: RingingCall? = null
    val changes = mutableListOf<MessageChange>()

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
        if (convo.groupOnly && decoded.kind !is EventKind.GroupSync && decoded.kind !is EventKind.Profile &&
            decoded.kind !is EventKind.ChatServers && decoded.kind !is EventKind.MutedGroups
        ) continue

        val safeTs = messageTime(decoded.createdAtMs, nowMs)
        val msgCursor = m.optLong("cursor", 0L).takeIf { it > 0L }
        val isHidden = decoded.eventIdHex in liveMeta.hiddenEventIds

        if (kotlin.math.abs(nowMs - decoded.createdAtMs) < 60_000L) {
            directFiles.tries.heard(convo.id)
            typing.heard(convo.id, SystemClock.elapsedRealtime())
        }
        when (val k = decoded.kind) {
            is EventKind.FileOffer -> onFileOffer(convo.id, k, decoded.createdAtMs)
            is EventKind.FileAnswer -> directFiles.answered(convo.id, k.transferIdHex, k.sdp)
            is EventKind.Text -> {
                val quoted = mutableMsgs.quoted(k.replyToHex) ?: bundle.quotedMessage(convo.id, k.replyToHex, hydratedOlderMessages, nowMs)
                mutableMsgs.add(
                    BetaMessage(
                        eventIdHex = decoded.eventIdHex,
                        coppiceMessageIdHex = m.optString("id", ""),
                        coppiceCursor = msgCursor,
                        fromMe = false,
                        senderName = peerName,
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
                reactions = reactions.withReaction(
                    target = k.targetIdHex,
                    actor = meta.peerAccountIdHex,
                    emoji = k.emoji,
                    before = (mutableMsgs.firstOrNull { it.eventIdHex == k.targetIdHex }
                        ?: hydratedOlderMessages[convo.id]?.firstOrNull { it.eventIdHex == k.targetIdHex })?.reactions,
                )
            }
            is EventKind.VoiceNote -> {
                mutableMsgs.add(
                    BetaMessage(
                        eventIdHex = decoded.eventIdHex,
                        coppiceMessageIdHex = m.optString("id", ""),
                        coppiceCursor = msgCursor,
                        fromMe = false,
                        senderName = peerName,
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
            is EventKind.ViewOnce -> {
                mutableMsgs.add(
                    BetaMessage(
                        eventIdHex = decoded.eventIdHex, coppiceMessageIdHex = m.optString("id", ""), coppiceCursor = msgCursor, fromMe = false,
                        senderName = peerName, createdAtMs = safeTs, timeLabel = formatTime(safeTs), hiddenLocally = isHidden, expiresAtMs = expiresAt,
                    ).asOnceFrom(k.photo),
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
                        senderName = peerName,
                        text = k.caption,
                        fileName = safeAttachmentName(k.displayName),
                        fileMimeType = k.mimeType,
                        fileSizeLabel = sizeLabel(k.sizeBytes),
                        isSmallPhoto = k.hasNoPreview(),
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
                val rings = RingingCall(k.callIdHex, convo.id, missedCallNotice(decoded.eventIdHex, k.video, safeTs))
                val before = dealtWith(k.callIdHex)
                val incoming = if (before != null || !decoded.isCurrentCall(nowMs)) null else {
                    synchronized(callSm) {
                        callSm.onIncomingOffer(
                            callIdHex = k.callIdHex,
                            conversationId = convo.id,
                            peerName = peerName,
                            video = k.video,
                            peerRequestsRelayOnly = k.relayOnly,
                            localHideIp = bundle.appState.callsHideIp,
                            sdp = k.sdp,
                        )?.also { _activeCall.value = it }
                    }
                }
                // Otherwise too late, or on another call.
                if (incoming != null || before == true) ringing = ifRinging(rings) else if (!isTurnedAway(meta.peerAccountIdHex, safeTs)) addNotice(rings.notice)
            }
            is EventKind.CallAnswer -> {
                // Audit R2-M10 / Neon L-02 / R7-M18: enforce peer's RELAY_ONLY requirement & fail closed without TURN!
                if (synchronized(callSm) { callSm.state.conversationId } != convo.id) continue
                val nextCall = synchronized(callSm) {
                    callSm.onRemoteAnswerConnecting(k.callIdHex, peerRequestsRelayOnly = k.relayOnly, video = k.video)
                        .also { _activeCall.value = it }
                }
                // Turns the camera and microphone off and tells the other phone, once this chat has been read.
                if (nextCall.phase == CallPhase.ENDED) controllerScope.launch { endActiveCall(nextCall.endReason ?: "hangup", nextCall.callIdHex) }
                if (nextCall.phase == CallPhase.CONNECTING) {
                    runCatching {
                        check(k.sdp.startsWith("v=")) { "no connection details" }
                        webRtcEngine.applyRemoteAnswerSdp(k.callIdHex, meta.peerAccountIdHex, k.sdp)
                    }.onFailure { controllerScope.launch { endActiveCall("connection failed", k.callIdHex) } }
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
                    (ringing ?: bundle.ringing)?.takeIf { it.callIdHex == k.callIdHex }
                        ?.takeIf { !isTurnedAway(meta.peerAccountIdHex, it.notice.createdAtMs) }?.let { addNotice(it.notice) }
                }
            }
            is EventKind.DisappearingTimer -> {
                timed = timed.withTimer(decoded) { mutableMsgs.add(timerNotice(decoded.eventIdHex, peerName, k.seconds, minOf(safeTs, nowMs))) }
            }
            is EventKind.Unknown -> if (decoded.important) addNotice(updateNeededNotice(decoded.eventIdHex, peerName, safeTs))
            is EventKind.ChatServers -> servers = servers.withServersFrom(k, testBuild, ::mayContact).withQuilibriumFrom(k, nowMs)
            is EventKind.ReadReceipt -> if (bundle.appState.readReceiptsEnabled) {
                timed = timed.withReadByPeer(k.upToIdHex, safeTs, mutableMsgs, hydratedOlderMessages[convo.id].orEmpty())
            }
            is EventKind.Typing -> onTyping(convo.id, decoded.createdAtMs, nowMs, liveMeta.isOnQuilibrium())
            is EventKind.MutedGroups -> quietGroups = k.groups
            is EventKind.Edit -> changes += MessageChange(k.targetIdHex, atMs = decoded.createdAtMs, text = k.body)
            is EventKind.Delete -> changes += MessageChange(k.targetIdHex, atMs = decoded.createdAtMs)
            is EventKind.Opened -> changes += MessageChange(k.targetIdHex, mine = true, atMs = decoded.createdAtMs, opened = true)
            is EventKind.Profile -> {
                k.pictureBytes()?.let { newPicture = it }
                DisplayNamePolicy.clean(k.displayName)?.takeIf { it != peerName }?.let { name ->
                    if (!convo.groupOnly && peerName != NEW_CONTACT) mutableMsgs.add(newNameNotice(peerName, name, safeTs, formatTime(safeTs)))
                    peerName = name
                    newNameAtMs = safeTs
                }
            }
            is EventKind.GroupSync -> {
                if (liveMeta.hasSavedForGroup(msgCursor)) continue
                try {
                    skipUnlessUnsaved {
                        handleIncomingGroupSync(
                            senderAccountIdHex = meta.peerAccountIdHex,
                            senderDisplayName = peerName,
                            syncEvent = k,
                            createdAtMs = safeTs,
                            alongside = { it.withGroupReadTo(meta.groupIdHex, msgCursor) },
                        )
                    }
                } catch (e: Throwable) {
                    stoppedBy = e
                }
                val held = bundle.heldGroups.firstOrNull { k.action == GROUP_CREATE && it.groupIdHex == k.groupId && it.ownerAccountIdHex == meta.peerAccountIdHex }
                if (held != null && stoppedBy == null) {
                    addNotice(
                        BetaMessage(
                            eventIdHex = decoded.eventIdHex, fromMe = false, senderName = null,
                            text = "$peerName added you to the group “${held.title}”. It appears here once you write in one of their other groups or archive one.",
                            createdAtMs = safeTs, timeLabel = formatTime(safeTs), isNotice = true,
                        ),
                    )
                }
            }
            else -> Unit
        }
        if (stoppedBy != null) break
    }
    val updatedMeta = liveMeta.copy(messageCursor = if (stoppedBy == null) nextCursor else readTo, groupReadTo = 0L)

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
            readByPeerUpToMs = timed.readByPeerUpToMs,
            readByPeerAtMs = timed.readByPeerAtMs,
            offeredServer = servers.offeredServers.firstOrNull { server -> !mayContact(server) }.orEmpty(),
        )
    }
    val hasConfirmedOutgoing = mutableMsgs.any {
        it.fromMe && (it.delivery == BetaDeliveryStatus.SENT_TO_RELAY || it.delivery == BetaDeliveryStatus.DELIVERED_TO_DEVICE)
    }
    if (receivedUserMessage) typing.end(convo.id)
    val triggerNudge = receivedUserMessage && hasConfirmedOutgoing && !bundle.appState.wordsSaved
    // Audit Neon R12-L02: if owner decrypted any authentic peer message, joiner is confirmed active!
    val finalUpdatedMeta = if (updatedMeta.isOwner && decryptedPeerMessage && !updatedMeta.joinerFinalizedAcked) {
        updatedMeta.copy(joinerFinalizedAcked = true, pendingFinalizedNotifyJson = "")
    } else {
        updatedMeta
    }
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (meta.groupIdHex to finalUpdatedMeta.withServersOf(servers)),
            reactionIndex = if (reactions.isEmpty()) bundle.reactionIndex else bundle.reactionIndex + (convo.id to reactions),
            expiringRows = if (newExpiringRows.isEmpty()) bundle.expiringRows
            else bundle.expiringRows + (convo.id to bundle.expiringRows[convo.id].orEmpty() + newExpiringRows),
            quietGroups = quietGroups?.let { bundle.quietGroups + (meta.peerAccountIdHex to it) } ?: bundle.quietGroups,
            unnotifiedIncomingKeys = if (convo.muted) bundle.unnotifiedIncomingKeys
            else (bundle.unnotifiedIncomingKeys + newUnnotifiedMsgKeys).distinct(),
            appState = bundle.appState.copy(
                conversations = updatedConvos,
                twoWayExchangesCompleted = if (triggerNudge) bundle.appState.twoWayExchangesCompleted + 1 else bundle.appState.twoWayExchangesCompleted,
                showProgressiveRecoveryNudge = if (triggerNudge) true else bundle.appState.showProgressiveRecoveryNudge,
            ),
        ).let {
            val at = newNameAtMs ?: return@let it
            it.withNameInGroups(meta.peerAccountIdHex, peerName) { before, now -> newNameNotice(before, now, at, formatTime(at)) }
        }.let { if (ringing == null) it else settled(it).copy(ringing = ringing) }.let(::settled)
            .let { if (receivedUserMessage && foregroundThreadConversationId == convo.id) it.withReceiptDue(convo.id) else it }
            .let { changes.fold(it) { b, change -> b.withWaitingChange(convo.id, change) }.withChangesMade(convo.id) },
    )
    // After the messages. Without room for it, the picture from before stays.
    newPicture?.let { picture -> runCatching { changePicture(meta.peerAccountIdHex, picture) { commitBundle(bundle.withPicture(meta.peerAccountIdHex, it)) } } }
    runCatching { settleChanges() }
    noteQuilibriumWord(liveMeta, servers)
    stoppedBy?.let { throw it }
    if (convo.id in bundle.chatsToTellRead) tellReadSoon(convo.id)
    return allRead && !isFullPage((0 until msgs.length()).map { msgs.getJSONObject(it).optString("bytes").length / 2 })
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
 * Writing everything after each message of a long queue takes longer than sending them. One that was sent can wait a
 * little: the SDK knows it too, and after a crash says so instead of sending it again.
 */
internal class LateSaves(private val longestMs: Long = 2_000L) {
    private var sinceMs: Long? = null
    val isDue: Boolean get() = sinceMs != null

    fun mayWait(nowMs: Long): Boolean = nowMs - (sinceMs ?: nowMs.also { sinceMs = it }) < longestMs
    fun saved() { sinceMs = null }
}

internal fun AndroidHaydnBetaController.keepOutcome(next: PersistedBetaBundle, savedLater: Boolean) {
    if (next == bundle) return
    if (!savedLater || !lateSaves.mayWait(SystemClock.elapsedRealtime())) return commitBundle(next)
    bundle = next
    publishUiState(next)
}

/** Saves what [keepOutcome] left for later. */
internal fun AndroidHaydnBetaController.saveOutcomes() {
    if (lateSaves.isDue) commitBundle(bundle)
}

/**
 * What came of sending one message, in one step with stopping the chat if [fenceReason] says so. Most tries without a
 * connection change nothing, and then nothing is written.
 */
internal fun AndroidHaydnBetaController.updateDraftAndMessageOutcome(
    conversationId: String,
    sequence: Long,
    baseMessage: BetaMessage,
    delivery: BetaDeliveryStatus,
    msgIdHex: String?,
    fenceReason: String? = null,
    /** If it was sent. Then [saveOutcomes] has to follow. */
    savedLater: Boolean = false,
) {
    if (fenceReason != null || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED) liveFencedConversations.add(conversationId)
    val next = bundle.withDraftOutcome(conversationId, sequence, delivery, msgIdHex, fenceReason)
        .withMessageOutcome(conversationId, baseMessage, delivery, msgIdHex, PlatformCrypto.nowEpochMillis())
    keepOutcome(next, savedLater && delivery == BetaDeliveryStatus.SENT_TO_RELAY)
}

/** The same for what has no message of its own in this chat. */
internal fun AndroidHaydnBetaController.updateDraftStatusOnly(
    conversationId: String,
    sequence: Long,
    delivery: BetaDeliveryStatus,
    msgIdHex: String?,
    fenceReason: String? = null,
    savedLater: Boolean = false,
) {
    if (fenceReason != null || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED) liveFencedConversations.add(conversationId)
    val next = bundle.withDraftOutcome(conversationId, sequence, delivery, msgIdHex, fenceReason)
    val sent = next.outboxDrafts[conversationId].orEmpty().firstOrNull { it.sequence == sequence && delivery == BetaDeliveryStatus.SENT_TO_RELAY }
    val account = next.conversationMeta[conversationId]?.peerAccountIdHex
    // Here, so that every way of sending also counts for the group message this may be a copy of.
    val counted = if (sent == null || account == null) next else next.withCopySent(Base64.decode(sent.eventBytesB64, Base64.NO_WRAP), account)
    keepOutcome(counted, savedLater && delivery == BetaDeliveryStatus.SENT_TO_RELAY)
}

/** The outbox after a try to send [sequence]. When the chat has to stop, so does everything else that waits in it. */
internal fun PersistedBetaBundle.withDraftOutcome(
    conversationId: String,
    sequence: Long,
    delivery: BetaDeliveryStatus,
    msgIdHex: String?,
    fenceReason: String?,
): PersistedBetaBundle {
    val shouldFence = fenceReason != null || delivery == BetaDeliveryStatus.QUARANTINED_REVOKED
    val draftStatus = when (delivery) {
        BetaDeliveryStatus.SENT_TO_RELAY -> "uploaded"
        BetaDeliveryStatus.QUARANTINED_REVOKED -> "quarantined"
        // It was stopped before any server had it.
        BetaDeliveryStatus.FAILED -> "abandoned"
        else -> if (msgIdHex != null) "prepared" else "queued"
    }
    val updatedDrafts = outboxDrafts[conversationId].orEmpty().map { d ->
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
    val next = copy(outboxDrafts = outboxDrafts + (conversationId to updatedDrafts))
    if (!shouldFence) return next
    val meta = conversationMeta[conversationId]
    return next.copy(
        conversationMeta = if (meta == null) conversationMeta else conversationMeta + (conversationId to meta.copy(egressFenced = true)),
        appState = appState.copy(
            conversations = appState.conversations.map { chat ->
                if (chat.id != conversationId) chat
                else chat.copy(
                    trustStatus = BetaTrustStatus.KEY_CHANGED,
                    messages = chat.messages.map { m ->
                        if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                            m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                        } else m
                    },
                )
            },
        ),
    )
}

internal fun PersistedBetaBundle.withMessageOutcome(
    conversationId: String,
    baseMessage: BetaMessage,
    delivery: BetaDeliveryStatus,
    msgIdHex: String?,
    nowMs: Long,
): PersistedBetaBundle {
    val nextMessage = baseMessage.copy(coppiceMessageIdHex = msgIdHex ?: baseMessage.coppiceMessageIdHex, delivery = delivery)
    val updatedConvos = appState.conversations.map { chat ->
        if (chat.id != conversationId) return@map chat
        val idx = chat.messages.indexOfFirst { it.eventIdHex == baseMessage.eventIdHex }
        when {
            idx >= 0 -> chat.copy(messages = chat.messages.toMutableList().also { it[idx] = nextMessage })
            nextMessage.isExpired(nowMs) -> chat // It disappeared while waiting to be sent. Do not bring it back.
            else -> chat.copy(messages = chat.messages + nextMessage)
        }
    }
    // The first message that gets through to somebody who wrote too.
    val wasAlreadySent = baseMessage.delivery == BetaDeliveryStatus.SENT_TO_RELAY || baseMessage.delivery == BetaDeliveryStatus.DELIVERED_TO_DEVICE
    val triggerNudge = !wasAlreadySent && delivery == BetaDeliveryStatus.SENT_TO_RELAY && !appState.wordsSaved &&
        updatedConvos.firstOrNull { it.id == conversationId }?.messages?.any { !it.fromMe } == true
    return copy(
        appState = appState.copy(
            conversations = updatedConvos,
            twoWayExchangesCompleted = appState.twoWayExchangesCompleted + if (triggerNudge) 1 else 0,
            showProgressiveRecoveryNudge = triggerNudge || appState.showProgressiveRecoveryNudge,
        ),
    )
}

/** Somebody has [conversationId] on the screen. */
internal fun PersistedBetaBundle.withChatRead(conversationId: String) = copy(
    unnotifiedIncomingKeys = unnotifiedIncomingKeys.filterNot { it.startsWith("msg|$conversationId|") },
    appState = appState.copy(
        conversations = appState.conversations.map { if (it.id == conversationId) it.copy(unreadCount = 0, unreadIds = emptyList(), markedUnread = false) else it },
    ),
)
