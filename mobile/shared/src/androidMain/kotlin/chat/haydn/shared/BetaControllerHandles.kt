package chat.haydn.shared

import android.content.Context
import android.os.Build
import android.util.Base64
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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

internal suspend fun AndroidHaydnBetaController.reconcilePendingHandlePublicationsInternal(): Int {
    val pending = bundle.pendingHandlePublications
    if (pending.isEmpty()) return 0
    val meAcct = bundle.appState.meAccountIdHex
    val nowMs = PlatformCrypto.nowEpochMillis()
    val nextPublished = bundle.publishedHandleBindings.toMutableList()
    val stillPending = mutableListOf<PendingHandlePublication>()
    for (entry in pending) {
        val op = entry.originOperatorUrl
        val outcome = runCatching {
            entry.reconcile(
                accountId = meAcct,
                canRetry = bundle.pendingStatementPublicationJson == null &&
                    op in bundle.appState.relayUrls && entry.handle == bundle.appState.meHandle &&
                    bundle.pendingHandleRemovals.none { it.originOperatorUrl == op },
                lookup = { relayClient().lookupExactHandleOnOperator(entry.handle, op) },
                lookupOwn = {
                    relayClient().fetchOwnHandleOnOperator(
                        meAcct, op, proofSigner("GET", "/v1/handles/account/$meAcct"),
                    )
                },
                register = { name ->
                    // Never fan out a retry to new relays or ones that already confirmed.
                    check(op in registerHandle(listOf(op), entry.handle, name))
                },
            )
        }.getOrDefault(PendingHandlePublication.Outcome.WAITING)
        when (outcome) {
            PendingHandlePublication.Outcome.CONFIRMED ->
                nextPublished += PublishedHandleBinding(entry.handle, op, nowMs)
            PendingHandlePublication.Outcome.WAITING -> stillPending += entry
            PendingHandlePublication.Outcome.ABSENT, PendingHandlePublication.Outcome.TAKEN -> Unit
        }
    }
    val dedupPub = nextPublished.distinctBy { it.handle to it.originOperatorUrl }
    if (stillPending != pending || dedupPub != bundle.publishedHandleBindings) {
        commitBundle(
            syncHandleDiscoveryFields(
                bundle.copy(
                    publishedHandleBindings = dedupPub,
                    pendingHandlePublications = stillPending,
                    handleDiscoveryReconciled = stillPending.isEmpty() && bundle.handleDiscoveryReconciled,
                ),
            ),
        )
    }
    return stillPending.size
}

/**
 * Audit Codex R14-H01 / R15-H01 / Neon R15-L02:
 * Centralized authoritative handle-removal drain & post-DELETE verification used by BOTH
 * explicit `unpublishExactHandle()` and background `syncNow()` recovery!
 * 1. Invalidates `reconciledHandleDiscoveryOrigins` for affected operators and sets
 *    `handleDiscoveryReconciled = false` DURABLY BEFORE executing any `DELETE`.
 * 2. Executes `DELETE /v1/handles/{h}` for all pending removal obligations (keeping
 *    `handleDiscoveryReconciled = false` while obligations clear).
 * 3. Runs fresh post-DELETE `GET /v1/handles/account/{meAccountIdHex}` across ALL relevant
 *    operators so a stale 404 during a concurrent multi-device rename NEVER reports
 *    invitation-only mode without authoritative post-DELETE confirmation!
 */
internal suspend fun AndroidHaydnBetaController.drainPendingHandleRemovalsInternal(
    verifyAfterDrain: Boolean = true,
    requeueDiscoveredAsRemoval: Boolean = false,
    extraRelevantOperators: List<String> = emptyList(),
): Int {
    val nowMs = PlatformCrypto.nowEpochMillis()
    val currentRemovals = bundle.pendingHandleRemovals
    val affectedOps = currentRemovals.map { it.originOperatorUrl }.filter { it.isNotBlank() }.distinct()
    if (currentRemovals.isNotEmpty()) {
        // Invalidate reconciliation for affected operators BEFORE issuing DELETE!
        val invalidatedReconciled = bundle.reconciledHandleDiscoveryOrigins.filterNot { it in affectedOps }
        if (bundle.handleDiscoveryReconciled || invalidatedReconciled != bundle.reconciledHandleDiscoveryOrigins) {
            commitBundle(
                syncHandleDiscoveryFields(
                    bundle.copy(
                        reconciledHandleDiscoveryOrigins = invalidatedReconciled,
                        handleDiscoveryReconciled = false,
                    ),
                ),
            )
        }
        val byHandle = currentRemovals.groupBy { it.handle }
        val confirmedPairs = mutableSetOf<Pair<String, String>>()
        for ((h, entries) in byHandle) {
            val target = "/v1/handles/$h"
            val origins = entries.map { it.originOperatorUrl }.distinct()
            val (confirmed, _) = relayClient().deleteExactHandleOnOperators(
                handle = h,
                targetOrigins = origins,
                proofForOp = proofSigner("DELETE", target),
            )
            for (op in confirmed) {
                confirmedPairs.add(h to op)
            }
        }
        val remaining = currentRemovals.filterNot { (it.handle to it.originOperatorUrl) in confirmedPairs }
        val nextPublished = bundle.publishedHandleBindings.filterNot { (it.handle to it.originOperatorUrl) in confirmedPairs }
        val nextPendPub = bundle.pendingHandlePublications.filterNot { (it.handle to it.originOperatorUrl) in confirmedPairs }
        if (remaining != currentRemovals ||
            nextPublished != bundle.publishedHandleBindings ||
            nextPendPub != bundle.pendingHandlePublications
        ) {
            commitBundle(
                syncHandleDiscoveryFields(
                    bundle.copy(
                        publishedHandleBindings = nextPublished,
                        pendingHandlePublications = nextPendPub,
                        pendingHandleRemovals = remaining,
                        handleDiscoveryReconciled = false,
                    ),
                ),
            )
        }
    }
    if (!verifyAfterDrain) {
        return bundle.pendingHandleRemovals.size
    }
    val app = bundle.appState
    val relevantOperators = (
        app.relayUrls +
            affectedOps +
            extraRelevantOperators +
            bundle.publishedHandleBindings.map { it.originOperatorUrl } +
            bundle.pendingHandlePublications.map { it.originOperatorUrl } +
            bundle.pendingHandleRemovals.map { it.originOperatorUrl }
        ).filter { it.isNotBlank() }.distinct()
    if (relevantOperators.isEmpty() || app.meAccountIdHex.isBlank()) {
        return bundle.pendingHandleRemovals.size
    }

    val targetRoute = "/v1/handles/account/${app.meAccountIdHex}"
    val verifiedOps = mutableSetOf<String>()
    val nextPublished = bundle.publishedHandleBindings
        .filterNot { it.originOperatorUrl in relevantOperators }
        .toMutableList()
    val extraRemovals = mutableListOf<PendingHandleRemoval>()
    var anyPostErr = false
    for (op in relevantOperators) {
        val probe = runCatching {
            // Everything goes, whoever chose it.
            if (requeueDiscoveredAsRemoval) relayClient().fetchOwnHandleOnOperator(app.meAccountIdHex, op, proofSigner("GET", targetRoute))
            else ownUsernameOn(op)
        }
        if (probe.isFailure) {
            anyPostErr = true
            nextPublished += bundle.publishedHandleBindings.filter { it.originOperatorUrl == op }
        } else {
            verifiedOps.add(op)
            val found = probe.getOrNull()
            if (found != null && found.accountId == app.meAccountIdHex) {
                val existingTs = bundle.publishedHandleBindings
                    .firstOrNull { it.handle == found.handle && it.originOperatorUrl == op }
                    ?.publishedAtMs ?: nowMs
                if (requeueDiscoveredAsRemoval) extraRemovals += PendingHandleRemoval(found.handle, op, nowMs)
                else nextPublished += PublishedHandleBinding(found.handle, op, existingTs)
            }
        }
    }

    val mergedRemovals = (bundle.pendingHandleRemovals + extraRemovals)
        .distinctBy { it.handle to it.originOperatorUrl }
    val dedupPublished = nextPublished.distinctBy { it.handle to it.originOperatorUrl }
    val allVerified = !anyPostErr &&
        mergedRemovals.isEmpty() &&
        bundle.pendingHandlePublications.isEmpty() &&
        relevantOperators.all { it in verifiedOps }
    val nextReconciled = verifiedOps.filter { it in app.relayUrls }
    val nextHandleName = dedupPublished.usernameToShow(app.meHandle)
        ?: bundle.pendingHandlePublications.firstOrNull()?.handle
        ?: if (allVerified) "" else bundle.appState.meHandle
    commitBundle(
        syncHandleDiscoveryFields(
            bundle.copy(
                publishedHandleBindings = dedupPublished,
                pendingHandleRemovals = mergedRemovals,
                reconciledHandleDiscoveryOrigins = nextReconciled,
                handleDiscoveryReconciled = !anyPostErr &&
                    mergedRemovals.isEmpty() &&
                    bundle.pendingHandlePublications.isEmpty() &&
                    app.relayUrls.isNotEmpty() &&
                    app.relayUrls.all { it in verifiedOps } &&
                    relevantOperators.all { it in verifiedOps },
                appState = bundle.appState.copy(meHandle = nextHandleName),
            ),
        ),
    )
    return mergedRemovals.size + (if (anyPostErr) 1 else 0)
}


private const val LEFT_BEHIND_EVERY_MS = 3_600_000L
private const val LEFT_BEHIND_FOR_MS = 90 * 24 * 3_600_000L

/** Everything under a username of this account that one of the [gone] servers may still show, once it is back. */
internal fun PersistedBetaBundle.usernamesLeftBehindOn(gone: Set<String>, stay: List<String>, nowMs: Long): List<PendingHandleRemoval> {
    val there = publishedHandleBindings.map { it.handle to it.originOperatorUrl } +
        pendingHandlePublications.map { it.handle to it.originOperatorUrl } + pendingHandleRemovals.map { it.handle to it.originOperatorUrl }
    val new = there.filter { (_, server) -> server.trim().trimEnd('/') in gone }.map { (handle, server) -> PendingHandleRemoval(handle, server, nowMs) }
    // The regular check looks after a server that is used again.
    return (usernamesLeftBehind + new).distinctBy { it.handle to it.originOperatorUrl }.filterNot { it.originOperatorUrl.trim().trimEnd('/') in stay }
}

/** Asks once an hour, and gives up after 90 days. Most of these servers never come back, so nothing on the screen speaks of it. */
internal suspend fun AndroidHaydnBetaController.removeUsernamesLeftBehind() {
    val left = bundle.usernamesLeftBehind
    val now = PlatformCrypto.nowEpochMillis()
    if (left.isEmpty() || now - usernamesLeftBehindAskedAtMs in 0 until LEFT_BEHIND_EVERY_MS) return
    usernamesLeftBehindAskedAtMs = now
    val removed = left.groupBy { it.handle }.flatMap { (handle, entries) ->
        runCatching {
            relayClient().deleteExactHandleOnOperators(handle, entries.map { it.originOperatorUrl }, proofSigner("DELETE", "/v1/handles/$handle")).first
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyList()).map { handle to it }
    }.toSet()
    val next = left.filterNot { (it.handle to it.originOperatorUrl) in removed || now - it.requestedAtMs > LEFT_BEHIND_FOR_MS }
    if (next != left) commitBundle(bundle.copy(usernamesLeftBehind = next))
}

/** Ensure this account has a hardware-sealed X25519 keypair for E2E encrypted username requests. */
internal fun AndroidHaydnBetaController.ensureSealedIntroKeypair(): Pair<String, String> {
    if (bundle.sealedIntroPrivHex.length == 64 && bundle.sealedIntroPubHex.length == 64) {
        return bundle.sealedIntroPrivHex to bundle.sealedIntroPubHex
    }
    val priv = X25519.generatePrivateKey()
    val pub = X25519.publicFromPrivate(priv)
    val privHex = priv.toHexLower()
    val pubHex = pub.toHexLower()
    priv.fill(0)
    commitBundle(bundle.copy(sealedIntroPrivHex = privHex, sealedIntroPubHex = pubHex, usernameKeyNotInBackup = true))
    return privHex to pubHex
}

/** Without a backup of a new key, whoever loses the phone could never read the requests that arrive from then on. */
internal suspend fun requireKeyInBackup(bundle: () -> PersistedBetaBundle, sync: suspend () -> Unit) {
    if (!bundle().usernameKeyNotInBackup) return
    sync()
    if (bundle().usernameKeyNotInBackup) throw IOException("No server has a backup of the username's key yet")
}

/** Only on [servers], because another one may know this account by another name, which this would replace. */
internal suspend fun AndroidHaydnBetaController.registerHandle(servers: List<String>, handle: String, displayName: String): List<String> {
    val (_, pubHex) = ensureSealedIntroKeypair()
    requireKeyInBackup({ bundle }) { syncRecoveryDirectoryLocked(force = false) }
    val nowSecs = PlatformCrypto.nowEpochMillis() / 1000L
    val handleGroupHex = PlatformCrypto.sha256("haydn.handle.pubkey.group.v1|$handle".toByteArray(Charsets.UTF_8)).toHexLower()
    val pkTranscript = "haydn.handle.pubkey.v1|$handle|${bundle.appState.meAccountIdHex}|$pubHex".toByteArray(Charsets.UTF_8)
    val pkProof = signAsyncDeviceDocument(
        groupHex = handleGroupHex,
        scopeLabel = "haydn.handle.pubkey.v1",
        transcriptBytes = pkTranscript,
        expiresSecs = nowSecs + 365L * 86_400L,
    )
    // Zero plaintext display name published to username server; senders seal {display_name, intro_text} to pubHex!
    val body = JSONObject()
        .put("display_name", "")
        .put("sealed_intro_pubkey_hex", pubHex)
        .put("sealed_intro_proof_json", pkProof.toString())
        .toString()
        .toByteArray(Charsets.UTF_8)
    return relayClientFor(servers, through = bundle.appState.relayUrls).registerExactHandle(handle, body, proofSigner("PUT", "/v1/handles/$handle", body))
}

/** What [server] has as this account's username, see [chosenUsername]. */
internal suspend fun AndroidHaydnBetaController.ownUsernameOn(server: String): ExactHandleLookup? {
    val me = bundle.appState.meAccountIdHex
    val chosen = (bundle.publishedHandleBindings.map { it.handle } + bundle.pendingHandlePublications.map { it.handle }).toSet()
    val found = relayClient().fetchOwnHandleOnOperator(me, server, proofSigner("GET", "/v1/handles/account/$me"))
    return chosenUsername(me, chosen, found) { signedUsername(it) }
}

/**
 * [found], if it is a username that the user [chose][chosen] here, or one that a phone of this account signed. Otherwise a
 * server could make one up, and this phone would show it and sign it.
 */
internal suspend fun chosenUsername(
    me: String,
    chosen: Set<String>,
    found: ExactHandleLookup?,
    checkSignature: suspend (ExactHandleLookup) -> Unit,
): ExactHandleLookup? {
    if (found == null || found.accountId != me) return null
    if (found.handle !in chosen) checkSignature(found)
    return found
}

/** Throws if no phone of this account signed the username. It may have been one that is gone, a long time ago. */
private suspend fun AndroidHaydnBetaController.signedUsername(found: ExactHandleLookup) {
    val me = bundle.appState.meAccountIdHex
    val proof = JSONObject(found.sealedIntroProofJson)
    val revision = proof.getInt("statement_revision")
    fun signedUnder() = bundle.myHistory.takeIf { it.accountIdHex == me }?.statements?.getOrNull(revision - 1)
    // After a restore it isn't known yet.
    val statement = signedUnder() ?: keepOwnHistory().let { signedUnder() } ?: throw IOException("This account's earlier phones aren't known yet")
    requireDeviceSignature(
        accountIdHex = me,
        statementJson = statement,
        document = proof,
        groupHex = PlatformCrypto.sha256("haydn.handle.pubkey.group.v1|${found.handle}".toByteArray(Charsets.UTF_8)).toHexLower(),
        scopeLabel = "haydn.handle.pubkey.v1",
        transcriptBytes = "haydn.handle.pubkey.v1|${found.handle}|$me|${found.sealedIntroPubkeyHex.lowercase()}".toByteArray(Charsets.UTF_8),
    )
}

/** Servers can have different ones, for example after a change that one of them missed. Then the [current] one stays. */
internal fun List<PublishedHandleBinding>.usernameToShow(current: String): String? = (firstOrNull { it.handle == current } ?: firstOrNull())?.handle

/** What each of the [servers] has as this account's username. */
internal class UsernameCheck(val published: List<PublishedHandleBinding>, val answered: Set<String>)

/** A server's answer only ever counts for that server, and [renew] gets the one that needs it. */
internal suspend fun checkUsernames(
    servers: List<String>,
    before: List<PublishedHandleBinding>,
    nowMs: Long,
    ask: suspend (server: String) -> ExactHandleLookup?,
    needsNewProof: (ExactHandleLookup) -> Boolean,
    renew: suspend (server: String, username: String) -> Unit,
    onProblem: () -> Unit,
): UsernameCheck {
    val published = before.filterNot { it.originOperatorUrl in servers }.toMutableList()
    val answered = mutableSetOf<String>()
    for (server in servers) {
        val here = before.filter { it.originOperatorUrl == server }
        val asked = runCatching { ask(server) }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            onProblem()
            published += here
        }
        if (asked.isFailure) continue
        answered += server
        val found = asked.getOrNull() ?: continue
        // Also after a restore from a contact list without the key. A new one is kept even if this fails:
        // the server may have it, and requests for it may already be there.
        if (needsNewProof(found)) runCatching { renew(server, found.handle) }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            onProblem()
        }
        published += PublishedHandleBinding(found.handle, server, here.firstOrNull { it.handle == found.handle }?.publishedAtMs ?: nowMs)
    }
    return UsernameCheck(published.distinctBy { it.handle to it.originOperatorUrl }, answered)
}

/** Nobody can send a request to a username whose key was signed by a phone that isn't this one any more, or long ago. */
internal fun AndroidHaydnBetaController.needsNewProof(published: ExactHandleLookup): Boolean =
    published.sealedIntroPubkeyHex.lowercase() != bundle.sealedIntroPubHex || usernameProofEnds(
        published.sealedIntroProofJson,
        bundle.appState.linkedDevices.map { it.deviceIdHex } + bundle.appState.meDeviceIdHex,
        PlatformCrypto.nowEpochMillis() / 1000L,
    )

/** Any of the account's [devices] will do, or two phones would replace each other's proof for ever. */
internal fun usernameProofEnds(proofJson: String, devices: List<String>, nowSecs: Long): Boolean = runCatching {
    val proof = Json.parseToJsonElement(proofJson).jsonObject
    fun field(name: String) = proof.getValue(name).jsonPrimitive
    devices.none { it.equals(field("device").content, ignoreCase = true) } || field("expires").long < nowSecs + 60L * 86_400L
}.getOrDefault(true)

/** Caller holds the writer lock and has already persisted the intent for every target. */
internal suspend fun AndroidHaydnBetaController.publishQueuedHandleInternal(clean: String) {
    val app = bundle.appState
    val nowMs = PlatformCrypto.nowEpochMillis()
    val confirmedOrigins = registerHandle(app.relayUrls, clean, app.meName)
    val confirmedSet = confirmedOrigins.toSet()
    val newBindings = confirmedOrigins.map { op ->
        PublishedHandleBinding(handle = clean, originOperatorUrl = op, publishedAtMs = nowMs)
    }
    val mergedBindings = (
        bundle.publishedHandleBindings.filter { it.handle == clean && it.originOperatorUrl !in confirmedSet } +
            newBindings
        ).distinctBy { it.handle to it.originOperatorUrl }
    // Keep any operator that did NOT return 2xx in pendingHandlePublications for explicit reconciliation!
    val remainingPendingPubs = bundle.pendingHandlePublications.filterNot {
        it.handle == clean && it.originOperatorUrl in confirmedSet
    }
    val mergedRemovals = bundle.pendingHandleRemovals.filterNot {
        it.handle == clean && it.originOperatorUrl in confirmedSet
    }
    // Audit Neon R14-M01: only mark operators that actually confirmed PUT as reconciled!
    val nextReconciledOrigins = (bundle.reconciledHandleDiscoveryOrigins + confirmedOrigins).distinct()
    val allOpsReconciled = app.relayUrls.isNotEmpty() && app.relayUrls.all { it in nextReconciledOrigins }
    val updatedBundle = syncHandleDiscoveryFields(
        bundle.copy(
            publishedHandleBindings = mergedBindings,
            pendingHandlePublications = remainingPendingPubs,
            pendingHandleRemovals = mergedRemovals,
            reconciledHandleDiscoveryOrigins = nextReconciledOrigins,
            handleDiscoveryReconciled = allOpsReconciled,
            appState = bundle.appState.copy(
                meHandle = clean,
                lastSyncLabel = if (remainingPendingPubs.isEmpty()) "@$clean · Public username" else WAITING_FOR_USERNAME,
                lastError = null,
            ),
        ),
    )
    commitBundle(updatedBundle)
    if (remainingPendingPubs.isNotEmpty()) {
        runCatching { reconcilePendingHandlePublicationsInternal() }
    }
    if (mergedRemovals.isNotEmpty()) {
        runCatching { drainPendingHandleRemovalsInternal() }
    }
}

/** A hello and a name that only the owner of the username can open, and this account's signature. */
internal class SealedUsernameRequest(val sealedJson: String, val proofJson: String) {
    /** Older servers expect the first two fields. */
    fun body(requestId: String): String = JSONObject()
        .put("sender_display_name", "")
        .put("intro_text", "")
        .put("sealed_request_json", sealedJson)
        .put("intro_proof_json", proofJson)
        .put("request_id", requestId)
        .toString()
}

internal suspend fun AndroidHaydnBetaController.declineOnServer(relay: HttpRelayClient, request: PendingHandleRequest, block: Boolean) {
    val body = JSONObject()
        .put("accept", false)
        .put("block_sender", block)
        .put("decision_payload", JSONObject.NULL)
        .toString()
        .toByteArray(Charsets.UTF_8)
    val target = "/v1/handles/requests/${request.id}/decision"
    relay.decideHandleRequest(request.id, body, proofSigner("POST", target, body), strictOperatorUrl = request.originOperatorUrl.ifEmpty { null })
}

/**
 * What to ask [found] for a chat with, and its name in the list. Someone who was asked before may have accepted already, on
 * the server that got the request, and that server keeps the first hello. So another try is the same request to the same
 * server. Whoever had the username [name] before keeps their own.
 */
internal fun PersistedBetaBundle.requestTo(name: String, found: ExactHandleLookup, hello: String, nowMs: Long): Pair<String, PendingOutgoingHandleRequest> {
    val another = "$name ${found.accountId}"
    val key = listOf(name, another).firstOrNull { pendingOutgoingHandles[it]?.targetAccount == found.accountId }
    val before = pendingOutgoingHandles[key]
    // After that, the server only knows it if it was accepted, and may be gone itself.
    val first = before?.takeIf { nowMs - it.createdAtMs <= SEND_REQUEST_FOR_MS }
    return (key ?: if (name in pendingOutgoingHandles) another else name) to PendingOutgoingHandleRequest(
        handle = name.substringBefore('@'),
        targetAccount = found.accountId,
        targetDisplayName = "@$name",
        requestId = before?.requestId?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: PlatformCrypto.randomBytes(32).toHexLower(),
        originOperatorUrl = first?.originOperatorUrl?.ifEmpty { null } ?: found.originOperatorUrl,
        createdAtMs = first?.createdAtMs ?: nowMs,
        introText = first?.introText?.ifEmpty { null } ?: hello,
        sealedRequestJson = first?.sealedRequestJson.orEmpty(),
        submitted = first?.submitted == true,
        setup = first?.setup,
    )
}

/** What this account still has to do about usernames on servers where [isLeft]. Answers to its own requests can also come from another server. */
internal fun PersistedBetaBundle.usernameWorkOn(isLeft: (origin: String) -> Boolean): List<String> = buildList {
    fun leaves(server: String) = isLeft(server.trim().trimEnd('/').lowercase())
    appState.pendingHandleRequests.filter { leaves(it.originOperatorUrl) }.forEach { add("incoming handle request #${it.id}") }
    // Audit Codex R11-H04 / R12-H04 / Neon R14-M01: prohibit dropping an operator while our public
    // handle is published, pending publication/removal, OR still unreconciled after restore!
    publishedHandleBindings.filter { leaves(it.originOperatorUrl) }.forEach { add("published handle @${it.handle}") }
    if (pendingHandlePublications.any { leaves(it.originOperatorUrl) }) add(WAITING_FOR_USERNAME)
    if (pendingHandleRemovals.any { leaves(it.originOperatorUrl) }) add(WAITING_TO_REMOVE_USERNAME)
    if (!handleDiscoveryReconciled) {
        val reconciled = reconciledHandleDiscoveryOrigins.map { it.trim().trimEnd('/').lowercase() }
        if (appState.relayUrls.any { leaves(it) && it.trim().trimEnd('/').lowercase() !in reconciled }) add(CHECKING_USERNAME)
    }
}

/** What the signature in a request covers. Older apps sent requests that their server could read. */
internal val PendingHandleRequest.proofScope: String
    get() = if (sealedRequestJson.isNotBlank()) "haydn.handle.intro.v4" else "haydn.handle.intro.v3"

/** Nothing is sent when the account behind [handle] has no verified key to seal it with. */
internal suspend fun AndroidHaydnBetaController.sealUsernameRequest(
    relay: HttpRelayClient,
    handle: String,
    lookup: ExactHandleLookup,
    requestId: String,
    introText: String,
    setup: SetupOffer?,
): SealedUsernameRequest {
    val key = lookup.sealedIntroPubkeyHex.lowercase()
    check(Regex("^[0-9a-f]{64}$").matches(key) && lookup.sealedIntroProofJson.isNotBlank()) { HandlePolicy.CANNOT_SEAL }
    val found = relay.fetchLatestAccountStatementChecked(
        lookup.accountId,
        statementVerifier(),
        requireAllOperators = (relay.operatorUrls.size >= 2),
        allowOutage = true,
    ) as? StatementFetchResult.Found ?: throw IOException("Could not check the account of @$handle")
    verifyStatementJsonAndMeta(lookup.accountId, found.statementJson, null)
    val verified = runCatching {
        verifyPeerAsyncDeviceDocument(
            peerAccountIdHex = lookup.accountId,
            peerLatestStmtJson = found.statementJson,
            docEnvObj = JSONObject(lookup.sealedIntroProofJson),
            groupHex = PlatformCrypto.sha256("haydn.handle.pubkey.group.v1|$handle".toByteArray(Charsets.UTF_8)).toHexLower(),
            scopeLabel = "haydn.handle.pubkey.v1",
            transcriptBytes = "haydn.handle.pubkey.v1|$handle|${lookup.accountId}|$key".toByteArray(Charsets.UTF_8),
            maxLifetimeSecs = 366L * 86_400L,
        )
    }.isSuccess
    check(verified) { HandlePolicy.CANNOT_SEAL }
    val sealed = SealedIntroCrypto.sealUsernameRequest(
        recipientPubKeyHex = key,
        aadString = "haydn.handle_req.v1|$handle|${lookup.accountId}|${bundle.appState.meAccountIdHex}|$requestId",
        displayName = bundle.appState.meName,
        introText = introText,
        setup = setup,
    )
    return SealedUsernameRequest(sealed, signUsernameRequest(handle, lookup.accountId, requestId, sealed))
}

internal fun AndroidHaydnBetaController.signUsernameRequest(handle: String, account: String, requestId: String, sealedJson: String): String {
    val digest = PlatformCrypto.sha256(sealedJson.toByteArray(Charsets.UTF_8)).toHexLower()
    return signAsyncDeviceDocument(
        groupHex = PlatformCrypto.sha256("haydn.handle.group.v1|$handle".toByteArray(Charsets.UTF_8)).toHexLower(),
        scopeLabel = "haydn.handle.intro.v4",
        transcriptBytes = "haydn.handle.v4|$handle|${bundle.appState.meAccountIdHex}|$account|$requestId|$digest".toByteArray(Charsets.UTF_8),
        expiresSecs = PlatformCrypto.nowEpochMillis() / 1000L + 30L * 86_400L,
    ).toString()
}

/** Null when that isn't possible for now. */
internal suspend fun AndroidHaydnBetaController.sealWaitingUsernameRequest(
    relay: HttpRelayClient,
    waiting: PendingOutgoingHandleRequest,
): PendingOutgoingHandleRequest? {
    val server = waiting.originOperatorUrl
    val lookup = (if (server.isEmpty()) relay.lookupExactHandle(waiting.handle) else relay.lookupExactHandleOnOperator(waiting.handle, server))
        ?.takeIf { it.accountId == waiting.targetAccount } ?: return null
    val setup = newSetup()
    val request = try {
        sealUsernameRequest(relay, waiting.handle, lookup, waiting.requestId, waiting.introText, setup?.offer)
    } catch (_: IllegalStateException) {
        return null
    }
    return waiting.copy(sealedRequestJson = request.sealedJson, introProofJson = request.proofJson, senderDisplayName = "", setup = setup)
}
