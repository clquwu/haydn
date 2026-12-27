package chat.haydn.shared

import kotlinx.coroutines.CancellationException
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

internal fun AndroidHaydnBetaController.bindOwnerAnchor(
    groupIdHex: String,
    ownerPublicKeyHex: String,
    scopeBytes: ByteArray,
    expiresSecs: Long,
): JSONObject {
    val stmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
    return withAccount { acct ->
        val cmd = JSONObject()
            .put("op", "bind_owner")
            .put("statement", JSONObject(stmtJson))
            .put("group", groupIdHex)
            .put("owner_public_key", ownerPublicKeyHex)
            .put("scope", scopeBytes.toHexLower())
            .put("expires", expiresSecs)
            .toString()
            .toByteArray(Charsets.UTF_8)
        decodeOk(acct.call(cmd)).getJSONObject("binding")
    }
}

internal fun AndroidHaydnBetaController.verifyOwnerAnchor(
    accountIdHex: String,
    statementJson: String,
    groupIdHex: String,
    ownerPublicKeyHex: String,
    scopeBytes: ByteArray,
    bindingObj: JSONObject,
) {
    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    val cmd = JSONObject()
        .put("op", "verify_owner")
        .put(
            "context",
            JSONObject()
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", deploymentHex)
                .put("account", accountIdHex)
                .put("statement", JSONObject(statementJson)),
        )
        .put("group", groupIdHex)
        .put("owner_public_key", ownerPublicKeyHex)
        .put("scope", scopeBytes.toHexLower())
        .put("binding", bindingObj)
        .put("now", nowSecs)
        .toString()
        .toByteArray(Charsets.UTF_8)
    decodeOk(CoppiceIdentity.call(cmd))
}

internal fun AndroidHaydnBetaController.bindBootstrapRequest(
    groupIdHex: String,
    ownerPublicKeyHex: String,
    requestHex: String,
    scopeBytes: ByteArray,
    expiresSecs: Long,
): JSONObject {
    val stmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
    return withAccount { acct ->
        val cmd = JSONObject()
            .put("op", "bind_bootstrap")
            .put("statement", JSONObject(stmtJson))
            .put("group", groupIdHex)
            .put("owner_public_key", ownerPublicKeyHex)
            .put("request", requestHex)
            .put("scope", scopeBytes.toHexLower())
            .put("expires", expiresSecs)
            .toString()
            .toByteArray(Charsets.UTF_8)
        decodeOk(acct.call(cmd)).getJSONObject("binding")
    }
}

/** Verify peer's `BootstrapDeviceBinding` and return `(verifiedRecipientHex, verifiedApprovalIdHex)` (Audit C-02). */
internal fun AndroidHaydnBetaController.verifyBootstrapRequest(
    accountIdHex: String,
    statementJson: String,
    groupIdHex: String,
    ownerPublicKeyHex: String,
    requestHex: String,
    scopeBytes: ByteArray,
    bindingObj: JSONObject,
): Pair<String, String> {
    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    val cmd = JSONObject()
        .put("op", "verify_bootstrap")
        .put(
            "context",
            JSONObject()
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", deploymentHex)
                .put("account", accountIdHex)
                .put("statement", JSONObject(statementJson)),
        )
        .put("group", groupIdHex)
        .put("owner_public_key", ownerPublicKeyHex)
        .put("request", requestHex)
        .put("scope", scopeBytes.toHexLower())
        .put("binding", bindingObj)
        .put("now", nowSecs)
        .toString()
        .toByteArray(Charsets.UTF_8)
    val ok = decodeOk(CoppiceIdentity.call(cmd))
    return ok.getString("recipient") to ok.getString("approval_id")
}

/**
 * Audit Neon H-01 / Codex H-11: sign an async transferable `DeviceDocument` envelope
 * (valid across offline windows up to `expiresSecs`, unlike ±300s HTTP `RequestProof`!).
 */
internal fun AndroidHaydnBetaController.signAsyncDeviceDocument(
    groupHex: String,
    scopeLabel: String,
    transcriptBytes: ByteArray,
    expiresSecs: Long,
): JSONObject {
    val stmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
    val stmtObj = JSONObject(stmtJson)
    val stmtRev = stmtObj.getLong("revision")
    val nonceHex = PlatformCrypto.randomBytes(32).toHexLower()
    val scopeHex = PlatformCrypto.sha256(scopeLabel.toByteArray(Charsets.UTF_8)).toHexLower()
    val digestInput = transcriptBytes + "|$expiresSecs|$nonceHex".toByteArray(Charsets.UTF_8)
    val digestHex = PlatformCrypto.sha256(digestInput).toHexLower()
    val docObj = JSONObject()
        .put("group", groupHex)
        .put("scope", scopeHex)
        .put("revision", 1)
        .put("digest", digestHex)
    val sigHex = withAccount { acct ->
        decodeOk(
            acct.call(
                JSONObject()
                    .put("op", "sign_device_document")
                    .put("statement", stmtObj)
                    .put("document", docObj)
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            ),
        ).getString("signature")
    }
    return JSONObject()
        .put("kind", "device_doc_v1")
        .put("device", bundle.appState.meDeviceIdHex)
        .put("statement_revision", stmtRev)
        .put("expires", expiresSecs)
        .put("nonce", nonceHex)
        .put("signature", sigHex)
}

/**
 * Audit Neon H-01 / Codex H-11 / R5-M09: verify a peer's async `DeviceDocument` envelope, confirming:
 * 1. Expiry is in `(nowSecs, nowSecs + maxLifetimeSecs]`.
 * 2. Signing `device` is STILL authorized in `peerLatestStmtJson` (revoked devices fail closed!).
 * 3. Signature verifies via `CoppiceIdentity.verify_device_document` against the peer's statement
 *    at `statement_revision`.
 * Returns `(verifiedNonceHex, verifiedExpiresSecs)` for expiry-tracked replay tracking!
 */
internal suspend fun AndroidHaydnBetaController.verifyPeerAsyncDeviceDocument(
    peerAccountIdHex: String,
    peerLatestStmtJson: String,
    docEnvObj: JSONObject,
    groupHex: String,
    scopeLabel: String,
    transcriptBytes: ByteArray,
    maxLifetimeSecs: Long,
    treatExpiredAsMalformed: Boolean = false,
): Pair<String, Long> {
    val kind = docEnvObj.optString("kind")
    if (kind != "device_doc_v1") {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Unexpected async proof kind")
        throw IllegalArgumentException("Unexpected async proof kind")
    }
    val deviceHex = try {
        docEnvObj.getString("device").lowercase()
    } catch (e: org.json.JSONException) {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Missing device in async proof", e)
        throw e
    }
    val stmtRev = try {
        docEnvObj.getLong("statement_revision")
    } catch (e: org.json.JSONException) {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Missing statement_revision in async proof", e)
        throw e
    }
    val expiresSecs = try {
        docEnvObj.getLong("expires")
    } catch (e: org.json.JSONException) {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Missing expires in async proof", e)
        throw e
    }
    val nonceHex = try {
        docEnvObj.getString("nonce").lowercase()
    } catch (e: org.json.JSONException) {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Missing nonce in async proof", e)
        throw e
    }
    val sigHex = try {
        docEnvObj.getString("signature").lowercase()
    } catch (e: org.json.JSONException) {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Missing signature in async proof", e)
        throw e
    }
    if (!Regex("^[0-9a-f]{64}$").matches(deviceHex) || !Regex("^[0-9a-f]{64}$").matches(nonceHex) || stmtRev < 1L) {
        if (treatExpiredAsMalformed) throw MalformedMailboxFrameException("Malformed device/nonce/revision in async proof")
        throw IllegalArgumentException("Malformed device/nonce/revision in async proof")
    }

    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    if (expiresSecs <= nowSecs || expiresSecs > nowSecs + maxLifetimeSecs + 300L) {
        if (treatExpiredAsMalformed) {
            throw MalformedMailboxFrameException("Async device document expired or outside allowed lifetime window")
        }
        throw IllegalArgumentException("Async device document expired or outside allowed lifetime window")
    }

    // Confirm signing device is STILL authorized in peer's LATEST verified AccountStatement!
    val latestInfo = verifyStatementJsonAndMeta(peerAccountIdHex, peerLatestStmtJson, previousJson = null)
    require(deviceHex in latestInfo.deviceIds) {
        "Signing device is not currently authorized in peer's latest AccountStatement"
    }
    check(stmtRev <= latestInfo.revision) {
        "Async proof references future statement revision ($stmtRev > ${latestInfo.revision})"
    }

    val signingStmtJson = if (stmtRev == latestInfo.revision) {
        peerLatestStmtJson
    } else {
        val relay = relayClientForPeer(peerAccountIdHex)
        val chain = relay.fetchAccountStatementsFromChecked(
            peerAccountIdHex,
            stmtRev,
            statementVerifier(),
            requireAllOperators = (relay.operatorUrls.size >= 2),
            allowOutage = true,
        ).getOrThrow()
        var prev: String? = null
        var matchedAtRev: String? = null
        var latestChainDigest = ""
        var latestChainRev = 0L
        for (s in chain) {
            val metaInfo = verifyStatementJsonAndMeta(peerAccountIdHex, s, previousJson = prev)
            if (metaInfo.revision == stmtRev) matchedAtRev = s
            latestChainRev = metaInfo.revision
            latestChainDigest = metaInfo.digestHex
            prev = s
        }
        require(matchedAtRev != null && latestChainRev == latestInfo.revision && latestChainDigest == latestInfo.digestHex) {
            "Could not verify historical signing statement chain for revision $stmtRev"
        }
        matchedAtRev
    }
    requireDeviceSignature(peerAccountIdHex, signingStmtJson, docEnvObj, groupHex, scopeLabel, transcriptBytes)
    return nonceHex to expiresSecs
}

/** Throws unless a device in [statementJson] of [accountIdHex] signed this. Says nothing about whether it still may, or whether the document has ended. */
internal fun AndroidHaydnBetaController.requireDeviceSignature(
    accountIdHex: String,
    statementJson: String,
    document: JSONObject,
    groupHex: String,
    scopeLabel: String,
    transcriptBytes: ByteArray,
) {
    val expiresSecs = document.getLong("expires")
    val nonceHex = document.getString("nonce").lowercase()
    val scopeHex = PlatformCrypto.sha256(scopeLabel.toByteArray(Charsets.UTF_8)).toHexLower()
    val digestInput = transcriptBytes + "|$expiresSecs|$nonceHex".toByteArray(Charsets.UTF_8)
    val digestHex = PlatformCrypto.sha256(digestInput).toHexLower()
    val docObj = JSONObject()
        .put("group", groupHex)
        .put("scope", scopeHex)
        .put("revision", 1)
        .put("digest", digestHex)
    val cmd = JSONObject()
        .put("op", "verify_device_document")
        .put(
            "context",
            JSONObject()
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", deploymentHex)
                .put("account", accountIdHex)
                .put("statement", JSONObject(statementJson)),
        )
        .put("document", docObj)
        .put("device", document.getString("device").lowercase())
        .put("signature", document.getString("signature").lowercase())
        .toString()
        .toByteArray(Charsets.UTF_8)
    decodeOk(CoppiceIdentity.call(cmd))
}

private fun AndroidHaydnBetaController.resolveMailboxChannelAndCap(
    logicalChannelId: String,
): Pair<String, String?> {
    val rest = logicalChannelId.removePrefix("enroll-")
    if (rest != logicalChannelId) {
        when {
            rest.endsWith("-to-owner") -> {
                val gid = rest.removeSuffix("-to-owner")
                val meta = bundle.conversationMeta[gid]
                if (meta != null && meta.toOwnerMailboxChannel.isNotEmpty() && meta.toOwnerMailboxCap.isNotEmpty()) {
                    return meta.toOwnerMailboxChannel to meta.toOwnerMailboxCap
                }
            }
            rest.endsWith("-to-joiner") -> {
                val gid = rest.removeSuffix("-to-joiner")
                val meta = bundle.conversationMeta[gid]
                if (meta != null && meta.toJoinerMailboxChannel.isNotEmpty() && meta.toJoinerMailboxCap.isNotEmpty()) {
                    return meta.toJoinerMailboxChannel to meta.toJoinerMailboxCap
                }
            }
        }
    }
    return logicalChannelId to null
}

internal suspend fun AndroidHaydnBetaController.postSignedMailbox(
    channelId: String,
    payloadObj: JSONObject,
    strictOperatorUrl: String? = null,
    replaceKey: String? = payloadObj.optString("step").takeIf { step ->
        step.isNotBlank() &&
            step.length <= 64 &&
            step.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' || c == '.' }
    },
) {
    bringSetupRecords(channelId, payloadObj.optString("step"))
    val (wireChannel, capToken) = resolveMailboxChannelAndCap(channelId)
    val b64 = Base64.encodeToString(payloadObj.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val reqJson = JSONObject().put("payload_b64", b64)
    // Audit Codex R14-H03: include validated stage `replace_key` so periodic renewals coalesce
    // atomically on the relay without ever exhausting the 64-row channel cap!
    if (!replaceKey.isNullOrBlank()) {
        reqJson.put("replace_key", replaceKey)
    }
    val bodyBytes = reqJson.toString().toByteArray(Charsets.UTF_8)
    relayClient().postMailbox(
        wireChannel,
        bodyBytes,
        proofSigner("POST", "/v1/mailbox/$wireChannel", bodyBytes),
        strictOperatorUrl = strictOperatorUrl?.ifEmpty { null },
        mailboxCapTokenHex = capToken,
    )
}

internal suspend fun AndroidHaydnBetaController.pollSignedMailbox(
    channelId: String,
    afterSeq: Long,
    strictOperatorUrl: String? = null,
): List<MailboxMessage> {
    val (wireChannel, capToken) = resolveMailboxChannelAndCap(channelId)
    val target = "/v1/mailbox/$wireChannel?after=$afterSeq"
    return relayClient().pollMailbox(
        wireChannel,
        afterSeq,
        proofSigner("GET", target),
        strictOperatorUrl = strictOperatorUrl?.ifEmpty { null },
        mailboxCapTokenHex = capToken,
    )
}

/**
 * Audit M-05 / R4-M07 / R4-H13: pre-fetch (and reuse while unexpired!) a short-lived group-scoped
 * Owner RPC session token strictly on the conversation's origin operator OUTSIDE any
 * `CoppiceEndpoint`/`CoppiceOwner` FFI callback so native transport callbacks NEVER reenter `CoppiceAccount`!
 */
internal suspend fun AndroidHaydnBetaController.preFetchOwnerSession(
    groupIdHex: String,
    strictOperatorUrl: String?,
    forceRefresh: Boolean = false,
): Pair<String, String>? {
    val pinnedOp = strictOperatorUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
    val cacheKey = "$groupIdHex|${pinnedOp.orEmpty()}"
    val nowMs = PlatformCrypto.nowEpochMillis()
    if (!forceRefresh) {
        val cached = cachedOwnerSessions[cacheKey]
        if (cached != null && cached.third > nowMs + 15_000L) {
            return cached.first to cached.second
        }
    }
    return runCatching {
        val (tok, base) = relayClient().createOwnerRpcSession(
            groupIdHex = groupIdHex,
            proofForOp = proofSigner("POST", "/v1/owner/$groupIdHex/session"),
            strictOperatorUrl = pinnedOp,
        )
        // Relay TTL is 60s; cache safely for 45s
        cachedOwnerSessions[cacheKey] = Triple(tok, base, nowMs + 45_000L)
        tok to base
    }.getOrNull()
}

internal data class InviteDecisionBindContext(
    val token: String,
    val offerSha256: String,
    val introReceiptHex: String,
)

internal data class PendingOwnerDecisionMeta(
    val key: String,
    val isHandleFlow: Boolean,
    val inviteToken: String,
    val handleReqId: Long,
    val helloWasReadable: Boolean = false,
)

/** Audit R5-H06: atomically write & fsync `owner.ns` mapping file using tmp + fsync + Os.rename + dir fsync! */
internal fun AndroidHaydnBetaController.writeOwnerNamespaceAtomically(groupIdHex: String, ownerNs: String) {
    val dir = CoppiceStorage.directory(appContext, "haydn.owner.$groupIdHex")
    dir.mkdirs()
    val target = File(dir, "owner.ns")
    val tmp = File(dir, "owner.ns.tmp.${PlatformCrypto.randomBytes(6).toHexLower()}")
    try {
        java.io.FileOutputStream(tmp).use { fos ->
            fos.write(ownerNs.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        android.system.Os.rename(tmp.absolutePath, target.absolutePath)
        val dfd = android.system.Os.open(dir.absolutePath, android.system.OsConstants.O_RDONLY, 0)
        try {
            android.system.Os.fsync(dfd)
        } finally {
            android.system.Os.close(dfd)
        }
    } catch (t: Throwable) {
        tmp.delete()
        throw t
    }
}

internal sealed class DecisionReplayResult {
    data class Published(val groupIdHex: String) : DecisionReplayResult()
    data class TerminalFailed(val reason: String) : DecisionReplayResult()
}

/**
 * Audit Codex R12-H03: renew `owner_anchor_binding` inside a decision payload whenever it is expired or within
 * 48 hours of expiry (or forced on periodic refresh), so delayed replays and >7-day offline joiners NEVER
 * encounter an expired 7-day anchor!
 */
internal fun AndroidHaydnBetaController.refreshDecisionPayloadAnchorIfNeeded(
    payloadJson: String,
    groupIdHex: String,
    ownerPublicKeyHex: String,
    decisionScopeHex: String,
    forceRefresh: Boolean = false,
): String {
    if (ownerPublicKeyHex.isBlank() || decisionScopeHex.isBlank()) return payloadJson
    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    val obj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return payloadJson
    val existingExp = obj.optJSONObject("owner_anchor_binding")?.optLong("expires", 0L) ?: 0L
    if (!forceRefresh && existingExp > nowSecs + 2L * 86_400L) return payloadJson
    val freshAnchor = bindOwnerAnchor(
        groupIdHex = groupIdHex,
        ownerPublicKeyHex = ownerPublicKeyHex,
        scopeBytes = decisionScopeHex.hexToBytes(),
        expiresSecs = nowSecs + 7L * 86_400L,
    )
    obj.put("owner_anchor_binding", freshAnchor)
    return obj.toString()
}

/** Audit R5-H06 / Neon R6-M01 / R7-M03 / R7-M06 / R8-M04 / Codex R12-H03: idempotently replay a persisted PendingOwnerDecision,
 * refreshing any expired/near-expiry `owner_anchor_binding` BEFORE posting, distinguishing confirmed 200 OK from
 * terminal expired/missing/conflict (404/410/409), quarantining any pending drafts/bubbles on terminal failure,
 * and returning typed [DecisionReplayResult]! */
internal suspend fun AndroidHaydnBetaController.replayPendingOwnerDecision(pending: PendingOwnerDecision): DecisionReplayResult {
    val strictOp = pending.originOperatorUrl.ifEmpty { null }
    val metaForDecision = bundle.conversationMeta[pending.groupIdHex]
    val nowSecsReplay = PlatformCrypto.nowEpochMillis() / 1000L
    // Audit Codex R15-M03: persist a stable legacy creation baseline BEFORE replay and enforce the
    // 30-day absolute deadline on BOTH anchor regeneration AND renewal-capable decision submissions!
    val createdBaseline = metaForDecision?.acceptanceDecisionCreatedSecs?.takeIf { it > 0L }
        ?: metaForDecision?.lastDecisionRefreshSecs?.takeIf { it > 0L }
        ?: nowSecsReplay
    if (metaForDecision != null && metaForDecision.acceptanceDecisionCreatedSecs == 0L) {
        commitBundle(
            bundle.copy(
                conversationMeta = bundle.conversationMeta + (
                    pending.groupIdHex to metaForDecision.copy(acceptanceDecisionCreatedSecs = createdBaseline)
                    ),
            ),
        )
    }
    if ((nowSecsReplay - createdBaseline) >= 30L * 86_400L) {
        val expiredNote = "This request expired after 30 days. Ask your contact for a new invite."
        val nextMetaMap = if (bundle.conversationMeta.containsKey(pending.groupIdHex)) {
            liveFencedConversations.add(pending.groupIdHex)
            bundle.conversationMeta + (
                pending.groupIdHex to bundle.conversationMeta[pending.groupIdHex]!!.copy(
                    egressFenced = true,
                    acceptanceDecisionPayloadJson = "",
                )
                )
        } else bundle.conversationMeta
        val nextOutbox = if (bundle.outboxDrafts.containsKey(pending.groupIdHex)) {
            bundle.outboxDrafts + (
                pending.groupIdHex to bundle.outboxDrafts[pending.groupIdHex].orEmpty().map { d ->
                    if (d.status == "queued" || d.status == "prepared") {
                        d.copy(status = "quarantined", quarantineReason = expiredNote)
                    } else d
                }
                )
        } else bundle.outboxDrafts
        val nextConvos = bundle.appState.conversations.map { c ->
            if (c.id == pending.groupIdHex) {
                c.copy(
                    isReadOnlyArchive = true,
                    archiveDividerNote = expiredNote,
                    messages = c.messages.map { m ->
                        if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                            m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                        } else m
                    },
                )
            } else c
        }
        commitBundle(
            bundle.copy(
                conversationMeta = nextMetaMap,
                outboxDrafts = nextOutbox,
                pendingOwnerDecisions = bundle.pendingOwnerDecisions - pending.key,
                appState = bundle.appState.copy(
                    conversations = nextConvos,
                    lastError = expiredNote,
                ),
            ),
        )
        return DecisionReplayResult.TerminalFailed(expiredNote)
    }
    val freshPayloadJson = refreshDecisionPayloadAnchorIfNeeded(
        payloadJson = pending.decisionPayloadJson,
        groupIdHex = pending.groupIdHex,
        ownerPublicKeyHex = pending.ownerPublicKeyHex.ifEmpty {
            metaForDecision?.ownerPublicKeyHex.orEmpty()
        },
        decisionScopeHex = pending.decisionScopeHex.ifEmpty {
            metaForDecision?.acceptanceDecisionScopeHex.orEmpty()
        },
        forceRefresh = false,
    )
    var terminalFailureNote: String? = null
    if (pending.isHandleFlow) {
        val target = "/v1/handles/requests/${pending.handleReqId}/decision"
        val bodyBytes = JSONObject()
            .put("accept", true)
            .put("block_sender", false)
            .put("decision_payload", freshPayloadJson)
            .toString()
            .toByteArray(Charsets.UTF_8)
        try {
            relayClient().decideHandleRequest(
                pending.handleReqId,
                bodyBytes,
                proofSigner("POST", target, bodyBytes),
                strictOperatorUrl = strictOp,
            )
        } catch (io: IOException) {
            val msg = io.message.orEmpty()
            when {
                msg.contains("HTTP 404") || msg.contains("HTTP 410") ->
                    terminalFailureNote = "This username request expired before your reply arrived. Ask them to send another request."
                msg.contains("HTTP 409") ->
                    terminalFailureNote = "Someone already answered this username request differently."
                else -> throw io
            }
        }
        val nextMetaMap = if (terminalFailureNote != null && bundle.conversationMeta.containsKey(pending.groupIdHex)) {
            liveFencedConversations.add(pending.groupIdHex)
            bundle.conversationMeta + (pending.groupIdHex to bundle.conversationMeta[pending.groupIdHex]!!.copy(egressFenced = true))
        } else bundle.conversationMeta
        val nextOutbox = if (terminalFailureNote != null && bundle.outboxDrafts.containsKey(pending.groupIdHex)) {
            bundle.outboxDrafts + (
                pending.groupIdHex to bundle.outboxDrafts[pending.groupIdHex].orEmpty().map { d ->
                    if (d.status == "queued" || d.status == "prepared") {
                        d.copy(status = "quarantined", quarantineReason = terminalFailureNote)
                    } else d
                }
            )
        } else bundle.outboxDrafts
        val nextConvos = if (terminalFailureNote != null) {
            bundle.appState.conversations.map { c ->
                if (c.id == pending.groupIdHex) {
                    c.copy(
                        isReadOnlyArchive = true,
                        archiveDividerNote = terminalFailureNote,
                        messages = c.messages.map { m ->
                            if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                                m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                            } else m
                        },
                    )
                } else c
            }
        } else bundle.appState.conversations
        commitBundle(
            bundle.copy(
                conversationMeta = nextMetaMap,
                outboxDrafts = nextOutbox,
                pendingOwnerDecisions = bundle.pendingOwnerDecisions - pending.key,
                appState = bundle.appState.copy(
                    conversations = nextConvos,
                    pendingHandleRequests = bundle.appState.pendingHandleRequests.filterNot {
                        it.id == pending.handleReqId && it.originOperatorUrl == pending.originOperatorUrl
                    },
                    lastError = terminalFailureNote ?: bundle.appState.lastError,
                ),
            ),
        )
    } else {
        val target = "/v1/invites/${pending.inviteToken}/decision"
        val bodyBytes = JSONObject()
            .put("accept", true)
            .put("decision_payload", freshPayloadJson)
            .toString()
            .toByteArray(Charsets.UTF_8)
        try {
            relayClient().decideInvite(
                pending.inviteToken,
                bodyBytes,
                proofSigner("POST", target, bodyBytes),
                strictOperatorUrl = strictOp,
            )
        } catch (io: IOException) {
            val msg = io.message.orEmpty()
            when {
                msg.contains("HTTP 404") || msg.contains("HTTP 410") ->
                    terminalFailureNote = "The invite expired before your reply arrived. Share a new invite."
                msg.contains("HTTP 409") ->
                    terminalFailureNote = "Someone already answered this invite differently."
                else -> throw io
            }
        }
        val verified = bundle.verifiedIntroductions[pending.inviteToken]
        val pubMeta = bundle.publishedInviteOffers[pending.inviteToken]
        val slot = verified?.offerSlot ?: pubMeta?.slot
        val offerId = verified?.offerIdHex?.ifEmpty { null } ?: pubMeta?.offerIdHex
        val retireEntry = if (slot != null && !offerId.isNullOrEmpty()) {
            PendingIntroSlotRetirement(
                slot = slot,
                offerIdHex = offerId,
                receiptHex = verified?.receiptHex,
                sdkOfferExpiresSecs = maxOf(verified?.sdkOfferExpiresSecs ?: 0L, pubMeta?.sdkOfferExpiresSecs ?: 0L),
                expiresAtMs = pubMeta?.expiresAtMs ?: 0L,
            )
        } else null
        val retiredOk = retireEntry != null &&
            retireAndAcknowledgeIntroductionSlot(retireEntry.slot, retireEntry.offerIdHex, retireEntry.receiptHex)
        val nextRetirements = if (retireEntry != null && !retiredOk) {
            (bundle.pendingSlotRetirements + retireEntry).distinctBy { it.slot to it.offerIdHex }
        } else {
            bundle.pendingSlotRetirements
        }
        val nextMetaMap = if (terminalFailureNote != null && bundle.conversationMeta.containsKey(pending.groupIdHex)) {
            liveFencedConversations.add(pending.groupIdHex)
            bundle.conversationMeta + (pending.groupIdHex to bundle.conversationMeta[pending.groupIdHex]!!.copy(egressFenced = true))
        } else bundle.conversationMeta
        val nextOutbox = if (terminalFailureNote != null && bundle.outboxDrafts.containsKey(pending.groupIdHex)) {
            bundle.outboxDrafts + (
                pending.groupIdHex to bundle.outboxDrafts[pending.groupIdHex].orEmpty().map { d ->
                    if (d.status == "queued" || d.status == "prepared") {
                        d.copy(status = "quarantined", quarantineReason = terminalFailureNote)
                    } else d
                }
            )
        } else bundle.outboxDrafts
        val nextConvos = if (terminalFailureNote != null) {
            bundle.appState.conversations.map { c ->
                if (c.id == pending.groupIdHex) {
                    c.copy(
                        isReadOnlyArchive = true,
                        archiveDividerNote = terminalFailureNote,
                        messages = c.messages.map { m ->
                            if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                                m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                            } else m
                        },
                    )
                } else c
            }
        } else bundle.appState.conversations
        val clearActiveInvite = bundle.appState.activeInviteCode == pending.inviteToken
        commitBundle(
            bundle.copy(
                conversationMeta = nextMetaMap,
                outboxDrafts = nextOutbox,
                pendingOwnerDecisions = bundle.pendingOwnerDecisions - pending.key,
                verifiedIntroductions = bundle.verifiedIntroductions - pending.inviteToken,
                publishedInviteOffers = bundle.publishedInviteOffers - pending.inviteToken,
                pendingSlotRetirements = nextRetirements,
                appState = bundle.appState.copy(
                    conversations = nextConvos,
                    activeInviteCode = if (clearActiveInvite) null else bundle.appState.activeInviteCode,
                    activeInviteLink = if (clearActiveInvite) null else bundle.appState.activeInviteLink,
                    pendingRequests = bundle.appState.pendingRequests.filterNot { it.token == pending.inviteToken },
                    lastError = terminalFailureNote ?: bundle.appState.lastError,
                ),
            ),
        )
    }
    return if (terminalFailureNote != null) {
        DecisionReplayResult.TerminalFailed(terminalFailureNote)
    } else {
        DecisionReplayResult.Published(pending.groupIdHex)
    }
}

internal suspend fun AndroidHaydnBetaController.createDirectDmAsOwner(
    peerAccount: String,
    peerDisplayName: String,
    introText: String,
    originOperatorUrl: String,
    setup: SetupOffer?,
    allowInheritVerified: Boolean,
    decisionBindContext: InviteDecisionBindContext?,
    handleRequestId: String?,
    pendingDecisionMeta: PendingOwnerDecisionMeta,
    publishDecision: suspend (decisionPayload: String) -> Unit,
    onCommitted: (PersistedBetaBundle) -> PersistedBetaBundle,
): String {
    val app = bundle.appState
    val relay = relayClientForChat(originOperatorUrl)
    val myStmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
    // Audit H-02: if peer is already pinned locally, advance monotonically instead of overwriting statelessly!
    val peerStmtJson = if (bundle.peerStatementsJson.containsKey(peerAccount)) {
        refreshPeerStatementsStrict(peerAccount)
        requireNotNull(bundle.peerStatementsJson[peerAccount])
    } else {
        when (
            val fetched = relay.fetchLatestAccountStatementChecked(
                peerAccount,
                statementVerifier(),
                requireAllOperators = (relay.operatorUrls.size >= 2),
                allowOutage = true,
            )
        ) {
            is StatementFetchResult.Found -> {
                verifyStatementJsonAndMeta(peerAccount, fetched.statementJson, null)
                fetched.statementJson
            }
            else -> error("Could not verify $peerDisplayName's signed account statement from relay.")
        }
    }

    val resolvedOriginOp = originOperatorUrl.trim().trimEnd('/').ifEmpty {
        relay.operatorUrls.firstOrNull()?.trim()?.trimEnd('/').orEmpty()
    }
    val strictOp = resolvedOriginOp.ifEmpty { null }
    val serverId = serverIdForOperator(resolvedOriginOp)

    // Audit R7-M04: persist PendingGroupRegistration BEFORE calling relay.registerDeliveryGroup so an
    // interrupted registration reuses the exact same CoppiceOwner group instead of leaking relay group quota!
    val existingReg = bundle.pendingGroupRegistrations[pendingDecisionMeta.key]
    val ownerNs: String
    val ownerMode: JSONObject
    if (existingReg != null) {
        ownerNs = existingReg.ownerNamespace
        ownerMode = JSONObject().put("kind", "existing")
    } else {
        val tempSeed = PlatformCrypto.randomBytes(8).toHexLower()
        ownerNs = "haydn.owner.$tempSeed"
        ownerMode = JSONObject().put("kind", "create")
    }
    val ownerFile = File(CoppiceStorage.directory(appContext, ownerNs), "owner.sqlite")
    val ownerKs = CoppiceKeyStore(appContext, ownerNs)
    val ownerCfg = JSONObject()
        .put("version", 1)
        .put("path", ownerFile.absolutePath)
        .put("namespace", ownerNs)
        .put("approval_mode", "journal")
        .put("mode", ownerMode)
        .toString()
        .toByteArray(Charsets.UTF_8)

    lateinit var groupIdHex: String
    CoppiceOwner.open(ownerCfg, ownerKs, strictOwnerPolicy(null)).use { owner ->
        val status = decodeOk(owner.call("""{"op":"status"}""".toByteArray()))
        val groupSetup = decodeOk(owner.call("""{"op":"group_setup"}""".toByteArray()))
        groupIdHex = status.getString("group")
        val ownerPubKeyHex = status.getString("owner_public_key")
        val ownerContactHex = status.getString("owner_contact")
        val bootstrapHex = groupSetup.getString("bootstrap")
        val deliveryBytes = groupSetup.getString("delivery").hexToBytes()

        val regIntent = existingReg ?: PendingGroupRegistration(
            key = pendingDecisionMeta.key,
            groupIdHex = groupIdHex,
            ownerNamespace = ownerNs,
            ownerPublicKeyHex = ownerPubKeyHex,
            ownerContactHex = ownerContactHex,
            bootstrapHex = bootstrapHex,
            deliveryBytesB64 = Base64.encodeToString(deliveryBytes, Base64.NO_WRAP),
            originOperatorUrl = resolvedOriginOp,
            peerAccount = peerAccount,
            registeredOnRelay = false,
            createdAtMs = PlatformCrypto.nowEpochMillis(),
            route = routeForNewChat(setup, groupIdHex, deliveryBytes),
        )
        // One that began on nodes goes on there, so without the request there is nothing to answer.
        val route = regIntent.route
        check(route == null || setup != null) { "This request has to be sent again." }
        if (existingReg == null) {
            commitBundle(
                bundle.copy(
                    pendingGroupRegistrations = bundle.pendingGroupRegistrations + (pendingDecisionMeta.key to regIntent),
                ),
            )
        }
        if (!regIntent.registeredOnRelay) {
            val bodySha = PlatformCrypto.sha256(deliveryBytes)
            val ownerBind = bindOwnerAnchor(
                groupIdHex,
                ownerPubKeyHex,
                bodySha,
                (PlatformCrypto.nowEpochMillis() / 1000L) + 300L,
            )
            val ownerBindB64 = Base64.encodeToString(
                ownerBind.toString().toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP,
            )
            relay.registerDeliveryGroup(
                deliveryBytes,
                ownerBindB64,
                ownerGroupSigForOrigin = { origin ->
                    signOwnerGroupRegistrationDoc(owner, origin, app.meAccountIdHex, bodySha)
                },
                proofForOp = proofSigner("POST", "/v1/delivery/groups", deliveryBytes),
                strictOperatorUrl = strictOp,
            )
            commitBundle(
                bundle.copy(
                    pendingGroupRegistrations = bundle.pendingGroupRegistrations + (
                        pendingDecisionMeta.key to regIntent.copy(registeredOnRelay = true)
                    ),
                ),
            )
        }

        noteNewChat(route)
        if (route != null) withContext(Dispatchers.IO) { startOnNodes(groupIdHex, route, isOwner = true) }

        // Audit M-05: pre-fetch Owner RPC session token BEFORE opening CoppiceEndpoint!
        val ownerSession = preFetchOwnerSession(groupIdHex, strictOp)

        // Audit R8-H06 / Neon R8-M02 / Codex R9-M02: open/create native owner endpoint safely with isolated
        // attempt namespaces & validated reopen so an interrupted prior create NEVER deadlocks on conflict!
        val audience = directAudienceJson(app.meAccountIdHex, peerAccount)
        val deliveryTransport = CoppiceByteTransport { kind, _, req ->
            if (kind == 0) {
                val server = { request: ByteArray -> relay.exchangeDeliveryBlocking(request, strictOp) }
                if (route == null) server(req) else quilibrium.exchange(groupIdHex, req, server)
            }
            else {
                val (tok, base) = ownerSession ?: throw IOException("Owner RPC session unavailable")
                relay.forwardOwnerRpcBlocking(groupIdHex, req, tok, base)
            }
        }
        var resolvedEpAttempt = bundle.pendingGroupRegistrations[pendingDecisionMeta.key]?.endpointAttempt ?: 0
        var myMemberId = ""
        var myOffer = ""
        var myBindingJson = ""
        var openedValidated = false
        for (step in 0 until 8) {
            val epNs = endpointNs(groupIdHex, resolvedEpAttempt)
            val epFile = endpointPath(groupIdHex, resolvedEpAttempt)
            val epKs = CoppiceKeyStore(appContext, epNs)
            val existingCfg = JSONObject()
                .put("version", 1)
                .put("path", epFile.absolutePath)
                .put("namespace", epNs)
                .put("server", serverId)
                .put("owner_contact", ownerContactHex)
                .put("mode", JSONObject().put("kind", "existing"))
                .toString()
                .toByteArray(Charsets.UTF_8)
            val createCfg = JSONObject()
                .put("version", 1)
                .put("path", epFile.absolutePath)
                .put("namespace", epNs)
                .put("server", serverId)
                .put("owner_contact", ownerContactHex)
                .put(
                    "mode",
                    JSONObject()
                        .put("kind", "create")
                        .put("bootstrap", bootstrapHex)
                        .put("audience", audience),
                )
                .toString()
                .toByteArray(Charsets.UTF_8)

            // Try create first on unused namespace; if conflict, validate via existing open;
            // if existing deterministically fails (non-lock) on a half-initialized namespace, advance attempt!
            var createdThisStep = false
            try {
                owner.openEndpoint(createCfg, epKs, deliveryTransport).use { ep ->
                    val epStatus = decodeOk(ep.call("""{"op":"status"}""".toByteArray()))
                    require(epStatus.optString("group", "") == groupIdHex) {
                        "Created native owner endpoint group mismatch"
                    }
                }
                createdThisStep = true
            } catch (cf: CoppiceFailure) {
                if (cf.code != "conflict") throw cf
            }

            // Validate via authenticated `existing` open (proving both Keystore pins & SQLite DB are durable!)
            try {
                owner.openEndpoint(existingCfg, epKs, deliveryTransport).use { ep ->
                    val epStatus = decodeOk(ep.call("""{"op":"status"}""".toByteArray()))
                    require(epStatus.optString("group", "") == groupIdHex) {
                        "Reopened native owner endpoint group mismatch"
                    }
                    myMemberId = epStatus.getString("member")
                    val latestReg = bundle.pendingGroupRegistrations[pendingDecisionMeta.key]
                    // Audit Codex R10-M01: reuse cached offer & binding ONLY when BOTH endpointAttempt AND myMemberId match!
                    val canReuseOffer = latestReg != null &&
                        latestReg.endpointAttempt == resolvedEpAttempt &&
                        latestReg.myMemberIdHex == myMemberId
                    myOffer = if (canReuseOffer && latestReg!!.myOfferHex.isNotEmpty()) {
                        latestReg.myOfferHex
                    } else {
                        decodeOk(ep.call("""{"op":"join_request"}""".toByteArray())).getString("offer")
                    }
                    myBindingJson = if (canReuseOffer && latestReg!!.myBindingJson.isNotEmpty()) {
                        latestReg.myBindingJson
                    } else {
                        bindGroupOffer(myStmtJson, groupIdHex, myOffer)
                    }
                    // Audit Codex R11-L01: persist regenerated offer/member/binding whenever ANY field changed!
                    if (latestReg != null && (
                            latestReg.stage != "endpoint_ready" ||
                                latestReg.endpointAttempt != resolvedEpAttempt ||
                                latestReg.myMemberIdHex != myMemberId ||
                                latestReg.myOfferHex != myOffer ||
                                latestReg.myBindingJson != myBindingJson
                        )
                    ) {
                        commitBundle(
                            bundle.copy(
                                pendingGroupRegistrations = bundle.pendingGroupRegistrations + (
                                    pendingDecisionMeta.key to latestReg.copy(
                                        stage = "endpoint_ready",
                                        endpointAttempt = resolvedEpAttempt,
                                        myMemberIdHex = myMemberId,
                                        myOfferHex = myOffer,
                                        myBindingJson = myBindingJson,
                                    )
                                ),
                            ),
                        )
                    }
                }
                openedValidated = true
                break
            } catch (cf: CoppiceFailure) {
                if (cf.code == "storage_uncertain" || createdThisStep) throw cf
                if (cf.code == "unauthorized" || cf.code == "invalid_state" || cf.code == "malformed") {
                    // Interrupted partial creation in this attempt namespace -> isolate next attempt!
                    resolvedEpAttempt++
                } else {
                    throw cf
                }
            }
        }
        require(openedValidated) { "Failed to create & validate native owner endpoint after isolated retries" }
        run {
            writeOwnerNamespaceAtomically(groupIdHex, ownerNs)

            // Metadata reduction (1D): mint two unlinkable capability-token enrollment mailboxes (`cap-<64hex>`)
            // so mailbox POST/GET never reveal account IDs or group IDs on the wire!
            var toOwnerChan = ""
            var toOwnerPostCap = ""
            var toOwnerGetCap = ""
            var toJoinerChan = ""
            var toJoinerPostCap = ""
            var toJoinerGetCap = ""
            runCatching {
                val c1 = "cap-${PlatformCrypto.randomBytes(32).toHexLower()}"
                val p1 = PlatformCrypto.randomBytes(32)
                val g1 = PlatformCrypto.randomBytes(32)
                val c2 = "cap-${PlatformCrypto.randomBytes(32).toHexLower()}"
                val p2 = PlatformCrypto.randomBytes(32)
                val g2 = PlatformCrypto.randomBytes(32)
                val capsBody = JSONObject()
                    .put(
                        "channels",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("channel_id", c1)
                                    .put("post_cap_sha256", PlatformCrypto.sha256(p1).toHexLower())
                                    .put("get_cap_sha256", PlatformCrypto.sha256(g1).toHexLower()),
                            )
                            .put(
                                JSONObject()
                                    .put("channel_id", c2)
                                    .put("post_cap_sha256", PlatformCrypto.sha256(p2).toHexLower())
                                    .put("get_cap_sha256", PlatformCrypto.sha256(g2).toHexLower()),
                            ),
                    )
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                relay.registerMailboxCaps(
                    capsBody,
                    proofSigner("POST", "/v1/mailbox/caps", capsBody),
                    strictOperatorUrl = strictOp,
                )
                toOwnerChan = c1
                toOwnerPostCap = p1.toHexLower()
                toOwnerGetCap = g1.toHexLower()
                toJoinerChan = c2
                toJoinerPostCap = p2.toHexLower()
                toJoinerGetCap = g2.toHexLower()
                p1.fill(0); g1.fill(0); p2.fill(0); g2.fill(0)
            }.onFailure { if (it is CancellationException) throw it }
            val capSuffix = if (toOwnerChan.isNotEmpty()) {
                "|$toOwnerChan|$toOwnerPostCap|$toJoinerChan|$toJoinerGetCap"
            } else ""
            val sealedRoute = if (route != null && setup != null) route.sealedFor(setup, groupIdHex) else ""
            val signedToo = capSuffix + if (sealedRoute.isEmpty()) "" else "|quil:$sealedRoute"

            // Audit R2-H02, R3-L04, R5-M08: bind full acceptance decision transcript INCLUDING owner_name, cap mailboxes & handleRequestId!
            val anchorExpires = (PlatformCrypto.nowEpochMillis() / 1000L) + 7L * 24 * 3600
            val decisionScope = if (decisionBindContext != null) {
                PlatformCrypto.sha256(
                    "haydn.decision.v2|${decisionBindContext.token}|${decisionBindContext.offerSha256}|${decisionBindContext.introReceiptHex}|$groupIdHex|${app.meAccountIdHex}|$peerAccount|$ownerContactHex|$myOffer|$NEW_CONTACT$signedToo"
                        .toByteArray(Charsets.UTF_8),
                )
            } else {
                val rid = handleRequestId.orEmpty()
                PlatformCrypto.sha256(
                    "haydn.decision.handle.v3|$rid|$groupIdHex|${app.meAccountIdHex}|$peerAccount|$ownerContactHex|$myOffer|$NEW_CONTACT$signedToo"
                        .toByteArray(Charsets.UTF_8),
                )
            }
            val ownerAnchorBinding = bindOwnerAnchor(groupIdHex, ownerPubKeyHex, decisionScope, anchorExpires)

            val decisionPayload = JSONObject()
                .put("group", groupIdHex)
                .put("owner_public_key", ownerPubKeyHex)
                .put("owner_contact", ownerContactHex)
                .put("owner_account", app.meAccountIdHex)
                // The server can read this. The name goes out as the first message of the chat, see chatsWithOldName below.
                .put("owner_name", NEW_CONTACT)
                .put("owner_member", myMemberId)
                .put("owner_offer", myOffer)
                .put("owner_binding", JSONObject(myBindingJson))
                .put("owner_anchor_binding", ownerAnchorBinding)
                .apply {
                    if (!handleRequestId.isNullOrEmpty()) put("request_id", handleRequestId)
                    if (toOwnerChan.isNotEmpty()) {
                        put("cap_to_owner_chan", toOwnerChan)
                        put("cap_to_owner_post", toOwnerPostCap)
                        put("cap_to_joiner_chan", toJoinerChan)
                        put("cap_to_joiner_get", toJoinerGetCap)
                    }
                    if (sealedRoute.isNotEmpty()) put("quil_sealed", sealedRoute)
                }
                .toString()

            val safety = SafetyCode.compute(app.meAccountIdHex, peerAccount)
            val existingVerified = bundle.verifiedContacts[peerAccount]
            // Audit H-06: handle-originated chats NEVER auto-inherit VERIFIED badge!
            val trust = if (allowInheritVerified &&
                existingVerified != null &&
                existingVerified.meAccountIdHex == app.meAccountIdHex &&
                existingVerified.safetyCode == safety
            ) {
                BetaTrustStatus.VERIFIED
            } else {
                BetaTrustStatus.UNVERIFIED
            }
            val now = PlatformCrypto.nowEpochMillis()
            val introMsg = BetaMessage(
                eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                fromMe = false,
                senderName = peerDisplayName,
                text = introText,
                isPreEnrollmentPlaintextIntro = pendingDecisionMeta.helloWasReadable,
                createdAtMs = now,
                timeLabel = formatTime(now),
            )
            // Audit H-11: keep isLocalCoppiceBacked = false until enrollmentComplete!
            val convo = BetaConversation(
                id = groupIdHex,
                coppiceGroupIdHex = groupIdHex,
                title = peerDisplayName,
                peerAccountIdHex = peerAccount,
                trustStatus = trust,
                safetyCode = safety,
                unreadCount = 1,
                unreadIds = listOf(introMsg.eventIdHex),
                isLocalCoppiceBacked = false,
                messages = listOf(introMsg),
                firstHelloWasReadable = pendingDecisionMeta.helloWasReadable,
            )
            val decisionScopeHex = decisionScope.toHexLower()
            val nowSecsDecision = PlatformCrypto.nowEpochMillis() / 1000L
            val meta = ConversationCryptoMeta(
                groupIdHex = groupIdHex,
                isOwner = true,
                ownerContactHex = ownerContactHex,
                ownerPublicKeyHex = ownerPubKeyHex,
                peerAccountIdHex = peerAccount,
                myMemberIdHex = myMemberId,
                myOfferHex = myOffer,
                myBindingJson = myBindingJson,
                enrollmentComplete = false,
                enrollmentStage = "init",
                ownerAnchorVerified = true,
                serverIdHex = serverId,
                quilibrium = route?.let { QuilibriumUse.fromStart(it, now) } ?: QuilibriumUse(),
                originOperatorUrl = resolvedOriginOp,
                toOwnerMailboxChannel = toOwnerChan,
                toOwnerMailboxCap = toOwnerGetCap,
                toJoinerMailboxChannel = toJoinerChan,
                toJoinerMailboxCap = toJoinerPostCap,
                endpointAttempt = resolvedEpAttempt,
                acceptanceDecisionKey = pendingDecisionMeta.key,
                acceptanceDecisionScopeHex = decisionScopeHex,
                acceptanceDecisionPayloadJson = decisionPayload,
                acceptanceDecisionIsHandle = pendingDecisionMeta.isHandleFlow,
                acceptanceDecisionInviteToken = pendingDecisionMeta.inviteToken,
                acceptanceDecisionHandleReqId = pendingDecisionMeta.handleReqId,
                lastDecisionRefreshSecs = nowSecsDecision,
                acceptanceDecisionCreatedSecs = nowSecsDecision,
                joinerBootstrapObserved = false,
            )
            val pendingDec = PendingOwnerDecision(
                key = pendingDecisionMeta.key,
                groupIdHex = groupIdHex,
                ownerNamespace = ownerNs,
                isHandleFlow = pendingDecisionMeta.isHandleFlow,
                inviteToken = pendingDecisionMeta.inviteToken,
                handleReqId = pendingDecisionMeta.handleReqId,
                originOperatorUrl = resolvedOriginOp,
                decisionPayloadJson = decisionPayload,
                ownerPublicKeyHex = ownerPubKeyHex,
                decisionScopeHex = decisionScopeHex,
                anchorExpiresSecs = anchorExpires,
            )
            // Audit R4-H10 / R5-H06 / R5-M09: commit ConversationCryptoMeta + PendingOwnerDecision + replay nonce
            // ATOMICALLY BEFORE calling publishDecision so retries replay the exact decision without duplicate groups!
            val prePublishBundle = onCommitted(
                bundle.copy(
                    peerStatementsJson = bundle.peerStatementsJson + (peerAccount to peerStmtJson),
                    conversationMeta = bundle.conversationMeta + (groupIdHex to meta),
                    chatsWithOldName = bundle.chatsWithOldName + groupIdHex,
                    pendingOwnerDecisions = bundle.pendingOwnerDecisions + (pendingDec.key to pendingDec),
                    pendingGroupRegistrations = bundle.pendingGroupRegistrations - pendingDecisionMeta.key,
                    appState = bundle.appState.copy(
                        conversations = listOf(convo) + bundle.appState.conversations.filterNot { it.id == groupIdHex },
                        activeConversationId = groupIdHex,
                        activeInviteCode = if (!pendingDecisionMeta.isHandleFlow && bundle.appState.activeInviteCode == pendingDecisionMeta.inviteToken) null else bundle.appState.activeInviteCode,
                        activeInviteLink = if (!pendingDecisionMeta.isHandleFlow && bundle.appState.activeInviteCode == pendingDecisionMeta.inviteToken) null else bundle.appState.activeInviteLink,
                        realCoppiceEncryptionActive = false,
                        lastSyncLabel = "Letting $peerDisplayName know you accepted…",
                        lastError = null,
                    ),
                ),
            )
            commitBundle(prePublishBundle)

            // Audit R8-M04: handle initial terminal 404/410/409 identically to replayPendingOwnerDecision!
            try {
                publishDecision(decisionPayload)
            } catch (io: IOException) {
                val msg = io.message.orEmpty()
                if (msg.contains("HTTP 404") || msg.contains("HTTP 410") || msg.contains("HTTP 409")) {
                    when (val rep = replayPendingOwnerDecision(pendingDec)) {
                        is DecisionReplayResult.Published -> return@run
                        is DecisionReplayResult.TerminalFailed -> error(rep.reason)
                    }
                }
                throw io
            }

            commitBundle(
                bundle.copy(
                    pendingOwnerDecisions = bundle.pendingOwnerDecisions - pendingDec.key,
                    appState = bundle.appState.copy(
                        lastSyncLabel = "Finishing chat setup with $peerDisplayName…",
                        lastError = null,
                    ),
                ),
            )
        }
    }
    return groupIdHex
}

