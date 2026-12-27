package chat.haydn.shared

import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

internal suspend fun AndroidHaydnBetaController.completeJoinerBootstrapFromDecision(
    pendingKey: String,
    expectedCreatorAccount: String,
    originOperatorUrl: String,
    inviteBindContext: InviteDecisionBindContext?,
    handleRequestId: String? = null,
    isHandleFlow: Boolean,
    decisionJson: String,
) {
    val d = JSONObject(decisionJson)
    val groupId = d.getString("group")
    // The group id becomes a conversation key, a storage namespace and a mailbox channel name:
    // accept only its one canonical spelling, so the same group can never be admitted twice
    // under differently cased ids.
    if (!Regex("^[0-9a-f]{64}$").matches(groupId)) return
    val ownerPub = d.getString("owner_public_key")
    val ownerContact = d.getString("owner_contact")
    val ownerAccount = d.getString("owner_account")
    // Audit C-01 / R5-H06: ALWAYS verify decision cryptographically BEFORE cleaning up pending entry or accepting!
    if (ownerAccount != expectedCreatorAccount) return
    val ownerMember = d.getString("owner_member")
    val ownerOffer = d.getString("owner_offer")
    val ownerBindingObj = d.getJSONObject("owner_binding")
    val ownerAnchorBindingObj = d.optJSONObject("owner_anchor_binding") ?: return

    val relay = relayClientForChat(originOperatorUrl)
    // Audit H-02: if ownerAccount is already pinned locally, advance monotonically instead of overwriting statelessly!
    val ownerStmtJson = if (bundle.peerStatementsJson.containsKey(ownerAccount)) {
        refreshPeerStatementsStrict(ownerAccount)
        requireNotNull(bundle.peerStatementsJson[ownerAccount])
    } else {
        when (
            val fetched = relay.fetchLatestAccountStatementChecked(
                ownerAccount,
                statementVerifier(),
                requireAllOperators = (relay.operatorUrls.size >= 2),
                allowOutage = true,
            )
        ) {
            is StatementFetchResult.Found -> {
                verifyStatementJsonAndMeta(ownerAccount, fetched.statementJson, null)
                fetched.statementJson
            }
            else -> return
        }
    }

    // Audit R2-H02, R3-L04, R4-M11, R5-M08 + Metadata reduction (1D): cryptographically verify full acceptance
    // decision transcript INCLUDING owner_name, optional unlinkable capability-token mailboxes, AND `handleRequestId`!
    val ownerName = d.optString("owner_name", "")
    if (ownerName.isBlank()) return
    val capToOwnerChan = d.optString("cap_to_owner_chan", "")
    val capToOwnerPost = d.optString("cap_to_owner_post", "")
    val capToJoinerChan = d.optString("cap_to_joiner_chan", "")
    val capToJoinerGet = d.optString("cap_to_joiner_get", "")
    val hasCaps = capToOwnerChan.isNotEmpty() || capToOwnerPost.isNotEmpty() ||
        capToJoinerChan.isNotEmpty() || capToJoinerGet.isNotEmpty()
    val capSuffix = if (hasCaps) {
        val hex64 = Regex("^[0-9a-f]{64}$")
        val capChanRe = Regex("^cap-[0-9a-f]{64}$")
        if (!capChanRe.matches(capToOwnerChan) || !hex64.matches(capToOwnerPost) ||
            !capChanRe.matches(capToJoinerChan) || !hex64.matches(capToJoinerGet)
        ) {
            return
        }
        "|$capToOwnerChan|$capToOwnerPost|$capToJoinerChan|$capToJoinerGet"
    } else ""
    val sealedRoute = d.optString("quil_sealed", "")
    val signedToo = capSuffix + if (sealedRoute.isEmpty()) "" else "|quil:$sealedRoute"
    val expectedScope = if (inviteBindContext != null) {
        PlatformCrypto.sha256(
            "haydn.decision.v2|${inviteBindContext.token}|${inviteBindContext.offerSha256}|${inviteBindContext.introReceiptHex}|$groupId|$ownerAccount|${bundle.appState.meAccountIdHex}|$ownerContact|$ownerOffer|$ownerName$signedToo"
                .toByteArray(Charsets.UTF_8),
        )
    } else {
        val rid = handleRequestId?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: return
        if (d.optString("request_id", "") != rid) return
        PlatformCrypto.sha256(
            "haydn.decision.handle.v3|$rid|$groupId|$ownerAccount|${bundle.appState.meAccountIdHex}|$ownerContact|$ownerOffer|$ownerName$signedToo"
                .toByteArray(Charsets.UTF_8),
        )
    }
    verifyOwnerAnchor(ownerAccount, ownerStmtJson, groupId, ownerPub, expectedScope, ownerAnchorBindingObj)

    val verifiedMember = verifyGroupBinding(ownerAccount, ownerStmtJson, groupId, ownerOffer, ownerBindingObj)
    // Audit Neon L-05: fail closed if verifiedMember is empty or mismatched!
    if (verifiedMember.isEmpty() || verifiedMember != ownerMember) return
    val authoritativeOwnerMember = verifiedMember

    // Audit R5-H06: ONLY after full cryptographic verification passes, clean up duplicate pending entry if group exists!
    // A small group can have any ID, so the same one must not become a chat as well.
    if (groupId in bundle.conversationMeta || groupId in bundle.smallGroups || bundle.appState.conversations.any { it.id == groupId }) {
        commitBundle(
            bundle.copy(
                pendingOutgoingInvites = if (!isHandleFlow) bundle.pendingOutgoingInvites - pendingKey else bundle.pendingOutgoingInvites,
                pendingOutgoingHandles = if (isHandleFlow) bundle.pendingOutgoingHandles - pendingKey else bundle.pendingOutgoingHandles,
            ),
        )
        return
    }

    // The owner leaves the records of this chat on nodes, because this phone asked for it.
    val route = if (sealedRoute.isEmpty()) null else {
        val offered = if (isHandleFlow) bundle.pendingOutgoingHandles[pendingKey]?.setup else bundle.pendingOutgoingInvites[pendingKey]?.setup
        runCatching { offered?.openRoute(sealedRoute, groupId) }.getOrNull() ?: return
    }
    noteNewChat(route)

    // Audit R7-H02 / R8-H01 / Neon R8-C01 / Codex R9-M02 / Codex R9-L09:
    // Create & validate CoppiceBootstrap with isolated attempt recovery (preserving `storage_uncertain`!),
    // verifying explicit `retired` == false and explicit `group` == groupId on `existing` reopen!
    var resolvedBsAttempt = 0
    var requestHex = ""
    var bsValidated = false
    for (step in 0 until 8) {
        val bsNs = bootstrapNs(groupId, resolvedBsAttempt)
        val bsKs = CoppiceKeyStore(appContext, bsNs)
        val bsFile = bootstrapPath(groupId, resolvedBsAttempt)
        val existingBsCfg = JSONObject()
            .put("version", 1)
            .put("path", bsFile.absolutePath)
            .put("namespace", bsNs)
            .put("mode", JSONObject().put("kind", "existing"))
            .toString()
            .toByteArray(Charsets.UTF_8)
        val createBsCfg = JSONObject()
            .put("version", 1)
            .put("path", bsFile.absolutePath)
            .put("namespace", bsNs)
            .put(
                "mode",
                JSONObject()
                    .put("kind", "create")
                    .put("group", groupId)
                    .put("owner_public_key", ownerPub),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        var createdHere = false
        try {
            CoppiceBootstrap.open(createBsCfg, bsKs).use { bs ->
                decodeOk(bs.call("""{"op":"status"}""".toByteArray()))
            }
            createdHere = true
        } catch (cf: CoppiceFailure) {
            if (cf.code != "conflict") throw cf
        }

        try {
            requestHex = CoppiceBootstrap.open(existingBsCfg, bsKs).use { bs ->
                val st = decodeOk(bs.call("""{"op":"status"}""".toByteArray()))
                // Audit Codex R9-L09: require explicit `retired` and `group` properties (never default missing fields!)
                require(st.has("retired") && !st.getBoolean("retired")) {
                    "Existing CoppiceBootstrap is retired or missing retired flag"
                }
                require(st.has("group") && st.getString("group") == groupId) {
                    "Existing CoppiceBootstrap group missing or mismatch"
                }
                st.getString("request")
            }
            bsValidated = true
            break
        } catch (cf: CoppiceFailure) {
            if (cf.code == "storage_uncertain" || createdHere) throw cf
            if (cf.code == "unauthorized" || cf.code == "invalid_state" || cf.code == "malformed") {
                resolvedBsAttempt++
            } else {
                throw cf
            }
        }
    }
    require(bsValidated) { "Failed to create & validate CoppiceBootstrap after isolated retries" }

    val resolvedOriginOp = originOperatorUrl.trim().trimEnd('/').ifEmpty {
        relay.operatorUrls.firstOrNull()?.trim()?.trimEnd('/').orEmpty()
    }
    val strictOp = resolvedOriginOp.ifEmpty { null }
    val groupOnly = !isHandleFlow && bundle.pendingOutgoingInvites[pendingKey]?.groupOnly == true
    val safety = SafetyCode.compute(bundle.appState.meAccountIdHex, ownerAccount)
    val existingVerified = bundle.verifiedContacts[ownerAccount]
    // Audit H-06: handle-originated chats NEVER auto-inherit VERIFIED badge!
    val trust = if (!isHandleFlow &&
        existingVerified != null &&
        existingVerified.meAccountIdHex == bundle.appState.meAccountIdHex &&
        existingVerified.safetyCode == safety
    ) {
        BetaTrustStatus.VERIFIED
    } else {
        BetaTrustStatus.UNVERIFIED
    }
    val convo = BetaConversation(
        id = groupId,
        coppiceGroupIdHex = groupId,
        // Newer apps don't tell the server their name. It follows inside the chat, and until then this is what the user knows.
        title = ownerName.takeIf { it != NEW_CONTACT }?.let { DisplayNamePolicy.clean(it) }
            ?: (if (isHandleFlow) "@$pendingKey" else bundle.pendingOutgoingInvites[pendingKey]?.creatorDisplayName).orEmpty().ifBlank { NEW_CONTACT },
        peerAccountIdHex = ownerAccount,
        trustStatus = trust,
        safetyCode = safety,
        isLocalCoppiceBacked = false,
        groupOnly = groupOnly,
    )
    val pendingMeta = ConversationCryptoMeta(
        groupIdHex = groupId,
        isOwner = false,
        ownerContactHex = ownerContact,
        ownerPublicKeyHex = ownerPub,
        peerAccountIdHex = ownerAccount,
        peerMemberIdHex = authoritativeOwnerMember,
        peerOfferHex = ownerOffer,
        peerBindingJson = ownerBindingObj.toString(),
        enrollmentComplete = false,
        enrollmentStage = "bootstrap_pending",
        ownerAnchorVerified = true,
        bootstrapCreated = true,
        bootstrapAttempt = resolvedBsAttempt,
        serverIdHex = serverIdForOperator(resolvedOriginOp),
        originOperatorUrl = resolvedOriginOp,
        toOwnerMailboxChannel = capToOwnerChan,
        toOwnerMailboxCap = capToOwnerPost,
        toJoinerMailboxChannel = capToJoinerChan,
        toJoinerMailboxCap = capToJoinerGet,
        quilibrium = route?.let { QuilibriumUse.fromStart(it, PlatformCrypto.nowEpochMillis()) } ?: QuilibriumUse(),
    )
    val keepActive = bundle.appState.activeConversationId ?: groupId.takeUnless { groupOnly }
    // Audit R4-H10: commit ConversationCryptoMeta(bootstrap_pending) BEFORE posting bootstrap_request
    // so a crash after posting or during network failure resumes cleanly without regenerating CoppiceBootstrap!
    commitBundle(
        bundle.copy(
            pendingOutgoingInvites = if (!isHandleFlow) bundle.pendingOutgoingInvites - pendingKey else bundle.pendingOutgoingInvites,
            pendingOutgoingHandles = if (isHandleFlow) bundle.pendingOutgoingHandles - pendingKey else bundle.pendingOutgoingHandles,
            peerStatementsJson = bundle.peerStatementsJson + (ownerAccount to ownerStmtJson),
            conversationMeta = bundle.conversationMeta + (groupId to pendingMeta),
            appState = bundle.appState.copy(
                conversations = listOf(convo) + bundle.appState.conversations,
                activeConversationId = keepActive,
            ),
        ),
    )

    // Audit C-02 / Neon R5-M03: sign bootstrap_request via Coppice `bind_bootstrap` and record `bootstrapSentAtSecs`!
    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    val bsExpires = nowSecs + 3600L
    val bsScope = PlatformCrypto.sha256("haydn.bootstrap.v1|$groupId|$ownerPub".toByteArray(Charsets.UTF_8))
    val bsBinding = bindBootstrapRequest(groupId, ownerPub, requestHex, bsScope, bsExpires)

    val reqMsg = JSONObject()
        .put("step", "bootstrap_request")
        .put("account", bundle.appState.meAccountIdHex)
        .put("request", requestHex)
        .put("expires", bsExpires)
        .put("bootstrap_binding", bsBinding)
    postSignedMailbox("enroll-$groupId-to-owner", reqMsg, strictOperatorUrl = strictOp)

    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (
                groupId to pendingMeta.copy(
                    enrollmentStage = "bootstrap_sent",
                    bootstrapSentAtSecs = nowSecs,
                )
            ),
        ),
    )
}

internal fun AndroidHaydnBetaController.pruneExpiredNonces(map: Map<String, Long>, nowSecs: Long): Map<String, Long> =
    map.filterValues { it > nowSecs }

internal fun AndroidHaydnBetaController.acceptAndVerifyEnrollments(ep: CoppiceEndpoint, privateItems: List<String>) {
    for (itemHex in privateItems) {
        require(itemHex.isNotEmpty()) { "Missing private_item in inventory delivery" }
        decodeOk(ep.call(JSONObject().put("op", "accept_enrollment").put("bytes", itemHex).toString().toByteArray()))
        val rec = decodeOk(ep.call(JSONObject().put("op", "enrollment_received").put("bytes", itemHex).toString().toByteArray()))
        check(rec.optBoolean("accepted", false)) {
            "SDK enrollment_received verification returned false"
        }
    }
}

internal suspend fun AndroidHaydnBetaController.serviceOwnerPendingRpcsAndEnrollment(meta: ConversationCryptoMeta) {
    val relay = relayClient()
    val ownerNsFile = File(CoppiceStorage.directory(appContext, "haydn.owner.${meta.groupIdHex}"), "owner.ns")
    if (!ownerNsFile.exists()) return
    val ownerNs = ownerNsFile.readText().trim()
    val ownerFile = File(CoppiceStorage.directory(appContext, ownerNs), "owner.sqlite")
    val ownerKs = keyStoreFor(ownerNs)
    val ownerCfg = JSONObject()
        .put("version", 1)
        .put("path", ownerFile.absolutePath)
        .put("namespace", ownerNs)
        .put("approval_mode", "journal")
        .put("mode", JSONObject().put("kind", "existing"))
        .toString()
        .toByteArray(Charsets.UTF_8)

    val strictOp = meta.originOperatorUrl.ifEmpty { null }
    // Audit R7-M07: propagate relay polling failures so syncNow() records "owner enrollment" in syncIssues!
    val (pendingRpcs, mailboxItems) = coroutineScope {
        val rpcs = async {
            relay.pollPendingOwnerRpcs(meta.groupIdHex, proofSigner("GET", "/v1/owner/${meta.groupIdHex}/pending"), strictOperatorUrl = strictOp)
        }
        // Once the other phone has confirmed that the chat is set up, nothing in there matters any more.
        val mailbox = if (meta.enrollmentComplete && meta.joinerFinalizedAcked) emptyList() else pollSignedMailbox(
            "enroll-${meta.groupIdHex}-to-owner",
            meta.mailboxCursor,
            strictOperatorUrl = strictOp,
        )
        rpcs.await() to mailbox
    }
    val nowSecsEntry = PlatformCrypto.nowEpochMillis() / 1000L
    val retransmitIntervalSecs = 6L * 3600L // Audit Codex R11-H03: periodic retransmit well inside 7d mailbox TTL
    val decisionRefreshIntervalSecs = 3L * 86_400L // Audit Codex R12-H03: refresh 7d owner anchor every 3d before bootstrap
    val decisionMaxRenewalAgeSecs = 30L * 86_400L // Audit Codex R13-M02: bound total renewal window to 30d so abandoned acceptances reclaim!
    val decisionCreatedAt = meta.acceptanceDecisionCreatedSecs.takeIf { it > 0L }
        ?: meta.lastDecisionRefreshSecs.takeIf { it > 0L }
        ?: nowSecsEntry
    val withinRenewalDeadline = (nowSecsEntry - decisionCreatedAt) < decisionMaxRenewalAgeSecs
    val needsDecisionRefresh = meta.enrollmentStage == "init" &&
        !meta.joinerBootstrapObserved &&
        meta.acceptanceDecisionPayloadJson.isNotEmpty() &&
        withinRenewalDeadline &&
        nowSecsEntry - meta.lastDecisionRefreshSecs >= decisionRefreshIntervalSecs
    val needsBootstrapInviteReplay = meta.enrollmentStage == "bootstrap_sent" &&
        meta.pendingBootstrapInviteJson.isNotEmpty()
    val needsInventoryRetransmit = meta.enrollmentStage == "inventory_sent" &&
        !meta.pendingInventoryDeliveryJson.isNullOrBlank() &&
        nowSecsEntry - meta.lastInventorySentAtSecs >= retransmitIntervalSecs
    val needsFinalizedRetransmit = meta.enrollmentComplete &&
        !meta.joinerFinalizedAcked &&
        nowSecsEntry - meta.lastFinalizedSentAtSecs >= retransmitIntervalSecs
    val hasPendingWork = pendingRpcs.isNotEmpty() ||
        mailboxItems.isNotEmpty() ||
        meta.enrollmentStage == "offer_received" ||
        meta.enrollmentStage == "finalized_pending_notify" ||
        meta.membershipFinalizing ||
        !meta.pendingInventoryDeliveryJson.isNullOrBlank() && meta.enrollmentStage == "offer_received" ||
        needsDecisionRefresh ||
        needsBootstrapInviteReplay ||
        needsInventoryRetransmit ||
        needsFinalizedRetransmit
    if (!hasPendingWork) return
    readSetupRecords(meta)
    // What follows opens the owner's store, and only one at a time may use it.
    if (cachedEndpointKey?.groupIdHex == meta.groupIdHex) closeCachedEndpoint()

    var updatedMeta = meta
    val allowedSet = setOfNotNull(
        meta.myMemberIdHex.ifEmpty { null },
        meta.peerMemberIdHex.ifEmpty { null },
    )

    // Audit Codex R12-H03: while waiting in `init` before joiner starts bootstrap, periodically refresh the
    // 7-day `owner_anchor_binding` and relay decision TTL so a joiner offline > 7 days still converges cleanly!
    if (needsDecisionRefresh) {
        val refreshedPayload = refreshDecisionPayloadAnchorIfNeeded(
            payloadJson = updatedMeta.acceptanceDecisionPayloadJson,
            groupIdHex = updatedMeta.groupIdHex,
            ownerPublicKeyHex = updatedMeta.ownerPublicKeyHex,
            decisionScopeHex = updatedMeta.acceptanceDecisionScopeHex,
            forceRefresh = true,
        )
        val refreshRes = runCatching {
            if (updatedMeta.acceptanceDecisionIsHandle) {
                val target = "/v1/handles/requests/${updatedMeta.acceptanceDecisionHandleReqId}/decision"
                val bodyBytes = JSONObject()
                    .put("accept", true)
                    .put("block_sender", false)
                    .put("decision_payload", refreshedPayload)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                relay.decideHandleRequest(
                    updatedMeta.acceptanceDecisionHandleReqId,
                    bodyBytes,
                    proofSigner("POST", target, bodyBytes),
                    strictOperatorUrl = strictOp,
                )
            } else {
                val target = "/v1/invites/${updatedMeta.acceptanceDecisionInviteToken}/decision"
                val bodyBytes = JSONObject()
                    .put("accept", true)
                    .put("decision_payload", refreshedPayload)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                relay.decideInvite(
                    updatedMeta.acceptanceDecisionInviteToken,
                    bodyBytes,
                    proofSigner("POST", target, bodyBytes),
                    strictOperatorUrl = strictOp,
                )
            }
        }
        if (refreshRes.isSuccess) {
            updatedMeta = updatedMeta.copy(
                acceptanceDecisionPayloadJson = refreshedPayload,
                lastDecisionRefreshSecs = nowSecsEntry,
                // Audit Codex R14-M03: persist a stable creation baseline for legacy pre-R13 records!
                acceptanceDecisionCreatedSecs = updatedMeta.acceptanceDecisionCreatedSecs.takeIf { it > 0L } ?: decisionCreatedAt,
            )
            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
        } else {
            val msg = refreshRes.exceptionOrNull()?.message.orEmpty()
            if (msg.contains("HTTP 404") || msg.contains("HTTP 410")) {
                // Relay row expired past 30d retention — stop retrying futile refreshes
                updatedMeta = updatedMeta.copy(acceptanceDecisionPayloadJson = "")
                commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
            }
        }
    }

    // Audit Codex R12-H02: replay persisted `pendingBootstrapInviteJson` committed BEFORE initial mailbox POST!
    if (updatedMeta.enrollmentStage == "bootstrap_sent" && updatedMeta.pendingBootstrapInviteJson.isNotEmpty()) {
        if (updatedMeta.pendingBootstrapInviteExpiresSecs == 0L || nowSecsEntry < updatedMeta.pendingBootstrapInviteExpiresSecs) {
            postSignedMailbox(
                "enroll-${updatedMeta.groupIdHex}-to-joiner",
                JSONObject(updatedMeta.pendingBootstrapInviteJson),
                strictOperatorUrl = strictOp,
            )
        }
        updatedMeta = updatedMeta.copy(pendingBootstrapInviteJson = "")
        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
    }

    // Audit R5-H06 / Codex R11-H03: send or periodically retransmit persisted `pendingInventoryDeliveryJson`
    // (refreshing `inv_proof` expiry!) until joiner replies with `joiner_ready` — so a joiner offline > 7d
    // STILL converges cleanly after relay mailbox expiry!
    if (!updatedMeta.pendingInventoryDeliveryJson.isNullOrBlank() &&
        (updatedMeta.enrollmentStage == "offer_received" ||
            (updatedMeta.enrollmentStage == "inventory_sent" &&
                nowSecsEntry - updatedMeta.lastInventorySentAtSecs >= retransmitIntervalSecs))
    ) {
        val baseDelivery = JSONObject(updatedMeta.pendingInventoryDeliveryJson)
        val freshNow = PlatformCrypto.nowEpochMillis() / 1000L
        val invPlan = baseDelivery.getString("plan")
        val invFreshOwner = baseDelivery.optString("fresh_owner_offer", "")
        val invDigest = baseDelivery.getString("inv_digest")
        val invTranscript = "haydn.inv.v3|${updatedMeta.groupIdHex}|$invPlan|$invFreshOwner|$invDigest"
            .toByteArray(Charsets.UTF_8)
        val refreshedProof = signAsyncDeviceDocument(
            groupHex = updatedMeta.groupIdHex,
            scopeLabel = "haydn.enroll.inventory.v3",
            transcriptBytes = invTranscript,
            expiresSecs = freshNow + 7L * 86_400L,
        )
        baseDelivery.put("inv_proof", refreshedProof)
        postSignedMailbox(
            "enroll-${updatedMeta.groupIdHex}-to-joiner",
            baseDelivery,
            strictOperatorUrl = strictOp,
        )
        updatedMeta = updatedMeta.copy(
            enrollmentStage = "inventory_sent",
            pendingInventoryDeliveryJson = baseDelivery.toString(),
            lastInventorySentAtSecs = freshNow,
        )
        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
    }

    // Audit R5-H06 / Codex R11-H03: transmit or periodically retransmit `era_finalized` (with fresh 7d `fin_proof`)
    // until authenticated `era_finalized_ack` confirms joiner activation!
    if (updatedMeta.enrollmentStage == "finalized_pending_notify" ||
        (updatedMeta.enrollmentComplete &&
            !updatedMeta.joinerFinalizedAcked &&
            nowSecsEntry - updatedMeta.lastFinalizedSentAtSecs >= retransmitIntervalSecs)
    ) {
        val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
        val finTranscript = "haydn.finalized.v2|${updatedMeta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.peerMemberIdHex}"
            .toByteArray(Charsets.UTF_8)
        val finProof = signAsyncDeviceDocument(
            groupHex = updatedMeta.groupIdHex,
            scopeLabel = "haydn.enroll.finalized.v2",
            transcriptBytes = finTranscript,
            expiresSecs = nowSecs + 7L * 86_400L,
        )
        val finMsg = JSONObject()
            .put("step", "era_finalized")
            .put("fin_proof", finProof)
        postSignedMailbox(
            "enroll-${updatedMeta.groupIdHex}-to-joiner",
            finMsg,
            strictOperatorUrl = strictOp,
        )
        val wasPending = updatedMeta.enrollmentStage == "finalized_pending_notify"
        updatedMeta = updatedMeta.copy(
            enrollmentComplete = true,
            enrollmentStage = "complete",
            pendingInventoryDeliveryJson = "",
            pendingFinalizedNotifyJson = finMsg.toString(),
            lastFinalizedSentAtSecs = nowSecs,
        )
        val updatedConvos = bundle.appState.conversations.map { c ->
            if (c.id == meta.groupIdHex) c.copy(isLocalCoppiceBacked = true) else c
        }
        val activeNow = updatedConvos.firstOrNull { it.id == bundle.appState.activeConversationId }
        commitBundle(
            bundle.copy(
                conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta),
                appState = bundle.appState.copy(
                    conversations = updatedConvos,
                    realCoppiceEncryptionActive = activeNow?.isLocalCoppiceBacked == true,
                ),
            ),
        )
        if (wasPending && mailboxItems.isEmpty() && pendingRpcs.isEmpty()) return
    }

    // Handle sealed governance RPCs first under strict journal policy (Audit R4-H09 / R5-H04: allow BOTH DM members
    // as inventory publishers for producer = ownerMember, while journal verification checks exact SDK plan assignment!)
    if (pendingRpcs.isNotEmpty()) {
        val rpcPolicy = strictOwnerPolicy(
            expectedGroup = meta.groupIdHex,
            allowedMembers = allowedSet,
            expectedPublisherOrAuthor = meta.myMemberIdHex.ifEmpty { null },
            allowedInventoryPublishers = allowedSet,
            expectedInventoryProducer = meta.myMemberIdHex.ifEmpty { null },
        )
        val replies = mutableListOf<Pair<Long, ByteArray>>()
        // Audit R8-M06: track & propagate retryable RPC/reply failures instead of silently dropping!
        var rpcError: Throwable? = null
        CoppiceOwner.open(ownerCfg, ownerKs, rpcPolicy).use { owner ->
            for (rpc in pendingRpcs) {
                runCatching {
                    val frame = Base64.decode(rpc.requestB64, Base64.DEFAULT)
                    val reply = owner.handleSealed(frame)
                    replies.add(rpc.id to reply)
                }.onFailure { if (rpcError == null) rpcError = it }
            }
            // Audit Neon R6-L02: approve peer inventory intents STRICTLY during active inventory_sent stage (never post-enrollment)!
            if (!updatedMeta.enrollmentComplete &&
                updatedMeta.enrollmentStage == "inventory_sent" &&
                updatedMeta.inventoryPlanHex.isNotEmpty() &&
                updatedMeta.peerMemberIdHex.isNotEmpty() &&
                allowedSet.size == 2
            ) {
                runCatching {
                    approveMatchingPendingJournalIntents(
                        owner = owner,
                        expectedGroup = updatedMeta.groupIdHex,
                        expectedKind = "inventory",
                        allowedMembers = allowedSet,
                        expectedPublisher = updatedMeta.peerMemberIdHex,
                        expectedProducer = updatedMeta.myMemberIdHex,
                        expectedPlanHex = updatedMeta.inventoryPlanHex,
                        expectedTickets = 3,
                    )
                }.onFailure { if (rpcError == null) rpcError = it }
            }
        }
        for ((rpcId, reply) in replies) {
            runCatching {
                relay.replyOwnerRpc(
                    meta.groupIdHex,
                    rpcId,
                    reply,
                    proofSigner("POST", "/v1/owner/${meta.groupIdHex}/reply/$rpcId", reply),
                    strictOperatorUrl = strictOp,
                )
            }.onFailure { if (rpcError == null) rpcError = it }
        }
        if (rpcError != null) throw rpcError!!
    }

    // Process authenticated enrollment mailbox stages strictly in order
    // (Audit C-02, H-10, R2-H04, R4-H09, R5-H04/H05/H06/M09, R8-M06, Codex R9-H04)
    var verifiedJoinerReady = updatedMeta.membershipFinalizing
    var joinerOwnerDeliveries: JSONArray? = null
    val nowSecsGlobal = PlatformCrypto.nowEpochMillis() / 1000L
    var ownerMailboxErr: Throwable? = null
    for (item in mailboxItems.sortedBy { it.seq }) {
        var stageSucceeded = false
        var terminalSkip = false
        val stepRes = runCatching {
            val msg = decodeMailboxFrameJson(item.payloadB64)
            val peerStmt = bundle.peerStatementsJson[updatedMeta.peerAccountIdHex]
                ?: error("Missing peer AccountStatement for enrollment")
            when (msg.optString("step")) {
                "bootstrap_request" -> {
                    if (updatedMeta.enrollmentStage != "init" && updatedMeta.enrollmentStage != "bootstrap_sent") {
                        stageSucceeded = true
                        return@runCatching
                    }
                    if (msg.optString("account") != updatedMeta.peerAccountIdHex) {
                        terminalSkip = true
                        return@runCatching
                    }
                    val (reqHex, bsBinding, expires) = try {
                        val r = msg.getString("request")
                        val b = msg.getJSONObject("bootstrap_binding")
                        Triple(r, b, b.getLong("expires"))
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Missing fields in bootstrap_request", e)
                    }
                    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
                    // Audit R2-H04 / Neon R11-H01 / Codex R11-H02: expired or out-of-window bootstrap_request
                    // is an explicit TERMINAL skip so an offline owner advances cleanly to a newer renewal!
                    if (expires <= nowSecs || expires > nowSecs + 7200L) {
                        terminalSkip = true
                        return@runCatching
                    }
                    val bsScope = PlatformCrypto.sha256(
                        "haydn.bootstrap.v1|${updatedMeta.groupIdHex}|${updatedMeta.ownerPublicKeyHex}"
                            .toByteArray(Charsets.UTF_8),
                    )
                    val (verifiedRecipient, verifiedApprovalId) = verifyBootstrapRequest(
                        accountIdHex = updatedMeta.peerAccountIdHex,
                        statementJson = peerStmt,
                        groupIdHex = updatedMeta.groupIdHex,
                        ownerPublicKeyHex = updatedMeta.ownerPublicKeyHex,
                        requestHex = reqHex,
                        scopeBytes = bsScope,
                        bindingObj = bsBinding,
                    )
                    val bsPolicy = strictOwnerPolicy(
                        expectedGroup = updatedMeta.groupIdHex,
                        allowedBootstrapRecipient = verifiedRecipient,
                        allowedApprovalIds = setOf(verifiedApprovalId),
                    )
                    val inviteHex = CoppiceOwner.open(ownerCfg, ownerKs, bsPolicy).use { owner ->
                        decodeOk(
                            owner.call(
                                JSONObject()
                                    .put("op", "decide_approval")
                                    .put("approval_id", verifiedApprovalId)
                                    .put("allow", true)
                                    .put("expires", nowSecs + 120L)
                                    .put("pending_only", false)
                                    .toString()
                                    .toByteArray(Charsets.UTF_8),
                            ),
                        )
                        decodeOk(
                            owner.call(
                                JSONObject()
                                    .put("op", "issue_bootstrap")
                                    .put("request", reqHex)
                                    .put("expires", expires)
                                    .toString()
                                    .toByteArray(Charsets.UTF_8),
                            ),
                        ).getString("invite")
                    }
                    val inviteMsg = JSONObject()
                        .put("step", "bootstrap_invite")
                        .put("invite", inviteHex)
                        .put("expires", expires)
                    // Audit Codex R12-H02: DURABLY journal `enrollmentStage = "bootstrap_sent"` and
                    // `pendingBootstrapInviteJson` BEFORE posting to mailbox so a crash after POST
                    // NEVER leaves owner stranded at `init` consuming the joiner's `joiner_offer`!
                    updatedMeta = updatedMeta.copy(
                        enrollmentStage = "bootstrap_sent",
                        pendingBootstrapInviteJson = inviteMsg.toString(),
                        pendingBootstrapInviteExpiresSecs = expires,
                        bootstrapIssuedAtSecs = nowSecs,
                        joinerBootstrapObserved = true,
                        acceptanceDecisionPayloadJson = "",
                    )
                    commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
                    postSignedMailbox(
                        "enroll-${updatedMeta.groupIdHex}-to-joiner",
                        inviteMsg,
                        strictOperatorUrl = strictOp,
                    )
                    updatedMeta = updatedMeta.copy(pendingBootstrapInviteJson = "")
                    stageSucceeded = true
                }
                "joiner_offer" -> {
                    // Audit Codex R12-H02: also accept cryptographically verified joiner_offer in `init`
                    // (self-healing if any legacy pre-R12 owner ever crashed between POST and stage commit!)
                    if (updatedMeta.enrollmentComplete ||
                        (updatedMeta.enrollmentStage != "bootstrap_sent" && updatedMeta.enrollmentStage != "init") ||
                        updatedMeta.peerOfferHex.isNotEmpty()
                    ) {
                        stageSucceeded = true
                        return@runCatching
                    }
                    val (peerMember, peerOffer, peerBindingObj) = try {
                        Triple(msg.getString("member"), msg.getString("offer"), msg.getJSONObject("binding"))
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Missing fields in joiner_offer", e)
                    }
                    val verifiedPeerMember = verifyGroupBinding(
                        updatedMeta.peerAccountIdHex,
                        peerStmt,
                        updatedMeta.groupIdHex,
                        peerOffer,
                        peerBindingObj,
                    )
                    if (verifiedPeerMember.isEmpty() || verifiedPeerMember != peerMember) {
                        terminalSkip = true
                        return@runCatching
                    }
                    updatedMeta = updatedMeta.copy(
                        peerMemberIdHex = verifiedPeerMember,
                        peerOfferHex = peerOffer,
                        peerBindingJson = peerBindingObj.toString(),
                        enrollmentStage = "offer_received",
                        pendingBootstrapInviteJson = "",
                        joinerBootstrapObserved = true,
                        acceptanceDecisionPayloadJson = "",
                    )
                    stageSucceeded = true
                }
                "joiner_ready" -> {
                    // Audit R5-H04/H05/M09 / Neon R5-H01 / Neon R11-H01 / Codex R12-M04:
                    // Parse & validate ALL nested delivery fields INSIDE MalformedMailboxFrameException boundary!
                    if (updatedMeta.enrollmentComplete || updatedMeta.membershipFinalizing) {
                        stageSucceeded = true
                        return@runCatching
                    }
                    if (updatedMeta.enrollmentStage != "inventory_sent" ||
                        updatedMeta.expectedInventoryDigest.isEmpty()
                    ) {
                        // Out-of-order relative to local stage — stop here and retry after inventory_sent!
                        return@runCatching
                    }
                    val readyProof: JSONObject
                    val ownerDeliveries: JSONArray
                    try {
                        readyProof = msg.getJSONObject("ready_proof")
                        ownerDeliveries = msg.optJSONArray("owner_deliveries") ?: JSONArray()
                        for (di in 0 until ownerDeliveries.length()) {
                            val d = ownerDeliveries.getJSONObject(di)
                            if (d.getString("private_item").isBlank()) {
                                throw MalformedMailboxFrameException("Empty private_item in owner_deliveries")
                            }
                        }
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Malformed nested fields in joiner_ready", e)
                    }
                    val joinerInvDigest = msg.optString("joiner_inv_digest", "")
                    val actualJoinerDigest = PlatformCrypto.sha256(
                        ownerDeliveries.toString().toByteArray(Charsets.UTF_8),
                    ).toHexLower()
                    if (joinerInvDigest != actualJoinerDigest) {
                        throw MalformedMailboxFrameException("Joiner inventory digest mismatch")
                    }
                    val readyTranscript = "haydn.ready.v3|${updatedMeta.groupIdHex}|${updatedMeta.peerMemberIdHex}|${updatedMeta.peerOfferHex}|${updatedMeta.freshOwnerOfferHex}|${updatedMeta.expectedInventoryDigest}|$joinerInvDigest"
                        .toByteArray(Charsets.UTF_8)
                    val (nonce, expSecs) = verifyPeerAsyncDeviceDocument(
                        peerAccountIdHex = updatedMeta.peerAccountIdHex,
                        peerLatestStmtJson = peerStmt,
                        docEnvObj = readyProof,
                        groupHex = updatedMeta.groupIdHex,
                        scopeLabel = "haydn.enroll.ready.v3",
                        transcriptBytes = readyTranscript,
                        maxLifetimeSecs = 7L * 86_400L,
                        treatExpiredAsMalformed = true,
                    )
                    if (nonce in updatedMeta.usedEnrollmentNonces || nonce in updatedMeta.usedReadinessNonces) {
                        stageSucceeded = true // Duplicate replay of already-processed ready frame
                        return@runCatching
                    }
                    updatedMeta = updatedMeta.copy(
                        usedEnrollmentNonces = pruneExpiredNonces(updatedMeta.usedEnrollmentNonces, nowSecsGlobal) + (nonce to expSecs),
                    )
                    joinerOwnerDeliveries = ownerDeliveries
                    verifiedJoinerReady = true
                    stageSucceeded = true
                }
                "era_finalized_ack" -> {
                    // Audit Codex R11-H03: authenticated peer confirmation stopping owner's era_finalized retransmits!
                    if (updatedMeta.joinerFinalizedAcked) {
                        stageSucceeded = true
                        return@runCatching
                    }
                    if (!updatedMeta.enrollmentComplete) {
                        return@runCatching
                    }
                    val ackProof = try {
                        msg.getJSONObject("ack_proof")
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Missing ack_proof in era_finalized_ack", e)
                    }
                    val ackTranscript = "haydn.finalized_ack.v1|${updatedMeta.groupIdHex}|${updatedMeta.peerMemberIdHex}|${updatedMeta.myMemberIdHex}"
                        .toByteArray(Charsets.UTF_8)
                    val (ackNonce, ackExp) = verifyPeerAsyncDeviceDocument(
                        peerAccountIdHex = updatedMeta.peerAccountIdHex,
                        peerLatestStmtJson = peerStmt,
                        docEnvObj = ackProof,
                        groupHex = updatedMeta.groupIdHex,
                        scopeLabel = "haydn.enroll.finalized_ack.v1",
                        transcriptBytes = ackTranscript,
                        maxLifetimeSecs = 7L * 86_400L,
                        treatExpiredAsMalformed = true,
                    )
                    updatedMeta = updatedMeta.copy(
                        joinerFinalizedAcked = true,
                        pendingFinalizedNotifyJson = "",
                        pendingInventoryDeliveryJson = "",
                        usedEnrollmentNonces = pruneExpiredNonces(updatedMeta.usedEnrollmentNonces, nowSecsGlobal) + (ackNonce to ackExp),
                    )
                    stageSucceeded = true
                }
                else -> {
                    terminalSkip = true
                }
            }
        }
        if (stepRes.isFailure) {
            val err = stepRes.exceptionOrNull()!!
            // Audit Codex R9-H04 / Neon R10-M02 / Neon R11-H01 / Codex R11-L11:
            // Skip ONLY explicit MalformedMailboxFrameException (produced strictly by frame decode/format/expiry checks);
            // NEVER skip SDK/response JSONException or transient network/convergence failures!
            if (err is MalformedMailboxFrameException) {
                updatedMeta = updatedMeta.copy(mailboxCursor = maxOf(updatedMeta.mailboxCursor, item.seq))
                continue
            }
            ownerMailboxErr = err
            break
        }
        if (stageSucceeded || terminalSkip) {
            updatedMeta = updatedMeta.copy(mailboxCursor = maxOf(updatedMeta.mailboxCursor, item.seq))
        } else {
            // Stage prerequisite not yet met — stop contiguous cursor progression here!
            break
        }
    }

    // Provision inventory & finalize membership under witnessed ApprovalMode::Journal (Audit R5-H04, H05, H06 / Neon R5-H01)
    if (!updatedMeta.enrollmentComplete &&
        updatedMeta.peerMemberIdHex.isNotEmpty() &&
        updatedMeta.peerOfferHex.isNotEmpty()
    ) {
        val strictMembers = setOf(updatedMeta.myMemberIdHex, updatedMeta.peerMemberIdHex)
        val needsInventory = updatedMeta.enrollmentStage == "offer_received" &&
            updatedMeta.pendingInventoryDeliveryJson.isNullOrBlank()

        if (needsInventory || verifiedJoinerReady) {
            val ownerSession = preFetchOwnerSession(updatedMeta.groupIdHex, strictOp)
            var peerInventoryDeliveries: JSONArray? = null
            var activePlanHex: String = updatedMeta.inventoryPlanHex
            var activePublishersList: List<String> = updatedMeta.expectedInventoryPublishers
            var mintedFreshOwnerOffer = updatedMeta.freshOwnerOfferHex
            var finalizedReady = false
            val journalPolicy = strictOwnerPolicy(
                expectedGroup = updatedMeta.groupIdHex,
                allowedMembers = strictMembers,
                expectedPublisherOrAuthor = updatedMeta.myMemberIdHex,
                allowedInventoryPublishers = strictMembers,
                expectedInventoryProducer = updatedMeta.myMemberIdHex,
            )
            CoppiceOwner.open(ownerCfg, ownerKs, journalPolicy).use { owner ->
                val epNs = endpointNs(updatedMeta.groupIdHex, updatedMeta.endpointAttempt)
                val epKs = CoppiceKeyStore(appContext, epNs)
                val epCfg = existingEndpointConfig(updatedMeta, epNs)
                val delivery = makeEndpointTransport(updatedMeta, relay, allowEgress = true, ownerSession = ownerSession)
                owner.openEndpoint(epCfg, epKs, delivery).use { ep ->
                    val members = JSONArray().put(updatedMeta.myMemberIdHex).put(updatedMeta.peerMemberIdHex)
                    if (needsInventory) {
                        // Audit R4-H09 / R5-H04 / R5-H06: persist immutable plan + expectedInventoryPublishers + ownerInventoryOpId ONCE!
                        if (activePlanHex.isEmpty() || activePublishersList.isEmpty() || updatedMeta.ownerInventoryOpId.isEmpty()) {
                            val plan = if (activePlanHex.isEmpty()) {
                                decodeOk(ep.call(JSONObject().put("op", "plan_inventory").put("members", members).toString().toByteArray()))
                            } else null
                            if (plan != null) {
                                activePlanHex = plan.getString("plan")
                                val publishersArr = plan.optJSONArray("publishers")
                                activePublishersList = buildList {
                                    if (publishersArr != null) {
                                        for (i in 0 until publishersArr.length()) add(publishersArr.getString(i))
                                    }
                                }
                            }
                            require(activePlanHex.isNotEmpty() && activePublishersList.isNotEmpty() && activePublishersList.all { it in strictMembers }) {
                                "Inventory plan publishers mismatch expected DM roster"
                            }
                            val opId = updatedMeta.ownerInventoryOpId.ifEmpty { PlatformCrypto.randomBytes(32).toHexLower() }
                            updatedMeta = updatedMeta.copy(
                                inventoryPlanHex = activePlanHex,
                                expectedInventoryPublishers = activePublishersList,
                                ownerInventoryOpId = opId,
                            )
                            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
                        }

                        val peerDeliveries = JSONArray()
                        val myPrivateItems = mutableListOf<String>()
                        var ownerProvisionDone = updatedMeta.myMemberIdHex !in activePublishersList
                        if (updatedMeta.myMemberIdHex in activePublishersList) {
                            val opId = updatedMeta.ownerInventoryOpId
                            // Audit R7-H04: query SDK `inventory_required_offers` and supply ONLY the exact required offers!
                            val reqMembers = updatedMeta.expectedOwnerDeliveryRecipients.ifEmpty {
                                val reqObj = decodeOk(
                                    ep.call(
                                        JSONObject()
                                            .put("op", "inventory_required_offers")
                                            .put("plan", activePlanHex)
                                            .put("publisher", updatedMeta.myMemberIdHex)
                                            .put("producer", updatedMeta.myMemberIdHex)
                                            .toString()
                                            .toByteArray(Charsets.UTF_8),
                                    ),
                                )
                                val arr = reqObj.getJSONArray("members")
                                (0 until arr.length()).map { arr.getString(it) }
                            }
                            require(reqMembers.isNotEmpty() && reqMembers.all { it in strictMembers }) {
                                "Invalid required offer roster for owner inventory provisioning"
                            }
                            val resolvedOwnerOffers = updatedMeta.expectedOwnerOffers.ifEmpty {
                                reqMembers.map { mid ->
                                    when (mid) {
                                        updatedMeta.myMemberIdHex -> updatedMeta.myOfferHex
                                        updatedMeta.peerMemberIdHex -> updatedMeta.peerOfferHex
                                        else -> error("Unexpected member $mid in owner required offers")
                                    }.also { require(it.isNotEmpty()) { "Missing offer for member $mid" } }
                                }
                            }
                            if (updatedMeta.expectedOwnerDeliveryRecipients != reqMembers ||
                                updatedMeta.expectedOwnerOffers != resolvedOwnerOffers
                            ) {
                                updatedMeta = updatedMeta.copy(
                                    expectedOwnerDeliveryRecipients = reqMembers,
                                    expectedOwnerOffers = resolvedOwnerOffers,
                                )
                                commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
                            }
                            val offers = JSONArray().apply { resolvedOwnerOffers.forEach { put(it) } }
                            val resumeCmd = JSONObject()
                                .put("op", "resume_inventory_operation")
                                .put("operation", opId)
                                .toString()
                                .toByteArray(Charsets.UTF_8)
                            val provOnceCmd = JSONObject()
                                .put("op", "provision_inventory_once")
                                .put("operation", opId)
                                .put("plan", activePlanHex)
                                .put("offers", offers)
                                .put("producer", updatedMeta.myMemberIdHex)
                                .put("tickets", 3)
                                .toString()
                                .toByteArray(Charsets.UTF_8)
                            // Audit Codex R10-L05: distinguish absent resume operation from storage_uncertain!
                            var provRes = try {
                                decodeOk(ep.call(resumeCmd))
                            } catch (cf: CoppiceFailure) {
                                if (cf.code == "storage_uncertain") throw cf
                                try {
                                    decodeOk(ep.call(provOnceCmd))
                                } catch (cf2: CoppiceFailure) {
                                    if (cf2.code == "storage_uncertain") throw cf2
                                    approveMatchingPendingJournalIntents(
                                        owner = owner,
                                        expectedGroup = updatedMeta.groupIdHex,
                                        expectedKind = "inventory",
                                        allowedMembers = strictMembers,
                                        expectedPublisher = updatedMeta.myMemberIdHex,
                                        expectedProducer = updatedMeta.myMemberIdHex,
                                        expectedPlanHex = activePlanHex,
                                        expectedTickets = 3,
                                    )
                                    decodeOk(ep.call(resumeCmd))
                                }
                            } catch (ce: CoppiceCommandError) {
                                if (ce.code == "storage_uncertain") throw ce
                                try {
                                    decodeOk(ep.call(provOnceCmd))
                                } catch (ce2: CoppiceCommandError) {
                                    if (ce2.code == "storage_uncertain") throw ce2
                                    approveMatchingPendingJournalIntents(
                                        owner = owner,
                                        expectedGroup = updatedMeta.groupIdHex,
                                        expectedKind = "inventory",
                                        allowedMembers = strictMembers,
                                        expectedPublisher = updatedMeta.myMemberIdHex,
                                        expectedProducer = updatedMeta.myMemberIdHex,
                                        expectedPlanHex = activePlanHex,
                                        expectedTickets = 3,
                                    )
                                    decodeOk(ep.call(resumeCmd))
                                }
                            }
                            var opObj = provRes.getJSONObject("operation")
                            if (!opObj.optBoolean("completed", false) || opObj.optBoolean("upload_pending", true)) {
                                approveMatchingPendingJournalIntents(
                                    owner = owner,
                                    expectedGroup = updatedMeta.groupIdHex,
                                    expectedKind = "inventory",
                                    allowedMembers = strictMembers,
                                    expectedPublisher = updatedMeta.myMemberIdHex,
                                    expectedProducer = updatedMeta.myMemberIdHex,
                                    expectedPlanHex = activePlanHex,
                                    expectedTickets = 3,
                                )
                                provRes = decodeOk(ep.call(resumeCmd))
                                opObj = provRes.getJSONObject("operation")
                            }
                            // Audit R7-M02: default `upload_pending` to true AND verify exact complete delivery coverage!
                            if (opObj.optBoolean("completed", false) && !opObj.optBoolean("upload_pending", true)) {
                                val deliveries = opObj.getJSONArray("deliveries")
                                val seenRecipients = mutableListOf<String>()
                                for (i in 0 until deliveries.length()) {
                                    val d = deliveries.getJSONObject(i)
                                    val recipient = d.getString("recipient")
                                    val privItem = d.getString("private_item")
                                    val reqHex = d.getString("request")
                                    seenRecipients += recipient
                                    if (recipient == updatedMeta.myMemberIdHex) {
                                        myPrivateItems += privItem
                                    } else if (recipient == updatedMeta.peerMemberIdHex) {
                                        peerDeliveries.put(
                                            JSONObject()
                                                .put("request", reqHex)
                                                .put("private_item", privItem),
                                        )
                                    } else {
                                        error("Unexpected inventory delivery recipient $recipient")
                                    }
                                }
                                require(
                                    seenRecipients.size == reqMembers.size &&
                                        seenRecipients.toSet() == reqMembers.toSet(),
                                ) {
                                    "Owner inventory deliveries incomplete or duplicate (got $seenRecipients vs $reqMembers)"
                                }
                                if (myPrivateItems.isNotEmpty()) {
                                    acceptAndVerifyEnrollments(ep, myPrivateItems)
                                }
                                decodeOk(ep.call("""{"op":"poll"}""".toByteArray()))
                                // Audit R5-H05: JoinRequest offers are single-use! Mint a FRESH offer AFTER accept_enrollment
                                // whenever the joiner also needs to publish inventory under this plan!
                                if (updatedMeta.peerMemberIdHex in activePublishersList) {
                                    mintedFreshOwnerOffer = decodeOk(ep.call("""{"op":"join_request"}""".toByteArray()))
                                        .getString("offer")
                                }
                                updatedMeta = updatedMeta.copy(
                                    completedInventoryPublishers = (updatedMeta.completedInventoryPublishers + updatedMeta.myMemberIdHex).distinct(),
                                    freshOwnerOfferHex = mintedFreshOwnerOffer,
                                )
                                ownerProvisionDone = true
                            }
                        }
                        if (ownerProvisionDone) {
                            peerInventoryDeliveries = peerDeliveries
                        }
                    }
                    if (verifiedJoinerReady) {
                        val expectedPubs = updatedMeta.expectedInventoryPublishers
                        val jDelivs = joinerOwnerDeliveries
                        val jPrivItems = buildList {
                            if (jDelivs != null) {
                                for (i in 0 until jDelivs.length()) {
                                    add(jDelivs.getJSONObject(i).getString("private_item"))
                                }
                            }
                        }
                        if (jPrivItems.isNotEmpty()) {
                            acceptAndVerifyEnrollments(ep, jPrivItems)
                            decodeOk(ep.call("""{"op":"poll"}""".toByteArray()))
                        }
                        val nextCompleted = if (updatedMeta.peerMemberIdHex in expectedPubs) {
                            (updatedMeta.completedInventoryPublishers + updatedMeta.peerMemberIdHex).distinct()
                        } else {
                            updatedMeta.completedInventoryPublishers
                        }
                        require(nextCompleted.containsAll(expectedPubs)) {
                            "Not all planned inventory publishers completed enrollment yet"
                        }
                        updatedMeta = updatedMeta.copy(
                            completedInventoryPublishers = nextCompleted,
                            membershipFinalizing = true,
                        )
                        // Audit R8-M05 / Codex R9-C01: persist durable `membershipFinalizing` intent BEFORE calling change_members.
                        // NEVER call `current_membership` before an era exists (authority requires a finalized certificate)!
                        // Instead:
                        // 1. Inspect `status.era` — only query `current_membership` if an era is already installed.
                        // 2. If not installed, check `pending_membership_intent` to resume an interrupted proposal cleanly,
                        //    otherwise execute initial `change_members` -> approve exact `approval_id` -> `resume_change`.
                        // 3. Verify installed roster via `current_membership` AFTER finalization completes!
                        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))

                        val epSt = decodeOk(ep.call("""{"op":"status"}""".toByteArray()))
                        val hasEstablishedEra = !epSt.isNull("era")
                        val alreadyInstalled = if (hasEstablishedEra) {
                            val curMem = decodeOk(ep.call("""{"op":"current_membership"}""".toByteArray()))
                            val curArr = curMem.optJSONArray("members")
                            val curSet = buildSet {
                                if (curArr != null) {
                                    for (i in 0 until curArr.length()) add(curArr.getString(i))
                                }
                            }
                            curSet == strictMembers
                        } else {
                            false
                        }
                        if (!alreadyInstalled) {
                            val pendingIntentResp = decodeOk(
                                ep.call("""{"op":"pending_membership_intent"}""".toByteArray()),
                            )
                            val existingIntent = if (pendingIntentResp.isNull("intent")) {
                                null
                            } else {
                                pendingIntentResp.optJSONObject("intent")
                            }
                            if (existingIntent != null) {
                                val intentApprovalId = existingIntent.getString("approval_id")
                                val intentArr = existingIntent.optJSONArray("members")
                                val intentSet = buildSet {
                                    if (intentArr != null) {
                                        for (i in 0 until intentArr.length()) add(intentArr.getString(i))
                                    }
                                }
                                require(intentSet == strictMembers) {
                                    "Pending membership intent roster mismatch ($intentSet vs $strictMembers)"
                                }
                                approveMatchingPendingJournalIntents(
                                    owner = owner,
                                    expectedGroup = updatedMeta.groupIdHex,
                                    expectedKind = "membership",
                                    allowedMembers = strictMembers,
                                    expectedPublisher = updatedMeta.myMemberIdHex,
                                    expectedProducer = updatedMeta.myMemberIdHex,
                                    exactApprovalId = intentApprovalId,
                                )
                                decodeOk(ep.call("""{"op":"resume_change"}""".toByteArray()))
                            } else {
                                val memCmd = JSONObject()
                                    .put("op", "change_members")
                                    .put("members", members)
                                    .put("policy", JSONObject().put("kind", "none"))
                                    .toString()
                                    .toByteArray(Charsets.UTF_8)
                                runCatching { decodeOk(ep.call(memCmd)) }.getOrElse {
                                    val pmObj = decodeOk(
                                        ep.call("""{"op":"pending_membership_approval"}""".toByteArray()),
                                    )
                                    val exactMembershipApprovalId = if (pmObj.isNull("approval_id")) {
                                        ""
                                    } else {
                                        pmObj.optString("approval_id", "")
                                    }.ifEmpty {
                                        error("Missing pending membership approval_id from endpoint")
                                    }
                                    approveMatchingPendingJournalIntents(
                                        owner = owner,
                                        expectedGroup = updatedMeta.groupIdHex,
                                        expectedKind = "membership",
                                        allowedMembers = strictMembers,
                                        expectedPublisher = updatedMeta.myMemberIdHex,
                                        expectedProducer = updatedMeta.myMemberIdHex,
                                        exactApprovalId = exactMembershipApprovalId,
                                    )
                                    decodeOk(ep.call("""{"op":"resume_change"}""".toByteArray()))
                                }
                            }
                            val postMem = decodeOk(ep.call("""{"op":"current_membership"}""".toByteArray()))
                            val postArr = postMem.optJSONArray("members")
                            val postSet = buildSet {
                                if (postArr != null) {
                                    for (i in 0 until postArr.length()) add(postArr.getString(i))
                                }
                            }
                            require(postSet == strictMembers) {
                                "Installed membership roster mismatch after finalization ($postSet vs $strictMembers)"
                            }
                        }
                        finalizedReady = true
                    }
                }
            }
            // Audit M-05 / R5-H05 / R5-H06: bind freshOwnerOffer, sign inv_proof, PERSIST pendingInventoryDeliveryJson
            // BEFORE postSignedMailbox so a crash never drops single-use deliveries!
            peerInventoryDeliveries?.let { peerDeliveries ->
                val myStmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
                val freshOwnerBindingJson = if (mintedFreshOwnerOffer.isNotEmpty()) {
                    bindGroupOffer(myStmtJson, updatedMeta.groupIdHex, mintedFreshOwnerOffer)
                } else ""
                val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
                val publishersCsv = activePublishersList.joinToString(",")
                val invDigest = PlatformCrypto.sha256(
                    "$activePlanHex|$publishersCsv|$mintedFreshOwnerOffer|$peerDeliveries".toByteArray(Charsets.UTF_8),
                ).toHexLower()
                val invTranscript = "haydn.inv.v3|${updatedMeta.groupIdHex}|$activePlanHex|$mintedFreshOwnerOffer|$invDigest"
                    .toByteArray(Charsets.UTF_8)
                val invProof = signAsyncDeviceDocument(
                    groupHex = updatedMeta.groupIdHex,
                    scopeLabel = "haydn.enroll.inventory.v3",
                    transcriptBytes = invTranscript,
                    expiresSecs = nowSecs + 7L * 86_400L,
                )
                val publishersJson = JSONArray().apply { activePublishersList.forEach { put(it) } }
                val deliveryMsg = JSONObject()
                    .put("step", "inventory_delivery")
                    .put("plan", activePlanHex)
                    .put("publishers", publishersJson)
                    .put("deliveries", peerDeliveries)
                    .put("fresh_owner_offer", mintedFreshOwnerOffer)
                    .put("fresh_owner_binding", if (freshOwnerBindingJson.isNotEmpty()) JSONObject(freshOwnerBindingJson) else JSONObject.NULL)
                    .put("inv_digest", invDigest)
                    .put("inv_proof", invProof)

                updatedMeta = updatedMeta.copy(
                    expectedInventoryDigest = invDigest,
                    freshOwnerOfferHex = mintedFreshOwnerOffer,
                    pendingInventoryDeliveryJson = deliveryMsg.toString(),
                )
                commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))

                postSignedMailbox(
                    "enroll-${updatedMeta.groupIdHex}-to-joiner",
                    deliveryMsg,
                    strictOperatorUrl = strictOp,
                )
                // Audit Codex R11-H03: RETAIN pendingInventoryDeliveryJson + lastInventorySentAtSecs until
                // joiner replies & owner finalizes, so >7-day offline joiners converge cleanly!
                updatedMeta = updatedMeta.copy(
                    enrollmentStage = "inventory_sent",
                    pendingInventoryDeliveryJson = deliveryMsg.toString(),
                    lastInventorySentAtSecs = nowSecs,
                )
            }
            if (finalizedReady) {
                // Audit R5-H06 / R8-M05 / Codex R11-H03: persist `finalized_pending_notify` & clear `membershipFinalizing`
                // BEFORE posting `era_finalized`, and track `lastFinalizedSentAtSecs` + `joinerFinalizedAcked = false`
                // so owner retransmits until joiner acknowledges!
                updatedMeta = updatedMeta.copy(
                    enrollmentStage = "finalized_pending_notify",
                    membershipFinalizing = false,
                    pendingInventoryDeliveryJson = "",
                )
                commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))

                val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
                val finTranscript = "haydn.finalized.v2|${updatedMeta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.peerMemberIdHex}"
                    .toByteArray(Charsets.UTF_8)
                val finProof = signAsyncDeviceDocument(
                    groupHex = updatedMeta.groupIdHex,
                    scopeLabel = "haydn.enroll.finalized.v2",
                    transcriptBytes = finTranscript,
                    expiresSecs = nowSecs + 7L * 86_400L,
                )
                val finMsg = JSONObject()
                    .put("step", "era_finalized")
                    .put("fin_proof", finProof)
                postSignedMailbox(
                    "enroll-${updatedMeta.groupIdHex}-to-joiner",
                    finMsg,
                    strictOperatorUrl = strictOp,
                )
                updatedMeta = updatedMeta.copy(
                    enrollmentComplete = true,
                    enrollmentStage = "complete",
                    pendingFinalizedNotifyJson = finMsg.toString(),
                    lastFinalizedSentAtSecs = nowSecs,
                    joinerFinalizedAcked = false,
                )
            }
        }
    }

    val updatedConvos = if (updatedMeta.enrollmentComplete) {
        bundle.appState.conversations.map { c ->
            if (c.id == meta.groupIdHex) c.copy(isLocalCoppiceBacked = true) else c
        }
    } else {
        bundle.appState.conversations
    }
    val activeNow = updatedConvos.firstOrNull { it.id == bundle.appState.activeConversationId }
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta),
            appState = bundle.appState.copy(
                conversations = updatedConvos,
                realCoppiceEncryptionActive = activeNow?.isLocalCoppiceBacked == true,
            ),
        ),
    )
    if (ownerMailboxErr != null) throw ownerMailboxErr!!
}

/**
 * Audit C-02, R2-H03, M-06, R4-H09, R5-H04: paginate pending `"intents"` inside `CoppiceOwner`'s witnessed journal and
 * explicitly call `decide_approval` ONLY for the EXACT cryptographically verified intent:
 * - For `"inventory"`: non-empty subset of `allowedMembers` AND verified against `expectedPlanHex`, `expectedPublisher`,
 *   `expectedProducer`, `expectedTickets` via SDK `verify_inventory_assignment` (handles 2-member singleton slots!).
 * - For `"membership"`: exact roster `allowedMembers` AND matched strictly against `exactApprovalId`.
 */
internal fun AndroidHaydnBetaController.approveMatchingPendingJournalIntents(
    owner: CoppiceOwner,
    expectedGroup: String,
    expectedKind: String,
    allowedMembers: Set<String>,
    expectedPublisher: String,
    expectedProducer: String,
    expectedPlanHex: String? = null,
    expectedTickets: Int = 3,
    exactApprovalId: String? = null,
) {
    var afterCursor: String? = null
    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    var pages = 0
    while (pages < 16) {
        pages++
        val req = JSONObject().put("op", "pending_approvals").put("limit", 16)
        if (afterCursor != null) req.put("after", afterCursor)
        val reply = decodeOk(owner.call(req.toString().toByteArray(Charsets.UTF_8)))
        val intents = reply.optJSONArray("intents") ?: break
        for (i in 0 until intents.length()) {
            val item = intents.getJSONObject(i)
            if (item.optString("group") != expectedGroup || item.optString("kind") != expectedKind) continue
            val approvalId = item.getString("approval_id")
            if (exactApprovalId != null && approvalId != exactApprovalId) continue
            val actor = if (expectedKind == "inventory") item.optString("publisher") else item.optString("author")
            if (actor != expectedPublisher) continue
            val mArr = item.optJSONArray("members") ?: continue
            val memberSet = (0 until mArr.length()).map { mArr.getString(it) }.toSet()
            val membersOk = if (expectedKind == "inventory") {
                mArr.length() in 1..allowedMembers.size &&
                    memberSet.size == mArr.length() &&
                    memberSet.all { it in allowedMembers }
            } else {
                mArr.length() == allowedMembers.size && memberSet == allowedMembers
            }
            if (!membersOk) continue
            if (expectedKind == "inventory") {
                val reqHex = item.optString("request", "")
                if (expectedPlanHex.isNullOrEmpty() || reqHex.isEmpty()) continue
                val verifiedId = runCatching {
                    decodeOk(
                        CoppiceIdentity.call(
                            JSONObject()
                                .put("op", "verify_inventory_assignment")
                                .put("plan", expectedPlanHex)
                                .put("group", expectedGroup)
                                .put("publisher", expectedPublisher)
                                .put("producer", expectedProducer)
                                .put("tickets", expectedTickets)
                                .put("request", reqHex)
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        ),
                    ).getString("approval_id")
                }.getOrNull()
                if (verifiedId != approvalId) continue
            } else if (expectedKind == "membership") {
                if (exactApprovalId.isNullOrEmpty()) continue
                val pol = item.optJSONObject("policy")?.optString("kind")
                if (pol != "none" || item.optBoolean("compaction", false)) continue
            }
            decodeOk(
                owner.call(
                    JSONObject()
                        .put("op", "decide_approval")
                        .put("approval_id", approvalId)
                        .put("allow", true)
                        .put("expires", nowSecs + 120L)
                        .put("pending_only", true)
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                ),
            )
            return
        }
        val next = if (reply.isNull("next")) null else reply.optString("next", "").ifEmpty { null }
        if (next == null) break
        afterCursor = next
    }
}

/** Whether the chat has exactly its two members, after reading what is new. */
private fun AndroidHaydnBetaController.isSetUp(ep: CoppiceEndpoint, meta: ConversationCryptoMeta): Boolean {
    decodeOk(ep.call("""{"op":"sync"}""".toByteArray()))
    if (decodeOk(ep.call("""{"op":"status"}""".toByteArray())).isNull("era")) return false
    val members = decodeOk(ep.call("""{"op":"current_membership"}""".toByteArray())).getJSONArray("members")
    return (0 until members.length()).map { members.getString(it) }.toSet() == setOf(meta.myMemberIdHex, meta.peerMemberIdHex)
}

internal suspend fun AndroidHaydnBetaController.advanceJoinerEnrollment(meta: ConversationCryptoMeta) {
    if (cachedEndpointKey?.groupIdHex == meta.groupIdHex) {
        closeCachedEndpoint()
    }
    val relay = relayClient()
    val strictOp = meta.originOperatorUrl.ifEmpty { null }
    var updatedMeta = meta
    val myStmtJson = bundle.myLatestStatementJson ?: return
    val ownerStmtJson = bundle.peerStatementsJson[meta.peerAccountIdHex] ?: return
    val serverId = meta.serverIdHex.ifEmpty { serverIdForOperator(meta.originOperatorUrl) }
    val nowSecsGlobal = PlatformCrypto.nowEpochMillis() / 1000L

    // Audit R4-H10 / Neon R5-M03 / R7-H02 / Codex R14-H03: post bootstrap_request if bootstrap_pending OR renew
    // if >55 min old while still waiting. Keep renewal failures non-fatal to incoming mailbox polling below so
    // an already-arrived `bootstrap_invite` is ALWAYS processed even if outbound renewal transiently fails!
    var bootstrapRenewalErr: Throwable? = null
    val needsBootstrapPost = updatedMeta.enrollmentStage == "bootstrap_pending" ||
        (updatedMeta.enrollmentStage == "bootstrap_sent" &&
            updatedMeta.bootstrapSentAtSecs > 0L &&
            nowSecsGlobal - updatedMeta.bootstrapSentAtSecs >= 3300L &&
            updatedMeta.bootstrapCreated)
    if (needsBootstrapPost) {
        runCatching {
            val bsNs = bootstrapNs(meta.groupIdHex, updatedMeta.bootstrapAttempt)
            val bsKs = CoppiceKeyStore(appContext, bsNs)
            val bsCfg = JSONObject()
                .put("version", 1)
                .put("path", bootstrapPath(meta.groupIdHex, updatedMeta.bootstrapAttempt).absolutePath)
                .put("namespace", bsNs)
                .put("mode", JSONObject().put("kind", "existing"))
                .toString()
                .toByteArray(Charsets.UTF_8)
            val requestHex = CoppiceBootstrap.open(bsCfg, bsKs).use { bs ->
                decodeOk(bs.call("""{"op":"status"}""".toByteArray())).getString("request")
            }
            val bsExpires = nowSecsGlobal + 3600L
            val bsScope = PlatformCrypto.sha256("haydn.bootstrap.v1|${meta.groupIdHex}|${meta.ownerPublicKeyHex}".toByteArray(Charsets.UTF_8))
            val bsBinding = bindBootstrapRequest(meta.groupIdHex, meta.ownerPublicKeyHex, requestHex, bsScope, bsExpires)
            postSignedMailbox(
                "enroll-${meta.groupIdHex}-to-owner",
                JSONObject()
                    .put("step", "bootstrap_request")
                    .put("account", bundle.appState.meAccountIdHex)
                    .put("request", requestHex)
                    .put("expires", bsExpires)
                    .put("bootstrap_binding", bsBinding),
                strictOperatorUrl = strictOp,
                replaceKey = "bootstrap_request",
            )
            updatedMeta = updatedMeta.copy(
                enrollmentStage = "bootstrap_sent",
                bootstrapSentAtSecs = nowSecsGlobal,
            )
            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
        }.onFailure { err ->
            bootstrapRenewalErr = err
        }
    }

    val retransmitIntervalSecs = 6L * 3600L // Audit Codex R11-H03: periodic retransmit well inside 7d mailbox TTL

    // Audit Codex R11-H03 / R12-M03: replay any pending era_finalized_ack with a FRESHLY signed 7d ack_proof!
    if (updatedMeta.pendingFinalizedAckJson.isNotEmpty()) {
        val ackNow = PlatformCrypto.nowEpochMillis() / 1000L
        val ackTranscript = "haydn.finalized_ack.v1|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.peerMemberIdHex}"
            .toByteArray(Charsets.UTF_8)
        val freshAckProof = signAsyncDeviceDocument(
            groupHex = meta.groupIdHex,
            scopeLabel = "haydn.enroll.finalized_ack.v1",
            transcriptBytes = ackTranscript,
            expiresSecs = ackNow + 7L * 86_400L,
        )
        val freshAckMsg = JSONObject().put("step", "era_finalized_ack").put("ack_proof", freshAckProof)
        postSignedMailbox(
            "enroll-${meta.groupIdHex}-to-owner",
            freshAckMsg,
            strictOperatorUrl = strictOp,
        )
        updatedMeta = updatedMeta.copy(pendingFinalizedAckJson = "")
        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
        if (updatedMeta.enrollmentComplete) return
    }

    // Audit Neon R9-M01 / Codex R11-H03: send OR periodically retransmit persisted `joiner_offer`
    // while awaiting owner's `inventory_delivery` so an owner offline > 7 days still converges cleanly!
    if ((updatedMeta.enrollmentStage == "offer_pending_send" ||
            (updatedMeta.enrollmentStage == "offer_sent" &&
                nowSecsGlobal - updatedMeta.lastOfferSentAtSecs >= retransmitIntervalSecs)) &&
        updatedMeta.myMemberIdHex.isNotEmpty() &&
        updatedMeta.myOfferHex.isNotEmpty() &&
        updatedMeta.myBindingJson.isNotEmpty()
    ) {
        postSignedMailbox(
            "enroll-${meta.groupIdHex}-to-owner",
            JSONObject()
                .put("step", "joiner_offer")
                .put("member", updatedMeta.myMemberIdHex)
                .put("offer", updatedMeta.myOfferHex)
                .put("binding", JSONObject(updatedMeta.myBindingJson)),
            strictOperatorUrl = strictOp,
        )
        updatedMeta = updatedMeta.copy(
            enrollmentStage = "offer_sent",
            lastOfferSentAtSecs = nowSecsGlobal,
        )
        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
    }

    // Audit R5-H06 / Codex R11-H03: send OR periodically retransmit persisted `pendingJoinerReadyJson`
    // (refreshing `ready_proof` expiry!) until joiner activates — NEVER discarding it on initial POST!
    if (!updatedMeta.pendingJoinerReadyJson.isNullOrBlank() &&
        !updatedMeta.enrollmentComplete &&
        (updatedMeta.enrollmentStage != "inventory_sent" ||
            nowSecsGlobal - updatedMeta.lastReadySentAtSecs >= retransmitIntervalSecs)
    ) {
        val baseReady = JSONObject(updatedMeta.pendingJoinerReadyJson)
        val freshNow = PlatformCrypto.nowEpochMillis() / 1000L
        val joinerInvDigest = baseReady.optString("joiner_inv_digest", "")
        val readyTranscript = "haydn.ready.v3|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.myOfferHex}|${updatedMeta.freshOwnerOfferHex}|${updatedMeta.expectedInventoryDigest}|$joinerInvDigest"
            .toByteArray(Charsets.UTF_8)
        val refreshedReadyProof = signAsyncDeviceDocument(
            groupHex = meta.groupIdHex,
            scopeLabel = "haydn.enroll.ready.v3",
            transcriptBytes = readyTranscript,
            expiresSecs = freshNow + 7L * 86_400L,
        )
        baseReady.put("ready_proof", refreshedReadyProof)
        postSignedMailbox(
            "enroll-${meta.groupIdHex}-to-owner",
            baseReady,
            strictOperatorUrl = strictOp,
        )
        updatedMeta = updatedMeta.copy(
            enrollmentStage = "inventory_sent",
            pendingJoinerReadyJson = baseReady.toString(),
            lastReadySentAtSecs = freshNow,
        )
        commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
    }

    // Audit Codex R11-H03: passive endpoint era convergence check when in `inventory_sent` — if owner already
    // finalized the era on delivery even after an `era_finalized` mailbox expired, converge immediately!
    if (updatedMeta.enrollmentStage == "inventory_sent" && !updatedMeta.enrollmentComplete) {
        val converged = runCatching {
            val ownerSession = preFetchOwnerSession(meta.groupIdHex, strictOp)
            val epNs = endpointNs(meta.groupIdHex, updatedMeta.endpointAttempt)
            val epKs = CoppiceKeyStore(appContext, epNs)
            val epCfg = existingEndpointConfig(updatedMeta, epNs)
            val transport = makeEndpointTransport(updatedMeta, relay, allowEgress = true, ownerSession = ownerSession)
            CoppiceEndpoint.open(epCfg, epKs, transport).use { isSetUp(it, updatedMeta) }
        }.getOrDefault(false)
        if (converged) {
            val ackNow = PlatformCrypto.nowEpochMillis() / 1000L
            val ackTranscript = "haydn.finalized_ack.v1|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.peerMemberIdHex}"
                .toByteArray(Charsets.UTF_8)
            val ackProof = signAsyncDeviceDocument(
                groupHex = meta.groupIdHex,
                scopeLabel = "haydn.enroll.finalized_ack.v1",
                transcriptBytes = ackTranscript,
                expiresSecs = ackNow + 7L * 86_400L,
            )
            val ackMsg = JSONObject().put("step", "era_finalized_ack").put("ack_proof", ackProof)
            updatedMeta = updatedMeta.copy(
                enrollmentComplete = true,
                enrollmentStage = "complete",
                pendingJoinerReadyJson = "",
                pendingFinalizedAckJson = ackMsg.toString(),
            )
            val updatedConvos = bundle.appState.conversations.map { c ->
                if (c.id == meta.groupIdHex) c.copy(isLocalCoppiceBacked = true) else c
            }
            val activeNow = updatedConvos.firstOrNull { it.id == bundle.appState.activeConversationId }
            commitBundle(
                bundle.copy(
                    conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta),
                    appState = bundle.appState.copy(
                        conversations = updatedConvos,
                        realCoppiceEncryptionActive = activeNow?.isLocalCoppiceBacked == true,
                    ),
                ),
            )
            runCatching {
                postSignedMailbox("enroll-${meta.groupIdHex}-to-owner", ackMsg, strictOperatorUrl = strictOp)
                updatedMeta = updatedMeta.copy(pendingFinalizedAckJson = "")
                commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
            }
            return
        }
    }

    // Helper for joiner provisioning using stable `joinerInventoryOpId` + exact SDK `inventory_required_offers` (`R5-H04/H05/H06`, `R7-H04`, `R7-M02`)
    suspend fun tryCompleteJoinerProvisioning() {
        if (updatedMeta.enrollmentStage != "inventory_provisioning" ||
            updatedMeta.inventoryPlanHex.isEmpty()
        ) {
            return
        }
        val opId = updatedMeta.joinerInventoryOpId.ifEmpty {
            val minted = PlatformCrypto.randomBytes(32).toHexLower()
            updatedMeta = updatedMeta.copy(joinerInventoryOpId = minted)
            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
            minted
        }
        val ownerSession = preFetchOwnerSession(meta.groupIdHex, strictOp)
        val epNs = endpointNs(meta.groupIdHex, updatedMeta.endpointAttempt)
        val epKs = CoppiceKeyStore(appContext, epNs)
        val epCfg = existingEndpointConfig(updatedMeta, epNs)
        val transport = makeEndpointTransport(updatedMeta, relay, allowEgress = true, ownerSession = ownerSession)
        val strictMembers = setOf(updatedMeta.myMemberIdHex, updatedMeta.peerMemberIdHex)
        var resolvedReqMembers = updatedMeta.expectedJoinerDeliveryRecipients
        var resolvedJoinerOffers = updatedMeta.expectedJoinerOffers
        // Audit Codex R9-H04: propagate genuine native/network failures instead of collapsing them into null!
        val ownerDeliveriesOrNull: JSONArray? = try {
            CoppiceEndpoint.open(epCfg, epKs, transport).use { ep ->
                if (resolvedReqMembers.isEmpty()) {
                    val reqObj = decodeOk(
                        ep.call(
                            JSONObject()
                                .put("op", "inventory_required_offers")
                                .put("plan", updatedMeta.inventoryPlanHex)
                                .put("publisher", updatedMeta.myMemberIdHex)
                                .put("producer", updatedMeta.peerMemberIdHex)
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        ),
                    )
                    val arr = reqObj.getJSONArray("members")
                    resolvedReqMembers = (0 until arr.length()).map { arr.getString(it) }
                }
                require(resolvedReqMembers.isNotEmpty() && resolvedReqMembers.all { it in strictMembers }) {
                    "Invalid required offer roster for joiner inventory provisioning"
                }
                if (resolvedJoinerOffers.isEmpty()) {
                    resolvedJoinerOffers = resolvedReqMembers.map { mid ->
                        when (mid) {
                            updatedMeta.peerMemberIdHex -> updatedMeta.freshOwnerOfferHex
                            updatedMeta.myMemberIdHex -> updatedMeta.freshJoinerOfferHex
                            else -> error("Unexpected member $mid in joiner required offers")
                        }.also { require(it.isNotEmpty()) { "Missing fresh offer for member $mid" } }
                    }
                }
                val offers = JSONArray().apply { resolvedJoinerOffers.forEach { put(it) } }
                val resumeCmd = JSONObject()
                    .put("op", "resume_inventory_operation")
                    .put("operation", opId)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                val provOnceCmd = JSONObject()
                    .put("op", "provision_inventory_once")
                    .put("operation", opId)
                    .put("plan", updatedMeta.inventoryPlanHex)
                    .put("offers", offers)
                    .put("producer", updatedMeta.peerMemberIdHex)
                    .put("tickets", 3)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                // Audit Codex R10-L05: propagate storage_uncertain instead of blindly calling provision_inventory_once!
                val provRes = try {
                    decodeOk(ep.call(resumeCmd))
                } catch (cf: CoppiceFailure) {
                    if (cf.code == "storage_uncertain") throw cf
                    decodeOk(ep.call(provOnceCmd))
                } catch (ce: CoppiceCommandError) {
                    if (ce.code == "storage_uncertain") throw ce
                    decodeOk(ep.call(provOnceCmd))
                }
                val opObj = provRes.getJSONObject("operation")
                // Audit R7-M02: default `upload_pending` to true AND verify exact complete delivery coverage!
                if (!opObj.optBoolean("completed", false) || opObj.optBoolean("upload_pending", true)) return@use null
                val deliveries = opObj.getJSONArray("deliveries")
                val myPrivItems = mutableListOf<String>()
                val ownerDelivs = JSONArray()
                val seenRecipients = mutableListOf<String>()
                for (i in 0 until deliveries.length()) {
                    val d = deliveries.getJSONObject(i)
                    val recipient = d.getString("recipient")
                    val privItem = d.getString("private_item")
                    val reqHex = d.getString("request")
                    seenRecipients += recipient
                    if (recipient == updatedMeta.myMemberIdHex) {
                        myPrivItems += privItem
                    } else if (recipient == updatedMeta.peerMemberIdHex) {
                        ownerDelivs.put(
                            JSONObject()
                                .put("request", reqHex)
                                .put("private_item", privItem),
                        )
                    } else {
                        error("Unexpected joiner inventory delivery recipient $recipient")
                    }
                }
                require(
                    seenRecipients.size == resolvedReqMembers.size &&
                        seenRecipients.toSet() == resolvedReqMembers.toSet(),
                ) {
                    "Joiner inventory deliveries incomplete or duplicate (got $seenRecipients vs $resolvedReqMembers)"
                }
                if (myPrivItems.isNotEmpty()) {
                    acceptAndVerifyEnrollments(ep, myPrivItems)
                }
                decodeOk(ep.call("""{"op":"poll"}""".toByteArray()))
                ownerDelivs
            }
        } finally {
            if (resolvedReqMembers != updatedMeta.expectedJoinerDeliveryRecipients ||
                resolvedJoinerOffers != updatedMeta.expectedJoinerOffers
            ) {
                updatedMeta = updatedMeta.copy(
                    expectedJoinerDeliveryRecipients = resolvedReqMembers,
                    expectedJoinerOffers = resolvedJoinerOffers,
                )
                runCatching {
                    commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
                }
            }
        }

        if (ownerDeliveriesOrNull != null) {
            val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
            val joinerInvDigest = PlatformCrypto.sha256(ownerDeliveriesOrNull.toString().toByteArray(Charsets.UTF_8)).toHexLower()
            val readyTranscript = "haydn.ready.v3|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.myOfferHex}|${updatedMeta.freshOwnerOfferHex}|${updatedMeta.expectedInventoryDigest}|$joinerInvDigest"
                .toByteArray(Charsets.UTF_8)
            val readyProof = signAsyncDeviceDocument(
                groupHex = meta.groupIdHex,
                scopeLabel = "haydn.enroll.ready.v3",
                transcriptBytes = readyTranscript,
                expiresSecs = nowSecs + 7L * 86_400L,
            )
            val readyMsg = JSONObject()
                .put("step", "joiner_ready")
                .put("owner_deliveries", ownerDeliveriesOrNull)
                .put("joiner_inv_digest", joinerInvDigest)
                .put("ready_proof", readyProof)
            // Audit R5-H06: persist pendingJoinerReadyJson BEFORE postSignedMailbox!
            updatedMeta = updatedMeta.copy(pendingJoinerReadyJson = readyMsg.toString())
            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))

            postSignedMailbox(
                "enroll-${meta.groupIdHex}-to-owner",
                readyMsg,
                strictOperatorUrl = strictOp,
            )
            // Audit Codex R11-H03: RETAIN pendingJoinerReadyJson + lastReadySentAtSecs until era_finalized!
            updatedMeta = updatedMeta.copy(
                enrollmentStage = "inventory_sent",
                pendingJoinerReadyJson = readyMsg.toString(),
                lastReadySentAtSecs = nowSecs,
            )
            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
        }
    }

    tryCompleteJoinerProvisioning()

    // Audit R7-M07: propagate mailbox polling failures so syncNow() records "joiner enrollment" in syncIssues!
    val items = pollSignedMailbox(
        "enroll-${meta.groupIdHex}-to-joiner",
        updatedMeta.mailboxCursor,
        strictOperatorUrl = strictOp,
    )
    if (items.isEmpty()) {
        if (bootstrapRenewalErr != null &&
            (updatedMeta.enrollmentStage == "bootstrap_pending" || updatedMeta.enrollmentStage == "bootstrap_sent")
        ) {
            throw bootstrapRenewalErr!!
        }
        return
    }

    readSetupRecords(updatedMeta)

    // Audit R8-M06 / Codex R9-H04 / Neon R9-M01: advance joiner mailboxCursor through ONE outer contiguous
    // location ONLY after durable stage completion, STOP at first retryable failure, and NEVER skip failed records!
    var joinerMailboxErr: Throwable? = null
    for (item in items.sortedBy { it.seq }) {
        var stageOk = false
        var terminalSkip = false
        val stepRes = runCatching {
            val msg = decodeMailboxFrameJson(item.payloadB64)
            when (msg.optString("step")) {
                "bootstrap_invite" -> {
                    if (updatedMeta.enrollmentStage != "bootstrap_sent" &&
                        updatedMeta.enrollmentStage != "bootstrap_pending"
                    ) {
                        stageOk = true
                        return@runCatching
                    }
                    val inviteHex = try {
                        msg.getString("invite")
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Missing invite in bootstrap_invite", e)
                    }
                    val inviteExpiresSecs = msg.optLong("expires", 0L)
                    val nowSec = PlatformCrypto.nowEpochMillis() / 1000L
                    // Audit Codex R10-H04 / R11: check BOTH SQLite file AND CoppiceKeyStore slot for existing endpoint!
                    if (inviteExpiresSecs > 0L && nowSec >= inviteExpiresSecs) {
                        val checkEpNs = endpointNs(meta.groupIdHex, updatedMeta.endpointAttempt)
                        val checkEpFile = endpointPath(meta.groupIdHex, updatedMeta.endpointAttempt)
                        val checkEpKs = CoppiceKeyStore(appContext, checkEpNs)
                        val hasAcceptedEndpoint = checkEpFile.exists() ||
                            (checkEpKs.read("$checkEpNs/endpoint-v1")?.also { it.fill(0) } != null)
                        if (!hasAcceptedEndpoint) {
                            updatedMeta = updatedMeta.copy(
                                enrollmentStage = "bootstrap_pending",
                                bootstrapSentAtSecs = 0L,
                            )
                            stageOk = true
                            return@runCatching
                        }
                    }
                    val ownerSession = preFetchOwnerSession(meta.groupIdHex, strictOp)
                    val bsNs = bootstrapNs(meta.groupIdHex, updatedMeta.bootstrapAttempt)
                    val bsKs = CoppiceKeyStore(appContext, bsNs)
                    val bsCfg = JSONObject()
                        .put("version", 1)
                        .put("path", bootstrapPath(meta.groupIdHex, updatedMeta.bootstrapAttempt).absolutePath)
                        .put("namespace", bsNs)
                        .put("mode", JSONObject().put("kind", "existing"))
                        .toString()
                        .toByteArray(Charsets.UTF_8)

                    val transport = makeEndpointTransport(updatedMeta, relay, allowEgress = true, ownerSession = ownerSession)
                    var resolvedEpAttempt = updatedMeta.endpointAttempt
                    var myMember = updatedMeta.myMemberIdHex
                    var myOffer = updatedMeta.myOfferHex
                    var epReady = false
                    var acceptedBootstrapPair: Pair<String, String>? = null
                    for (step in 0 until 8) {
                        val epNs = endpointNs(meta.groupIdHex, resolvedEpAttempt)
                        val epKs = CoppiceKeyStore(appContext, epNs)
                        val epFile = endpointPath(meta.groupIdHex, resolvedEpAttempt)
                        val epMetaView = updatedMeta.copy(endpointAttempt = resolvedEpAttempt)
                        val existingCfg = existingEndpointConfig(epMetaView, epNs)
                        val epExists = epFile.exists() || (epKs.read("$epNs/endpoint-v1")?.also { it.fill(0) } != null)

                        if (!epExists) {
                            val (bsOwnerContact, bsSecret) = acceptedBootstrapPair ?: try {
                                CoppiceBootstrap.open(bsCfg, bsKs).use { bs ->
                                    val accepted = decodeOk(
                                        bs.call(
                                            JSONObject().put("op", "accept").put("invite", inviteHex).put("now", nowSec)
                                                .toString().toByteArray(),
                                        ),
                                    )
                                    accepted.getString("owner_contact") to accepted.getString("bootstrap")
                                }
                            } catch (ce: CoppiceCommandError) {
                                if (ce.code == "unauthorized" && inviteExpiresSecs > 0L && nowSec >= inviteExpiresSecs) {
                                    updatedMeta = updatedMeta.copy(
                                        enrollmentStage = "bootstrap_pending",
                                        bootstrapSentAtSecs = 0L,
                                    )
                                    stageOk = true
                                    return@runCatching
                                }
                                throw ce
                            }.also { acceptedBootstrapPair = it }
                            val audience = directAudienceJson(bundle.appState.meAccountIdHex, meta.peerAccountIdHex)
                            val createCfg = JSONObject()
                                .put("version", 1)
                                .put("path", epFile.absolutePath)
                                .put("namespace", epNs)
                                .put("server", serverId)
                                .put("owner_contact", bsOwnerContact)
                                .put(
                                    "mode",
                                    JSONObject()
                                        .put("kind", "create")
                                        .put("bootstrap", bsSecret)
                                        .put("audience", audience),
                                )
                                .toString()
                                .toByteArray(Charsets.UTF_8)
                            try {
                                CoppiceEndpoint.open(createCfg, epKs, transport).use { ep ->
                                    decodeOk(ep.call("""{"op":"status"}""".toByteArray()))
                                }
                            } catch (cf: CoppiceFailure) {
                                if (cf.code != "conflict") throw cf
                            }
                        }

                        try {
                            CoppiceEndpoint.open(existingCfg, epKs, transport).use { ep ->
                                val st = decodeOk(ep.call("""{"op":"status"}""".toByteArray()))
                                require(st.optString("group", "") == meta.groupIdHex) {
                                    "Joiner endpoint group mismatch"
                                }
                                if (myMember.isEmpty()) myMember = st.getString("member")
                                if (myOffer.isEmpty()) {
                                    myOffer = decodeOk(ep.call("""{"op":"join_request"}""".toByteArray())).getString("offer")
                                }
                            }
                            epReady = true
                            break
                        } catch (cf: CoppiceFailure) {
                            if (cf.code == "storage_uncertain") throw cf
                            if (cf.code == "unauthorized" || cf.code == "invalid_state" || cf.code == "malformed") {
                                resolvedEpAttempt++
                            } else {
                                throw cf
                            }
                        }
                    }
                    require(epReady) { "Failed to create & validate joiner native endpoint" }
                    val myBinding = updatedMeta.myBindingJson.ifEmpty {
                        bindGroupOffer(myStmtJson, meta.groupIdHex, myOffer)
                    }
                    // Audit Neon R9-M01: persist (myMemberIdHex, myOfferHex, myBindingJson, endpointAttempt,
                    // enrollmentStage = "offer_pending_send") BEFORE posting joiner_offer!
                    updatedMeta = updatedMeta.copy(
                        myMemberIdHex = myMember,
                        myOfferHex = myOffer,
                        myBindingJson = myBinding,
                        endpointAttempt = resolvedEpAttempt,
                        enrollmentStage = "offer_pending_send",
                        bootstrapCreated = false,
                    )
                    commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))

                    postSignedMailbox(
                        "enroll-${meta.groupIdHex}-to-owner",
                        JSONObject()
                            .put("step", "joiner_offer")
                            .put("member", myMember)
                            .put("offer", myOffer)
                            .put("binding", JSONObject(myBinding)),
                        strictOperatorUrl = strictOp,
                    )
                    updatedMeta = updatedMeta.copy(
                        enrollmentStage = "offer_sent",
                        lastOfferSentAtSecs = PlatformCrypto.nowEpochMillis() / 1000L,
                    )
                    commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
                    runCatching {
                        CoppiceBootstrap.open(bsCfg, bsKs).use { bs ->
                            decodeOk(bs.call("""{"op":"retire"}""".toByteArray()))
                        }
                    }
                    stageOk = true
                }
                "inventory_delivery" -> {
                    // Audit R5-H04/H05/H06/M09 / Neon R5-H01: verify inv_proof, verify freshOwnerOffer binding,
                    // accept via `accept_enrollment` + `enrollment_received`, mint freshJoinerOffer, and provision!
                    if (updatedMeta.enrollmentStage == "inventory_provisioning" ||
                        updatedMeta.enrollmentStage == "inventory_sent" ||
                        updatedMeta.enrollmentComplete
                    ) {
                        stageOk = true
                        return@runCatching
                    }
                    if (updatedMeta.enrollmentStage != "offer_sent") return@runCatching
                    val planHex: String
                    val delivs: JSONArray
                    val invDigest: String
                    val invProof: JSONObject
                    val publishersList: List<String>
                    val privItems: List<String>
                    val freshOwnerOffer: String
                    val freshOwnerBindingObj: JSONObject?
                    // Audit Codex R12-M04: validate ALL nested wire fields INSIDE MalformedMailboxFrameException boundary!
                    try {
                        planHex = msg.getString("plan")
                        delivs = msg.getJSONArray("deliveries")
                        invDigest = msg.getString("inv_digest")
                        invProof = msg.getJSONObject("inv_proof")
                        val publishersArr = msg.optJSONArray("publishers") ?: JSONArray()
                        publishersList = (0 until publishersArr.length()).map { publishersArr.getString(it) }
                        privItems = (0 until delivs.length()).map { di ->
                            delivs.getJSONObject(di).getString("private_item").also { pi ->
                                if (pi.isBlank()) throw MalformedMailboxFrameException("Empty private_item in inventory_delivery")
                            }
                        }
                        freshOwnerOffer = msg.optString("fresh_owner_offer", "")
                        freshOwnerBindingObj = msg.optJSONObject("fresh_owner_binding")
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Missing or malformed nested fields in inventory_delivery", e)
                    }
                    val expectedDigest = PlatformCrypto.sha256(
                        "$planHex|${publishersList.joinToString(",")}|$freshOwnerOffer|$delivs".toByteArray(Charsets.UTF_8),
                    ).toHexLower()
                    if (expectedDigest != invDigest) {
                        throw MalformedMailboxFrameException("Inventory delivery digest mismatch")
                    }
                    val invTranscript = "haydn.inv.v3|${meta.groupIdHex}|$planHex|$freshOwnerOffer|$invDigest".toByteArray(Charsets.UTF_8)
                    val (invNonce, invExp) = verifyPeerAsyncDeviceDocument(
                        peerAccountIdHex = updatedMeta.peerAccountIdHex,
                        peerLatestStmtJson = ownerStmtJson,
                        docEnvObj = invProof,
                        groupHex = meta.groupIdHex,
                        scopeLabel = "haydn.enroll.inventory.v3",
                        transcriptBytes = invTranscript,
                        maxLifetimeSecs = 7L * 86_400L,
                        treatExpiredAsMalformed = true,
                    )
                    if (invNonce in updatedMeta.usedEnrollmentNonces || invNonce in updatedMeta.usedOwnerProofNonces) {
                        stageOk = true
                        return@runCatching
                    }
                    val joinerMustPublish = updatedMeta.myMemberIdHex in publishersList
                    if (joinerMustPublish) {
                        if (freshOwnerOffer.isEmpty() || freshOwnerBindingObj == null) {
                            throw MalformedMailboxFrameException("Missing fresh owner offer/binding for joiner inventory provisioning")
                        }
                        val verifiedOwnerMember = verifyGroupBinding(
                            updatedMeta.peerAccountIdHex,
                            ownerStmtJson,
                            meta.groupIdHex,
                            freshOwnerOffer,
                            freshOwnerBindingObj,
                        )
                        if (verifiedOwnerMember != updatedMeta.peerMemberIdHex) {
                            throw MalformedMailboxFrameException("Fresh owner offer binding member mismatch")
                        }
                    }

                    val ownerSession = preFetchOwnerSession(meta.groupIdHex, strictOp)
                    val epNs = endpointNs(meta.groupIdHex, updatedMeta.endpointAttempt)
                    val epKs = CoppiceKeyStore(appContext, epNs)
                    val epCfg = existingEndpointConfig(updatedMeta, epNs)
                    val transport = makeEndpointTransport(updatedMeta, relay, allowEgress = true, ownerSession = ownerSession)
                    val mintedFreshJoinerOffer = CoppiceEndpoint.open(epCfg, epKs, transport).use { ep ->
                        if (privItems.isNotEmpty()) {
                            acceptAndVerifyEnrollments(ep, privItems)
                        }
                        decodeOk(ep.call("""{"op":"poll"}""".toByteArray()))
                        if (joinerMustPublish) {
                            // Audit R5-H05: mint joiner's fresh single-use JoinRequest AFTER accept_enrollment!
                            decodeOk(ep.call("""{"op":"join_request"}""".toByteArray())).getString("offer")
                        } else ""
                    }

                    val nextOpId = if (joinerMustPublish) {
                        updatedMeta.joinerInventoryOpId.ifEmpty { PlatformCrypto.randomBytes(32).toHexLower() }
                    } else updatedMeta.joinerInventoryOpId

                    // Audit Neon R10-M03: when !joinerMustPublish, construct & sign `readyMsg` BEFORE
                    // committing `usedEnrollmentNonces` so BOTH nonce consumption AND `pendingJoinerReadyJson`
                    // commit ATOMICALLY (never deadlocking if signing fails or crashes in between!).
                    val preSignedReadyMsg: JSONObject? = if (!joinerMustPublish) {
                        val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
                        val emptyDelivs = JSONArray()
                        val joinerInvDigest = PlatformCrypto.sha256(emptyDelivs.toString().toByteArray(Charsets.UTF_8)).toHexLower()
                        val readyTranscript = "haydn.ready.v3|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.myOfferHex}|$freshOwnerOffer|$invDigest|$joinerInvDigest"
                            .toByteArray(Charsets.UTF_8)
                        val readyProof = signAsyncDeviceDocument(
                            groupHex = meta.groupIdHex,
                            scopeLabel = "haydn.enroll.ready.v3",
                            transcriptBytes = readyTranscript,
                            expiresSecs = nowSecs + 7L * 86_400L,
                        )
                        JSONObject()
                            .put("step", "joiner_ready")
                            .put("owner_deliveries", emptyDelivs)
                            .put("joiner_inv_digest", joinerInvDigest)
                            .put("ready_proof", readyProof)
                    } else null

                    updatedMeta = updatedMeta.copy(
                        inventoryPlanHex = planHex,
                        expectedInventoryPublishers = publishersList,
                        expectedInventoryDigest = invDigest,
                        freshOwnerOfferHex = freshOwnerOffer,
                        freshJoinerOfferHex = mintedFreshJoinerOffer,
                        joinerInventoryOpId = nextOpId,
                        pendingJoinerReadyJson = preSignedReadyMsg?.toString() ?: updatedMeta.pendingJoinerReadyJson,
                        enrollmentStage = if (joinerMustPublish) "inventory_provisioning" else "offer_sent",
                        usedEnrollmentNonces = pruneExpiredNonces(updatedMeta.usedEnrollmentNonces, nowSecsGlobal) + (invNonce to invExp),
                    )
                    commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))

                    if (joinerMustPublish) {
                        tryCompleteJoinerProvisioning()
                    } else if (preSignedReadyMsg != null) {
                        postSignedMailbox(
                            "enroll-${meta.groupIdHex}-to-owner",
                            preSignedReadyMsg,
                            strictOperatorUrl = strictOp,
                        )
                        // Audit Codex R11-H03: RETAIN pendingJoinerReadyJson + lastReadySentAtSecs until era_finalized!
                        updatedMeta = updatedMeta.copy(
                            enrollmentStage = "inventory_sent",
                            pendingJoinerReadyJson = preSignedReadyMsg.toString(),
                            lastReadySentAtSecs = PlatformCrypto.nowEpochMillis() / 1000L,
                        )
                    }
                    stageOk = true
                }
                "era_finalized" -> {
                    if (updatedMeta.enrollmentComplete) {
                        // Audit Codex R12-M03: if owner retransmitted era_finalized because our earlier ack
                        // expired during an >7-day owner outage, respond with a fresh ack_proof!
                        val ackNow = PlatformCrypto.nowEpochMillis() / 1000L
                        val ackTranscript = "haydn.finalized_ack.v1|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.peerMemberIdHex}"
                            .toByteArray(Charsets.UTF_8)
                        val ackProof = signAsyncDeviceDocument(
                            groupHex = meta.groupIdHex,
                            scopeLabel = "haydn.enroll.finalized_ack.v1",
                            transcriptBytes = ackTranscript,
                            expiresSecs = ackNow + 7L * 86_400L,
                        )
                        val ackMsg = JSONObject().put("step", "era_finalized_ack").put("ack_proof", ackProof)
                        updatedMeta = updatedMeta.copy(pendingFinalizedAckJson = ackMsg.toString())
                        stageOk = true
                        return@runCatching
                    }
                    if (updatedMeta.enrollmentStage != "inventory_sent") return@runCatching
                    val finProof = try {
                        msg.getJSONObject("fin_proof")
                    } catch (e: org.json.JSONException) {
                        throw MalformedMailboxFrameException("Missing fin_proof in era_finalized", e)
                    }
                    val finTranscript = "haydn.finalized.v2|${meta.groupIdHex}|${updatedMeta.peerMemberIdHex}|${updatedMeta.myMemberIdHex}"
                        .toByteArray(Charsets.UTF_8)
                    val (finNonce, finExp) = verifyPeerAsyncDeviceDocument(
                        peerAccountIdHex = updatedMeta.peerAccountIdHex,
                        peerLatestStmtJson = ownerStmtJson,
                        docEnvObj = finProof,
                        groupHex = meta.groupIdHex,
                        scopeLabel = "haydn.enroll.finalized.v2",
                        transcriptBytes = finTranscript,
                        maxLifetimeSecs = 7L * 86_400L,
                        treatExpiredAsMalformed = true,
                    )
                    if (finNonce in updatedMeta.usedEnrollmentNonces || finNonce in updatedMeta.usedOwnerProofNonces) {
                        stageOk = true
                        return@runCatching
                    }
                    val ownerSession = preFetchOwnerSession(meta.groupIdHex, strictOp)
                    val epNs = endpointNs(meta.groupIdHex, updatedMeta.endpointAttempt)
                    val epKs = CoppiceKeyStore(appContext, epNs)
                    val epCfg = existingEndpointConfig(updatedMeta, epNs)
                    var atServer = false
                    val transport = makeEndpointTransport(updatedMeta, relay, allowEgress = true, ownerSession = ownerSession) { atServer }
                    val isSetUp = CoppiceEndpoint.open(epCfg, epKs, transport).use { ep ->
                        if (isSetUp(ep, updatedMeta)) return@use true
                        // Its server has what no node took.
                        atServer = updatedMeta.readsQuilibrium()
                        atServer && isSetUp(ep, updatedMeta)
                    }
                    check(isSetUp) {
                        "Finalized Coppice membership roster mismatch. Refusing unverified activation."
                    }
                    // Audit Codex R11-H03: construct & journal authenticated `era_finalized_ack` to stop owner retransmits!
                    val ackNow = PlatformCrypto.nowEpochMillis() / 1000L
                    val ackTranscript = "haydn.finalized_ack.v1|${meta.groupIdHex}|${updatedMeta.myMemberIdHex}|${updatedMeta.peerMemberIdHex}"
                        .toByteArray(Charsets.UTF_8)
                    val ackProof = signAsyncDeviceDocument(
                        groupHex = meta.groupIdHex,
                        scopeLabel = "haydn.enroll.finalized_ack.v1",
                        transcriptBytes = ackTranscript,
                        expiresSecs = ackNow + 7L * 86_400L,
                    )
                    val ackMsg = JSONObject().put("step", "era_finalized_ack").put("ack_proof", ackProof)
                    updatedMeta = updatedMeta.copy(
                        enrollmentComplete = true,
                        enrollmentStage = "complete",
                        pendingJoinerReadyJson = "",
                        pendingFinalizedAckJson = ackMsg.toString(),
                        usedEnrollmentNonces = pruneExpiredNonces(updatedMeta.usedEnrollmentNonces, nowSecsGlobal) + (finNonce to finExp),
                    )
                    stageOk = true
                }
                else -> {
                    terminalSkip = true
                }
            }
        }
        if (stepRes.isFailure) {
            val err = stepRes.exceptionOrNull()!!
            // Audit Neon R10-M02 / Neon R11-H01 / Codex R11-L11:
            // Skip ONLY explicit MalformedMailboxFrameException; NEVER skip SDK JSONExceptions or transient errors!
            if (err is MalformedMailboxFrameException) {
                updatedMeta = updatedMeta.copy(mailboxCursor = maxOf(updatedMeta.mailboxCursor, item.seq))
                continue
            }
            joinerMailboxErr = err
            break
        }
        if (stageOk || terminalSkip) {
            updatedMeta = updatedMeta.copy(mailboxCursor = maxOf(updatedMeta.mailboxCursor, item.seq))
        } else {
            // Stage prerequisite not yet met — stop contiguous cursor progression here!
            break
        }
    }
    val updatedConvos = if (updatedMeta.enrollmentComplete) {
        bundle.appState.conversations.map { c ->
            if (c.id == meta.groupIdHex) c.copy(isLocalCoppiceBacked = true) else c
        }
    } else {
        bundle.appState.conversations
    }
    val activeNow = updatedConvos.firstOrNull { it.id == bundle.appState.activeConversationId }
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta),
            appState = bundle.appState.copy(
                conversations = updatedConvos,
                realCoppiceEncryptionActive = activeNow?.isLocalCoppiceBacked == true,
            ),
        ),
    )
    // Best-effort immediate delivery of persisted era_finalized_ack (retried on next sync if offline!)
    if (updatedMeta.pendingFinalizedAckJson.isNotEmpty()) {
        runCatching {
            postSignedMailbox(
                "enroll-${meta.groupIdHex}-to-owner",
                JSONObject(updatedMeta.pendingFinalizedAckJson),
                strictOperatorUrl = strictOp,
            )
            updatedMeta = updatedMeta.copy(pendingFinalizedAckJson = "")
            commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (meta.groupIdHex to updatedMeta)))
        }
    }
    if (joinerMailboxErr != null) throw joinerMailboxErr!!
    if (bootstrapRenewalErr != null &&
        (updatedMeta.enrollmentStage == "bootstrap_pending" || updatedMeta.enrollmentStage == "bootstrap_sent")
    ) {
        throw bootstrapRenewalErr!!
    }
}

