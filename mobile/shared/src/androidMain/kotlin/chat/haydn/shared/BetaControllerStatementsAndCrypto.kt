package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceAccount
import org.coppice.client.CoppiceIdentity
import org.json.JSONObject
import java.io.IOException

/**
 * Audit H-01, R2-C02, R2-H05, R4-H01, R4-H03: strictly refresh our own AccountStatement chain,
 * persist `pendingOwnAccountStatements` BEFORE native `CoppiceAccount.observe`, step ONLY revisions
 * strictly newer than native `status.revision`, verify post-observe `(revision, digest)`, and
 * immediately engage in-memory + durable egress fences if ANY device was revoked!
 */
internal suspend fun AndroidHaydnBetaController.refreshOwnStatementsStrict() {
    val me = bundle.appState.meAccountIdHex
    if (me.isEmpty()) return
    val cachedJson = bundle.myLatestStatementJson
    val cachedInfo = cachedJson?.let { verifyStatementJsonAndMeta(me, it, previousJson = null) }
    val currentRev = cachedInfo?.revision ?: 0L
    val relay = relayClientForOwnRecord()
    // Audit H-02 / R3-M04 / R7-H06: check /latest against trusted local (revision, digest) even single-op,
    // and require all configured operators when >= 2 are configured to block split-view withholding!
    val newer = relay
        .fetchAccountStatementsFromChecked(
            accountIdHex = me,
            fromRevision = currentRev + 1,
            verifier = statementVerifier(),
            requireAllOperators = (relay.operatorUrls.size >= 2),
            allowOutage = true,
            expectedMinRevision = currentRev,
            expectedDigestAtMinRev = cachedInfo?.digestHex,
        )
        .getOrThrow()
    if (newer.isEmpty() && bundle.pendingOwnAccountStatements.isEmpty()) return
    var prev = cachedJson
    var revocationDetected = false
    val verifiedChain = mutableListOf<String>()
    var finalMeta: VerifiedStatementInfo? = null
    for (stmtStr in newer) {
        val info = verifyStatementJsonAndMeta(me, stmtStr, previousJson = prev)
        // Only this phone is a member of its chats, so removing a linked browser must not pause them.
        if (bundle.appState.meDeviceIdHex !in info.deviceIds) {
            revocationDetected = true
        }
        prev = stmtStr
        finalMeta = info
        verifiedChain += stmtStr
    }

    // Audit R4-H01: engage live in-memory egress fences IMMEDIATELY before any disk or native write!
    if (revocationDetected) {
        bundle.conversationMeta.keys.forEach { liveFencedConversations.add(it) }
    }

    val combinedPending = (bundle.pendingOwnAccountStatements + verifiedChain)
        .map { it to JSONObject(it).optLong("revision", 0L) }
        .sortedBy { (_, rev) -> rev }
        .distinctBy { (_, rev) -> rev }
        .map { (s, _) -> s }

    if (combinedPending.isEmpty()) return

    // Audit R4-H03: persist pendingOwnAccountStatements BEFORE observing on CoppiceAccount so a crash
    // between native observe and bundle commit is deterministically reconciled on startup!
    // A verified revocation is also fenced durably in this same first commit: if the native
    // observe below fails, the fence must still be on disk after a restart, not only in memory.
    if (combinedPending != bundle.pendingOwnAccountStatements || revocationDetected) {
        commitBundle(
            bundle.copy(
                pendingOwnAccountStatements = combinedPending,
                conversationMeta = if (revocationDetected) {
                    bundle.conversationMeta.mapValues { (_, m) -> m.copy(egressFenced = true) }
                } else {
                    bundle.conversationMeta
                },
            ),
        )
    }

    val expectedTargetJson = prev ?: combinedPending.last()
    val expectedMeta = finalMeta ?: verifyStatementJsonAndMeta(me, expectedTargetJson, previousJson = null)

    // Observe ONLY revisions strictly > native CoppiceAccount pin and verify post-observe (revision, digest)!
    withAccount { acct ->
        val stBefore = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
        check(!stBefore.optBoolean("retired", false)) { "Local account credential is retired" }
        val nativeRev = stBefore.optLong("revision", 0L)
        val toObserve = combinedPending.filter { JSONObject(it).optLong("revision", 0L) > nativeRev }
        for (s in toObserve) {
            decodeOk(
                acct.call(JSONObject().put("op", "observe").put("statement", JSONObject(s)).toString().toByteArray()),
            )
        }
        val stAfter = decodeOk(acct.call("""{"op":"status"}""".toByteArray()))
        val postRev = stAfter.optLong("revision", 0L)
        val postDigest = stAfter.optString("digest", "")
        check(postRev == expectedMeta.revision && postDigest == expectedMeta.digestHex) {
            "Post-observe native account pin mismatch (rev=$postRev vs ${expectedMeta.revision})"
        }
    }

    // Audit H-01 / R4-H03: commit statement advancement + clear pendingOwnAccountStatements + egress fences + quarantined drafts + KEY_CHANGED in ONE ATOMIC commitBundle!
    val revokeReason = "Own account device authorization revoked. Egress fenced."
    val updatedMetaMap =
        if (revocationDetected) bundle.conversationMeta.mapValues { (_, m) -> m.copy(egressFenced = true) } else bundle.conversationMeta
    val updatedOutbox = if (revocationDetected) {
        bundle.outboxDrafts.mapValues { (_, drafts) ->
            drafts.map { d ->
                if (d.status == "queued" || d.status == "prepared") {
                    d.copy(status = "quarantined", quarantineReason = revokeReason)
                } else {
                    d
                }
            }
        }
    } else {
        bundle.outboxDrafts
    }
    val updatedConvos = if (revocationDetected) {
        bundle.appState.conversations.map { chat ->
            chat.copy(
                trustStatus = BetaTrustStatus.KEY_CHANGED,
                messages = chat.messages.map { m ->
                    if (m.fromMe && (m.delivery == BetaDeliveryStatus.QUEUED_OFFLINE || m.delivery == BetaDeliveryStatus.SENDING)) {
                        m.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
                    } else m
                },
            )
        }
    } else {
        bundle.appState.conversations
    }
    commitBundle(
        bundle.copy(
            myLatestStatementJson = expectedTargetJson,
            pendingOwnAccountStatements = emptyList(),
            conversationMeta = updatedMetaMap,
            outboxDrafts = updatedOutbox,
            appState = bundle.appState.copy(
                conversations = updatedConvos,
                replacedAtMs = if (revocationDetected && bundle.appState.replacedAtMs == 0L) PlatformCrypto.nowEpochMillis() else bundle.appState.replacedAtMs,
            ),
        ),
    )
}

private class PeerStatements(
    val cachedJson: String?, val newer: Result<List<String>>, val isDeleted: Boolean,
    /** Every server said that it doesn't know them, and that may be so for a new contact, see `RecordsLater.kt`. */
    val isUnknown: Boolean = false,
)

private suspend fun AndroidHaydnBetaController.fetchPeerStatements(peerAccount: String): PeerStatements {
    val cachedJson = bundle.peerStatementsJson[peerAccount]
    return try {
        val cachedInfo = cachedJson?.let { verifyStatementJsonAndMeta(peerAccount, it, previousJson = null) }
        val currentRev = cachedInfo?.revision ?: 0L
        val relay = relayClientForPeer(peerAccount)
        // Audit H-02 / R3-M04 / R7-H06: check /latest against trusted local (revision, digest) even single-op,
        // and require all configured operators when >= 2 are configured to block split-view withholding!
        val newer = relay.fetchAccountStatementsFromChecked(
            accountIdHex = peerAccount,
            fromRevision = currentRev + 1,
            verifier = statementVerifier(),
            requireAllOperators = (relay.operatorUrls.size >= 2),
            allowOutage = true,
            expectedMinRevision = currentRev,
            expectedDigestAtMinRev = cachedInfo?.digestHex,
        )
        val isUnknown = newer.isFailure && bundle.mayBeUnknown(peerAccount, PlatformCrypto.nowEpochMillis()) &&
            relay.fetchLatestAccountStatementChecked(peerAccount, statementVerifier(), requireAllOperators = false, allowOutage = false) is StatementFetchResult.NotFound
        PeerStatements(cachedJson, newer, relay.saysDeleted(peerAccount), isUnknown)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        PeerStatements(cachedJson, Result.failure(e), isDeleted = false)
    }
}

/**
 * Audit H-01, H-02, R2-C02, R2-H05, R3-M04, R4-H01, Neon H-08: strictly refresh peer AccountStatement chain verifying
 * consecutive `follows` digests, queueing EVERY intermediate revision for ordered endpoint
 * observation, and atomically fencing affected conversations (live + durable) if ANY peer device was revoked!
 */
internal suspend fun AndroidHaydnBetaController.refreshPeerStatementsStrict(peerAccount: String) {
    if (!bundle.isTooEarlyToAsk(peerAccount, PlatformCrypto.nowEpochMillis())) noteFromServers(peerAccount, fetchPeerStatements(peerAccount))
}

private suspend fun AndroidHaydnBetaController.noteFromServers(peerAccount: String, fetched: PeerStatements) {
    if (fetched.isUnknown) return
    refreshPeerStatementsStrict(peerAccount, fetched)
    settleChecks(peerAccount)
}

/** The same with statements that came another way. They need the same signatures. */
internal suspend fun AndroidHaydnBetaController.noteStatements(peerAccount: String, newer: List<String>) =
    refreshPeerStatementsStrict(peerAccount, PeerStatements(bundle.peerStatementsJson[peerAccount], Result.success(newer), isDeleted = false))

/** The chats whose phone on the other side isn't among [keptDeviceIds] any more. */
internal fun PersistedBetaBundle.chatsStoppedBy(contact: String, keptDeviceIds: Set<String>): Set<String> = conversationMeta.filterValues { chat ->
    chat.peerAccountIdHex == contact && chat.peerDeviceIdHex !in keptDeviceIds
}.keys

/**
 * The phones [before] became [kept]. Somebody whose chats are all archived is only cut off in groups if the phone of such a chat
 * went just now. Otherwise each browser that they remove would do it, long after they gave the group to a new phone.
 */
internal fun PersistedBetaBundle.withListOf(contact: String, before: Set<String>, kept: Set<String>): PersistedBetaBundle {
    val stopped = chatsStoppedBy(contact, kept)
    val wentNow = before.isEmpty() || stopped.any { conversationMeta.getValue(it).peerDeviceIdHex in before }
    return if (stopped.isEmpty() || !wentNow && contact in archivedMembers()) this else withoutLostPhone(contact, kept)
}

/** Thrown when a server claims an account was deleted without a signed note (or second server agreeing). */
internal class UnprovenAccountDeletionException : IOException("Account deletion not yet proven")

private suspend fun AndroidHaydnBetaController.refreshPeerStatementsStrict(peerAccount: String, fetched: PeerStatements) {
    val cachedJson = fetched.cachedJson
    // Nothing else changes them in between.
    check(bundle.peerStatementsJson[peerAccount] == cachedJson) { "The account changed meanwhile" }
    if (fetched.isDeleted) {
        if (noteDeletedContact(peerAccount)) throw IOException("The account was deleted")
        if (fetched.newer.isFailure) throw UnprovenAccountDeletionException()
    }
    val newer = fetched.newer.getOrThrow()
    val before = cachedJson?.let { verifyStatementJsonAndMeta(peerAccount, it, previousJson = null) }
    val prevDevices = before?.devicePubKeys ?: emptySet()
    if (newer.isEmpty()) return
    var prev = cachedJson
    var prevDevs = prevDevices
    var revocationDetected = false
    val verifiedChain = mutableListOf<String>()
    var keptDeviceIds: Set<String>? = null
    for (stmtStr in newer) {
        val info = verifyStatementJsonAndMeta(peerAccount, stmtStr, previousJson = prev)
        if (prevDevs.isNotEmpty() && !info.devicePubKeys.containsAll(prevDevs)) {
            revocationDetected = true
        }
        prevDevs = info.devicePubKeys
        keptDeviceIds = keptDeviceIds?.intersect(info.deviceIds) ?: info.deviceIds
        prev = stmtStr
        verifiedChain += stmtStr
    }
    if (prev != null && prev != cachedJson) {
        // Removing a linked browser must not pause chats it was never part of.
        val fencedIds = if (!revocationDetected) emptySet() else bundle.chatsStoppedBy(peerAccount, keptDeviceIds.orEmpty())
        // Audit R4-H01: engage live in-memory fence IMMEDIATELY BEFORE disk commit!
        fencedIds.forEach { liveFencedConversations.add(it) }
        // Audit H-01: commit statement advancement + egress fences + quarantined drafts + KEY_CHANGED atomically!
        val revokeReason = "Peer device authorization revoked. Verify contact devices."
        val updatedMetaMap = bundle.conversationMeta.mapValues { (cid, m) -> if (cid in fencedIds) m.copy(egressFenced = true) else m }
        val updatedOutbox = if (fencedIds.isNotEmpty()) {
            bundle.outboxDrafts.mapValues { (cid, drafts) ->
                // In a chat that goes on with the new phone, they wait for that.
                if (cid !in fencedIds || !bundle.isArchived(cid)) drafts
                else drafts.map { d ->
                    if (d.status == "queued" || d.status == "prepared") {
                        d.copy(status = "quarantined", quarantineReason = revokeReason)
                    } else {
                        d
                    }
                }
            }
        } else {
            bundle.outboxDrafts
        }
        val updatedConvos = if (fencedIds.isNotEmpty()) {
            bundle.appState.conversations.map { chat ->
                if (chat.id in fencedIds) {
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
            peerStatementsJson = bundle.peerStatementsJson + (peerAccount to prev),
            conversationMeta = updatedMetaMap,
            outboxDrafts = updatedOutbox,
            appState = bundle.appState.copy(conversations = updatedConvos),
        ).withNewPhone(fencedIds.filterNotTo(HashSet()) { bundle.isArchived(it) }, PlatformCrypto.nowEpochMillis())
        commitWithRecordOf(peerAccount, if (fencedIds.isEmpty()) next else next.withListOf(peerAccount, before?.deviceIds.orEmpty(), keptDeviceIds.orEmpty()))
    }
}

internal fun AndroidHaydnBetaController.engageEgressFenceAndKeyChanged(conversationId: String, reason: String) {
    liveFencedConversations.add(conversationId)
    if (cachedEndpointKey?.groupIdHex == conversationId) {
        closeCachedEndpoint()
    }
    val meta = bundle.conversationMeta[conversationId]
    val fencedMeta = meta?.copy(egressFenced = true)
    val quarantinedDrafts = bundle.outboxDrafts[conversationId].orEmpty().map { d ->
        if (d.status == "queued" || d.status == "prepared") {
            d.copy(status = "quarantined", quarantineReason = reason)
        } else {
            d
        }
    }
    val updatedConvos = bundle.appState.conversations.map { chat ->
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
    commitBundle(
        bundle.copy(
            conversationMeta = if (fencedMeta != null) {
                bundle.conversationMeta + (conversationId to fencedMeta)
            } else {
                bundle.conversationMeta
            },
            outboxDrafts = bundle.outboxDrafts + (conversationId to quarantinedDrafts),
            appState = bundle.appState.copy(conversations = updatedConvos),
        ),
    )
}

/** Checks all at the same time, and doesn't wait for the others once one is fine. */
internal suspend fun <T> Collection<T>.anyAtOnce(check: suspend (T) -> Boolean): Boolean =
    channelFlow { forEach { launch { send(check(it)) } } }.firstOrNull { it } != null

/** All servers answered well a moment ago. Setting up a chat takes many rounds, and opening the app checks before the first one. */
internal class AllHealthy(private val servers: List<String>, private val networkReturns: Int, private val atNanos: Long) {
    fun stillCounts(servers: List<String>, networkReturns: Int, nowNanos: Long) =
        this.servers == servers && this.networkReturns == networkReturns && nowNanos - atNanos in 0 until 5_000_000_000L
}

internal fun AndroidHaydnBetaController.wereAllHealthyJustNow(): Boolean =
    bundle.appState.relayConnected && allHealthy?.stillCounts(relayClient().operatorUrls, NetworkWatch.returns.value, System.nanoTime()) == true

/** What a check of the servers of [relay] found. */
internal class ServerHealth(
    /** The settings that it was asked with. */
    val askedWith: List<Any>,
    val connected: Boolean,
    /** See [HaydnAppState.waitsForServers]. */
    val waits: Boolean,
    val label: String,
    val all: AllHealthy?,
)

/** Everything else goes on while the servers are asked. A silent one can take many seconds. */
internal suspend fun AndroidHaydnBetaController.checkServers() = withContext(singleWriter) {
    serverCheck.withLock {
        if (wereAllHealthyJustNow()) return@withLock
        val health = askServers()
        // The user can have changed the servers or the proxy meanwhile. That comes with its own check.
        serializedTx { if (bundle.appState.serverSettings() == health.askedWith) noteHealth(health) }
    }
}

private fun HaydnAppState.serverSettings(): List<Any> = listOf(meAccountIdHex, relayUrls, socks5ProxyAddress)

/** The same for somebody who has the turn already. */
internal suspend fun AndroidHaydnBetaController.checkRelayHealthInternal() = noteHealth(askServers())

private suspend fun AndroidHaydnBetaController.askServers(): ServerHealth {
    allHealthy = null
    val askedWith = bundle.appState.serverSettings()
    val networkReturns = NetworkWatch.returns.value
    val relay = relayClient()
    var healthyCount = 0
    var firstOp = "Server"
    // All at once: everything else waits for this.
    val answers = coroutineScope {
        relay.operatorUrls.map { url -> async { url to runCatching { relay.health(url, expectedDeploymentHex = deploymentHex) } } }.awaitAll()
    }
    for ((url, answer) in answers) {
        answer.onSuccess { h ->
            rooms[url.trim().trimEnd('/')] = Room.of(h.room)
            // Audit R7-L08 / R8-L05 / Neon R8-L02: require ok == true, edge active, and EXACT build deployment!
            val depOk = h.deployment.equals(deploymentHex, ignoreCase = true)
            if (h.ok && h.services.edge && depOk) {
                if (healthyCount == 0) firstOp = h.operator
                healthyCount++
            }
        }
    }
    val total = relay.operatorUrls.size
    // Chats on other servers go on, even if none of the user's own servers answers.
    val onlyChats = healthyCount == 0 && bundle.chatServers(includeArchived = false).anyAtOnce { server ->
        runCatching { relayClientForChat(server).health(server, expectedDeploymentHex = deploymentHex) }
            .getOrNull()?.let { it.ok && it.services.edge && it.deployment.equals(deploymentHex, ignoreCase = true) } == true
    }
    val connected = healthyCount > 0 || onlyChats
    // Asked again directly, without the account, to tell this from a phone that has no connection.
    val alone = if (connected) null else answers.firstOrNull { (server, answer) ->
        (answer.exceptionOrNull() is NoPairException || answer.isFailure && relay.nobodyPassesOnTo(server)) && relay.answers(server)
    }?.first
    // Another one answers that keeps no chats and could only pass requests on.
    val onlyOthers = !connected && relay.operatorUrls.all { serverChoice.isListed(it) && isDown(it) }
    val waits = onlyOthers || alone != null
    val label = when {
        waits && alone != null -> "Only ${alone.substringAfter("://")} answers, so Haydn waits for another server"
        waits -> "Haydn’s servers don’t answer right now, so Haydn waits for them"
        onlyChats -> "Your servers don’t answer (0 of $total). Only chats on other servers go on."
        healthyCount == 0 -> "No servers connected (0 of $total)"
        healthyCount < total -> "$firstOp · Only $healthyCount of $total servers connected"
        else -> "$firstOp · Connected ($healthyCount of $total)"
    }
    val all = if (total > 0 && healthyCount == total) AllHealthy(relay.operatorUrls, networkReturns, System.nanoTime()) else null
    return ServerHealth(askedWith, connected, waits, label, all)
}

private fun AndroidHaydnBetaController.noteHealth(health: ServerHealth) {
    val next = bundle.appState.copy(
        relayConnected = health.connected,
        waitsForServers = health.waits,
        relayOperatorLabel = health.label,
    )
    if (next != bundle.appState) commitBundle(bundle.copy(appState = next))
    allHealthy = health.all
}

internal fun AndroidHaydnBetaController.bindGroupOffer(statementJson: String, groupIdHex: String, offerHex: String): String =
    withAccount(bundle.accountOf(groupIdHex)) { acct ->
        val cmd = JSONObject()
            .put("op", "bind_group")
            .put("statement", JSONObject(statementJson))
            .put("group", groupIdHex)
            .put("offer", offerHex)
            .toString()
            .toByteArray(Charsets.UTF_8)
        decodeOk(acct.call(cmd)).getJSONObject("binding").toString()
    }

internal data class VerifiedStatementInfo(
    val revision: Long,
    val digestHex: String,
    val devicePubKeys: Set<String>,
    val deviceIds: Set<String>,
        /** The SDK's ID for each device, by lowercase public key. */
        val idByPublicKey: Map<String, String> = emptyMap(),
)

/**
 * Audit H-01 & R2-H05: verify AccountStatement signature AND consecutive `previous` chain,
 * returning canonical revision, digest, authorized device public keys, and authorized device IDs.
 */
internal fun AndroidHaydnBetaController.verifyStatementJsonAndMeta(
    accountIdHex: String,
    statementJson: String,
    previousJson: String?,
): VerifiedStatementInfo {
    val cacheKey = if (previousJson == null) {
        val digestHex = PlatformCrypto.sha256(statementJson.toByteArray(Charsets.UTF_8)).toHexLower()
        "$accountIdHex|$digestHex"
    } else null
    if (cacheKey != null) {
        verifiedStatementCache[cacheKey]?.let { return it }
    }
    val cmd = JSONObject()
        .put("op", "verify_statement")
        .put(
            "context",
            JSONObject()
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", deploymentHex)
                .put("account", accountIdHex)
                .put("statement", JSONObject(requireShallowJson(statementJson))),
        )
    if (previousJson != null) {
        cmd.put("previous", JSONObject(requireShallowJson(previousJson)))
    }
    val ok = decodeOk(CoppiceIdentity.call(cmd.toString().toByteArray(Charsets.UTF_8)))
    val rev = ok.getLong("revision")
    val digest = ok.getString("digest")
    val devs = ok.optJSONArray("devices")
    val pubKeys = mutableSetOf<String>()
    val devIds = mutableSetOf<String>()
    val idByPublicKey = mutableMapOf<String, String>()
    if (devs != null) {
        for (i in 0 until devs.length()) {
            val obj = devs.getJSONObject(i)
            val pk = obj.optString("public_key", "")
            val id = obj.optString("id", "").lowercase()
            if (pk.isNotEmpty()) pubKeys.add(pk)
            if (id.isNotEmpty()) devIds.add(id)
            if (id.isNotEmpty() && pk.isNotEmpty()) idByPublicKey[pk.lowercase()] = id
        }
    }
    val info = VerifiedStatementInfo(revision = rev, digestHex = digest, devicePubKeys = pubKeys, deviceIds = devIds, idByPublicKey = idByPublicKey)
    if (cacheKey != null) {
        if (verifiedStatementCache.size >= 64) {
            val it = verifiedStatementCache.entries.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        verifiedStatementCache[cacheKey] = info
    }
    return info
}

/** Verify peer's group binding against verified AccountStatement and return SDK-authenticated member ID (Audit H-05). */
internal fun AndroidHaydnBetaController.verifyGroupBinding(
    accountIdHex: String,
    statementJson: String,
    groupIdHex: String,
    offerHex: String,
    bindingObj: JSONObject,
): String {
    val cmd = JSONObject()
        .put("op", "verify_binding")
        .put(
            "context",
            JSONObject()
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", deploymentHex)
                .put("account", accountIdHex)
                .put("statement", JSONObject(requireShallowJson(statementJson))),
        )
        .put("group", groupIdHex)
        .put("offer", offerHex)
        .put("binding", bindingObj)
        .toString()
        .toByteArray(Charsets.UTF_8)
    val ok = decodeOk(CoppiceIdentity.call(cmd))
    return ok.optString("member", "")
}

