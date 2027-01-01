package chat.haydn.shared

import android.util.Base64
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceAccount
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

internal fun AndroidHaydnBetaController.bindOwnerAnchor(
    groupIdHex: String,
    ownerPublicKeyHex: String,
    scopeBytes: ByteArray,
    expiresSecs: Long,
    me: ChatAccount? = bundle.accountOf(groupIdHex),
): JSONObject {
    val stmtJson = requireNotNull(me?.statementJson ?: bundle.myLatestStatementJson) { "Missing own statement" }
    return withAccount(me) { acct ->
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
    val me = bundle.accountOf(groupIdHex)
    val stmtJson = requireNotNull(me?.statementJson ?: bundle.myLatestStatementJson) { "Missing own statement" }
    return withAccount(me) { acct ->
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
    /** Null for the user's own account, also about a chat that has one. */
    me: ChatAccount? = bundle.accountOf(groupHex),
): JSONObject {
    val stmtJson = requireNotNull(me?.statementJson ?: bundle.myLatestStatementJson) { "Missing own statement" }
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
    val sigHex = withAccount(me) { acct ->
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
        .put("device", me?.deviceIdHex ?: bundle.appState.meDeviceIdHex)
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
    requireDocumentSignature(
        accountIdHex = accountIdHex,
        statementJson = statementJson,
        deviceHex = document.getString("device"),
        signatureHex = document.getString("signature"),
        document = docObj,
    )
}

/** Throws unless [deviceHex] in [statementJson] of [accountIdHex] signed [document]. Callers must verify [statementJson] first. */
internal fun AndroidHaydnBetaController.requireDocumentSignature(
    accountIdHex: String,
    statementJson: String,
    deviceHex: String,
    signatureHex: String,
    document: JSONObject,
) {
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
        .put("document", document)
        .put("device", deviceHex.lowercase())
        .put("signature", signatureHex.lowercase())
        .toString()
        .toByteArray(Charsets.UTF_8)
    decodeOk(CoppiceIdentity.call(cmd))
}

/** The mailbox and its key for [name], "enroll-<chat>-to-owner" or "-to-joiner". Only this phone knows that name: the server would see from it which chat a letter belongs to. */
private fun AndroidHaydnBetaController.mailboxOf(name: String): Pair<String, String> {
    val meta = bundle.conversationMeta[name.removePrefix("enroll-").substringBefore("-to-")]
    val mailbox = when {
        meta == null -> null
        name.endsWith("-to-owner") -> meta.toOwnerMailboxChannel to meta.toOwnerMailboxCap
        else -> meta.toJoinerMailboxChannel to meta.toJoinerMailboxCap
    }
    return mailbox?.takeIf { it.first.isNotEmpty() && it.second.isNotEmpty() } ?: throw IOException("This chat has no mailbox")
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
    val (mailbox, key) = mailboxOf(channelId)
    val b64 = Base64.encodeToString(payloadObj.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val reqJson = JSONObject().put("payload_b64", b64)
    // Audit Codex R14-H03: include validated stage `replace_key` so periodic renewals coalesce
    // atomically on the relay without ever exhausting the 64-row channel cap!
    if (!replaceKey.isNullOrBlank()) {
        reqJson.put("replace_key", replaceKey)
    }
    val bodyBytes = reqJson.toString().toByteArray(Charsets.UTF_8)
    relayClient().postMailbox(
        mailbox,
        bodyBytes,
        strictOperatorUrl = strictOperatorUrl?.ifEmpty { null },
        mailboxCapTokenHex = key,
    )
}

internal suspend fun AndroidHaydnBetaController.pollSignedMailbox(
    channelId: String,
    afterSeq: Long,
    strictOperatorUrl: String? = null,
): List<MailboxMessage> {
    val (mailbox, key) = mailboxOf(channelId)
    return relayClient().pollMailbox(
        mailbox,
        afterSeq,
        strictOperatorUrl = strictOperatorUrl?.ifEmpty { null },
        mailboxCapTokenHex = key,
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
    // Audit Codex R15-M03: enforce the
    // 30-day absolute deadline on BOTH anchor regeneration AND renewal-capable decision submissions!
    val createdBaseline = metaForDecision?.acceptanceDecisionCreatedSecs ?: nowSecsReplay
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
        try {
            sendHandleAnswer(pending.handleReqId, freshPayloadJson, checkNotNull(metaForDecision) { "The chat was deleted" }.peerSide, pending.replyKeyHex, pending.originOperatorUrl)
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
        try {
            val chat = checkNotNull(metaForDecision) { "The chat was deleted" }
            sendInviteAnswer(pending.inviteToken, freshPayloadJson, chat.peerSide, pending.replyKeyHex, pending.originOperatorUrl, chat.me)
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
    /** The user's account for this chat and the other person's. */
    me: ChatAccount,
    peer: ChatPeer,
    /** The old chat that goes on, see `ChatAgain.kt`. */
    again: String = "",
    allowInheritVerified: Boolean,
    decisionBindContext: InviteDecisionBindContext?,
    handleRequestId: String?,
    pendingDecisionMeta: PendingOwnerDecisionMeta,
    publishDecision: suspend (decisionPayload: String) -> Unit,
    onCommitted: (PersistedBetaBundle) -> PersistedBetaBundle,
): String {
    val app = bundle.appState
    val mySide = me.accountIdHex
    val peerSide = peer.side
    val relay = relayClientForChat(originOperatorUrl)
    val myStmtJson = me.statementJson
    // It came with the request, so no server hears now whose chat this will be. Their phone may have been removed since.
    check(peer.record.isNotEmpty()) { "This request has to be sent again." }
    val peerStmtJson = recordToKeep(peerAccount, peer.record, peer.device)

    val resolvedOriginOp = originOperatorUrl.trim().trimEnd('/').ifEmpty {
        relay.operatorUrls.firstOrNull()?.trim()?.trimEnd('/').orEmpty()
    }
    val strictOp = resolvedOriginOp.ifEmpty { null }
    val serverId = serverIdForOperator(resolvedOriginOp)
    val peerSideStatement = statementOfSide(peerSide, resolvedOriginOp)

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
    sdkRoom.use("owner", make = { CoppiceOwner.open(ownerCfg, ownerKs, strictOwnerPolicy(null)) }) { owner ->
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
            originOperatorUrl = resolvedOriginOp,
            peerAccount = peerAccount,
            registeredOnRelay = false,
            createdAtMs = PlatformCrypto.nowEpochMillis(),
            route = routeForNewChat(setup, groupIdHex, deliveryBytes),
            me = me,
        )
        // One that began on nodes goes on there, so without the request there is nothing to answer.
        val route = regIntent.route
        check(route == null || setup != null) { "This request has to be sent again." }
        if (existingReg == null) {
            commitBundle(
                bundle.withoutSpare(me).copy(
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
                    signOwnerGroupRegistrationDoc(owner, origin, mySide, bodySha)
                },
                proofForOp = proofSigner("POST", "/v1/delivery/groups", deliveryBytes, me),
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
        val audience = directAudienceJson(mySide, peerSide)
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
                sdkRoom.use("chat", make = { owner.openEndpoint(createCfg, epKs, deliveryTransport) }) { ep ->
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
                sdkRoom.use("chat", make = { owner.openEndpoint(existingCfg, epKs, deliveryTransport) }) { ep ->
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
            // Without them, accepting fails here and can be tried again.
            val toOwnerChan = "cap-${PlatformCrypto.randomBytes(32).toHexLower()}"
            val toJoinerChan = "cap-${PlatformCrypto.randomBytes(32).toHexLower()}"
            val (toOwnerPostCap, toOwnerGetCap, toJoinerPostCap, toJoinerGetCap) = List(4) { PlatformCrypto.randomBytes(32).toHexLower() }
            fun mailbox(channel: String, post: String, get: String) = JSONObject()
                .put("channel_id", channel)
                .put("post_cap_sha256", PlatformCrypto.sha256(post.hexToByteArray()).toHexLower())
                .put("get_cap_sha256", PlatformCrypto.sha256(get.hexToByteArray()).toHexLower())
            val capsBody = JSONObject()
                .put("channels", JSONArray().put(mailbox(toOwnerChan, toOwnerPostCap, toOwnerGetCap)).put(mailbox(toJoinerChan, toJoinerPostCap, toJoinerGetCap)))
                .toString()
                .toByteArray(Charsets.UTF_8)
            relay.registerMailboxCaps(capsBody, proofSigner("POST", "/v1/mailbox/caps", capsBody, me), strictOperatorUrl = strictOp)
            val sealedRoute = if (route != null && setup != null) route.sealedFor(setup, groupIdHex) else ""
            val answer = SetupTexts.Answer(
                groupIdHex, owner = mySide, joiner = peerSide, ownerContactHex, myOffer,
                toOwnerChan, toOwnerPostCap, toJoinerChan, toJoinerGetCap, sealedRoute,
            )

            // Audit R2-H02, R3-L04, R5-M08: bind full acceptance decision transcript INCLUDING owner_name, cap mailboxes & handleRequestId!
            val anchorExpires = (PlatformCrypto.nowEpochMillis() / 1000L) + 7L * 24 * 3600
            val decisionScope = PlatformCrypto.sha256(
                if (decisionBindContext == null) SetupTexts.answerToRequest(handleRequestId.orEmpty(), answer)
                else SetupTexts.answerToInvite(decisionBindContext.token, decisionBindContext.offerSha256, decisionBindContext.introReceiptHex, answer),
            )
            val ownerAnchorBinding = bindOwnerAnchor(groupIdHex, ownerPubKeyHex, decisionScope, anchorExpires)

            val decisionPayload = JSONObject()
                .put("group", groupIdHex)
                .put("owner_public_key", ownerPubKeyHex)
                .put("owner_contact", ownerContactHex)
                .put("owner_account", mySide)
                .put("owner_member", myMemberId)
                .put("owner_offer", myOffer)
                .put("owner_binding", JSONObject(myBindingJson))
                .put("owner_anchor_binding", ownerAnchorBinding)
                .apply {
                    if (!handleRequestId.isNullOrEmpty()) put("request_id", handleRequestId)
                    put("cap_to_owner_chan", toOwnerChan)
                    put("cap_to_owner_post", toOwnerPostCap)
                    put("cap_to_joiner_chan", toJoinerChan)
                    put("cap_to_joiner_get", toJoinerGetCap)
                    if (sealedRoute.isNotEmpty()) put("quil_sealed", sealedRoute)
                    put("who", whoAnswers(groupIdHex, ownerPubKeyHex, me, peerAccount, peer))
                }
                .toString()

            val safety = SafetyCode.compute(app.meAccountIdHex, peerAccount)
            val checked = bundle.checkedBefore(peerAccount, peer.device)
            val now = PlatformCrypto.nowEpochMillis()
            val introMsg = BetaMessage(
                eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
                fromMe = false,
                senderName = peerDisplayName,
                text = introText,
                createdAtMs = now,
                timeLabel = formatTime(now),
            )
            // Audit H-11: keep isLocalCoppiceBacked = false until enrollmentComplete!
            val convo = BetaConversation(
                id = groupIdHex,
                coppiceGroupIdHex = groupIdHex,
                title = peerDisplayName,
                peerAccountIdHex = peerAccount,
                // Audit H-06: a chat that began by username never takes it over.
                trustStatus = if (allowInheritVerified && checked == CheckedBefore.SAME_PHONE) BetaTrustStatus.VERIFIED else BetaTrustStatus.UNVERIFIED,
                isNewPhoneSinceCheck = checked == CheckedBefore.OTHER_PHONE,
                safetyCode = safety,
                unreadCount = 1,
                unreadIds = listOf(introMsg.eventIdHex),
                isLocalCoppiceBacked = false,
                messages = listOf(introMsg),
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
                serverIdHex = serverId,
                quilibrium = route?.let { QuilibriumUse.fromStart(it, now) } ?: QuilibriumUse(),
                originOperatorUrl = resolvedOriginOp,
                toOwnerMailboxChannel = toOwnerChan,
                toOwnerMailboxCap = toOwnerGetCap,
                toJoinerMailboxChannel = toJoinerChan,
                toJoinerMailboxCap = toJoinerPostCap,
                endpointAttempt = resolvedEpAttempt,
                acceptanceDecisionScopeHex = decisionScopeHex,
                acceptanceDecisionPayloadJson = decisionPayload,
                acceptanceDecisionIsHandle = pendingDecisionMeta.isHandleFlow,
                acceptanceDecisionInviteToken = pendingDecisionMeta.inviteToken,
                acceptanceDecisionHandleReqId = pendingDecisionMeta.handleReqId,
                lastDecisionRefreshSecs = nowSecsDecision,
                acceptanceDecisionCreatedSecs = nowSecsDecision,
                joinerBootstrapObserved = false,
                acceptanceDecisionReplyKeyHex = peer.replyKeyHex,
                me = me,
                peerSide = peerSide,
                peerDeviceIdHex = peer.device,
            ).beganAt(now, Random.Default)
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
                replyKeyHex = meta.acceptanceDecisionReplyKeyHex,
            )
            // Audit R4-H10 / R5-H06 / R5-M09: commit ConversationCryptoMeta + PendingOwnerDecision + replay nonce
            // ATOMICALLY BEFORE calling publishDecision so retries replay the exact decision without duplicate groups!
            val started = if (again.isNotEmpty()) bundle.continuedAs(meta, again, peerDisplayName, iAmNew = again in bundle.restoredChats, now) else bundle.copy(
                conversationMeta = bundle.conversationMeta + (groupIdHex to meta),
                chatsWithOldName = bundle.chatsWithOldName + groupIdHex,
                appState = bundle.appState.copy(
                    conversations = listOf(convo) + bundle.appState.conversations.filterNot { it.id == groupIdHex },
                    activeConversationId = groupIdHex,
                ),
            )
            val prePublishBundle = onCommitted(
                started.copy(
                    peerStatementsJson = bundle.peerStatementsJson + (peerAccount to peerStmtJson) + (peerSide to peerSideStatement),
                    pendingOwnerDecisions = bundle.pendingOwnerDecisions + (pendingDec.key to pendingDec),
                    pendingGroupRegistrations = bundle.pendingGroupRegistrations - pendingDecisionMeta.key,
                    appState = started.appState.copy(
                        activeInviteCode = if (!pendingDecisionMeta.isHandleFlow && bundle.appState.activeInviteCode == pendingDecisionMeta.inviteToken) null else bundle.appState.activeInviteCode,
                        activeInviteLink = if (!pendingDecisionMeta.isHandleFlow && bundle.appState.activeInviteCode == pendingDecisionMeta.inviteToken) null else bundle.appState.activeInviteLink,
                        lastSyncLabel = "Letting $peerDisplayName know you accepted…",
                        lastError = null,
                    ),
                ),
            )
            if (again.isEmpty()) commitWithRecordOf(peerAccount, prePublishBundle)
            else commitContinued(prePublishBundle, again, groupIdHex) { commitWithRecordOf(peerAccount, it) }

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

