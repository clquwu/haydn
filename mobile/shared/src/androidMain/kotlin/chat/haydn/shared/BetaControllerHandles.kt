package chat.haydn.shared

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.json.JSONObject

internal suspend fun AndroidHaydnBetaController.reconcilePendingHandlePublicationsInternal(): Int {
    val pending = bundle.pendingHandlePublications
    if (pending.isEmpty()) return 0
    val meAcct = bundle.appState.meAccountIdHex
    val nowMs = PlatformCrypto.nowEpochMillis()
    val nextPublished = bundle.publishedHandleBindings.toMutableList()
    val stillPending = mutableListOf<PendingHandlePublication>()
    val refused = mutableListOf<PendingHandlePublication>()
    for (entry in pending) {
        val op = entry.originOperatorUrl
        if (!entry.isTime(nowMs)) {
            stillPending += entry
            continue
        }
        if (entry.isPutBack) usernamesPutBackAtMs[op] = nowMs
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
            PendingHandlePublication.Outcome.TAKEN -> refused += entry
            PendingHandlePublication.Outcome.ABSENT -> Unit
        }
    }
    val dedupPub = nextPublished.distinctBy { it.handle to it.originOperatorUrl }
    if (stillPending != pending || dedupPub != bundle.publishedHandleBindings) {
        commitBundle(
            syncHandleDiscoveryFields(
                bundle.copy(
                    publishedHandleBindings = dedupPub,
                    pendingHandlePublications = stillPending,
                    handleDiscoveryReconciled = stillPending.none { it.isTime(nowMs) } && bundle.handleDiscoveryReconciled,
                ).withOldUsernameAfter(refused, nowMs),
            ),
        )
    }
    return bundle.pendingHandlePublications.count { it.isTime(nowMs) }
}

/** Whether a server should get the username now. One that lost it lately again has to wait. */
internal fun PersistedBetaBundle.hasUsernameToSend(nowMs: Long): Boolean = pendingHandlePublications.any { it.isTime(nowMs) }

/** Nobody ends up without a username because the new one turned out to be taken after the old one was given up. */
internal fun PersistedBetaBundle.withOldUsernameAfter(refused: List<PendingHandlePublication>, nowMs: Long): PersistedBetaBundle {
    val old = refused.firstNotNullOfOrNull { it.insteadOf } ?: return this
    if (refused.none { it.handle == appState.meHandle }) return this
    // One server has the new name, or may still give it out.
    if ((publishedHandleBindings.map { it.handle } + pendingHandlePublications.map { it.handle }).any { it == appState.meHandle }) return this
    return copy(
        pendingHandlePublications = pendingHandlePublications + appState.relayUrls.map { PendingHandlePublication(old, it, nowMs, onboardingDisplayName = appState.meName) },
        pendingHandleRemovals = pendingHandleRemovals.filterNot { it.handle == old && it.originOperatorUrl in appState.relayUrls },
        givenUpUsernameHashesAtMs = givenUpUsernameHashesAtMs - usernameHash(old),
        appState = appState.copy(meHandle = old),
    )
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
    requeueDiscoveredAsRemoval: Boolean = false,
    extraRelevantOperators: List<String> = emptyList(),
): Int {
    val nowMs = PlatformCrypto.nowEpochMillis()
    leaveWhatOthersChose()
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
    val dropped = mutableListOf<PublishedHandleBinding>()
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
                if (requeueDiscoveredAsRemoval || bundle.isGivenUp(found.handle) && !bundle.isChosenElsewhere(found)) extraRemovals += PendingHandleRemoval(found.handle, op, nowMs)
                else nextPublished += PublishedHandleBinding(found.handle, op, existingTs)
            } else if (!requeueDiscoveredAsRemoval) {
                dropped += bundle.publishedHandleBindings.filter { it.originOperatorUrl == op }
            }
        }
    }

    val mergedRemovals = (bundle.pendingHandleRemovals + extraRemovals)
        .distinctBy { it.handle to it.originOperatorUrl }
    val dedupPublished = nextPublished.distinctBy { it.handle to it.originOperatorUrl }
    val nextPending = bundle.withPutBack(dropped, dedupPublished, nowMs, usernamesPutBackAtMs)
    val isAllSent = nextPending.none { it.isTime(nowMs) }
    val allVerified = !anyPostErr &&
        mergedRemovals.isEmpty() &&
        isAllSent &&
        relevantOperators.all { it in verifiedOps }
    val nextReconciled = verifiedOps.filter { it in app.relayUrls }
    val nextHandleName = dedupPublished.usernameToShow(app.meHandle)
        ?: nextPending.firstOrNull()?.handle
        ?: if (allVerified) "" else bundle.appState.meHandle
    commitBundle(
        syncHandleDiscoveryFields(
            bundle.copy(
                publishedHandleBindings = dedupPublished,
                pendingHandlePublications = nextPending,
                pendingHandleRemovals = mergedRemovals,
                reconciledHandleDiscoveryOrigins = nextReconciled,
                handleDiscoveryReconciled = !anyPostErr &&
                    mergedRemovals.isEmpty() &&
                    isAllSent &&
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
    val handleGroupHex = SetupTexts.usernameKeySubject(handle)
    val pkTranscript = SetupTexts.usernameKey(handle, bundle.appState.meAccountIdHex, pubHex)
    val pkProof = signAsyncDeviceDocument(
        groupHex = handleGroupHex,
        scopeLabel = SetupTexts.USERNAME_KEY_SCOPE,
        transcriptBytes = pkTranscript,
        expiresSecs = nowSecs + USERNAME_PROOF_SECS,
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
    // Another phone may have signed one that this one gave up, and that has to be true each time.
    val chosen = (bundle.publishedHandleBindings.map { it.handle } + bundle.pendingHandlePublications.map { it.handle }).filterNot(bundle::isGivenUp).toSet()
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
    val proof = JSONObject(requireShallowJson(found.sealedIntroProofJson))
    val revision = proof.getInt("statement_revision")
    fun signedUnder() = bundle.myHistory.takeIf { it.accountIdHex == me }?.statements?.getOrNull(revision - 1)
    // After a restore it isn't known yet.
    val statement = signedUnder() ?: keepOwnHistory().let { signedUnder() } ?: throw IOException("This account's earlier phones aren't known yet")
    requireDeviceSignature(
        accountIdHex = me,
        statementJson = statement,
        document = proof,
        groupHex = SetupTexts.usernameKeySubject(found.handle),
        scopeLabel = SetupTexts.USERNAME_KEY_SCOPE,
        transcriptBytes = SetupTexts.usernameKey(found.handle, me, found.sealedIntroPubkeyHex.lowercase()),
    )
}

private const val USERNAME_PROOF_SECS = 365L * 86_400L

/**
 * The user removed this username here, or changed it. A server that was off or had an old backup can still have it, or show it
 * again. Then it is removed there. This phone never signs or publishes it again, whatever other phones the account has, until
 * the user publishes it here.
 */
internal fun PersistedBetaBundle.isGivenUp(handle: String): Boolean = givenUpAtMs(handle) != null

internal fun PersistedBetaBundle.givenUpAtMs(handle: String): Long? = givenUpUsernameHashesAtMs[usernameHash(handle)]

/** Short, because none is ever left out: a server could bring back one that this phone has forgotten. */
internal fun usernameHash(handle: String): String =
    PlatformCrypto.sha256("haydn.username.given.up|$handle".toByteArray(Charsets.UTF_8)).copyOf(8).toHexLower()

internal fun PersistedBetaBundle.withGivenUp(usernames: List<String>, nowMs: Long): PersistedBetaBundle =
    copy(givenUpUsernameHashesAtMs = givenUpUsernameHashesAtMs + usernames.associate { usernameHash(it) to nowMs })

private val PersistedBetaBundle.hasOtherDevices: Boolean get() = appState.linkedDevices.any { !it.isCurrentDevice }

/**
 * Another phone of this account, which it still has, signed the username after it was given up here. So the user wants it again:
 * this phone shows it and leaves it alone. The caller has checked the signature, see [chosenUsername].
 */
internal fun PersistedBetaBundle.isChosenElsewhere(found: ExactHandleLookup): Boolean {
    val givenUpAtMs = givenUpAtMs(found.handle) ?: return false
    return runCatching {
        val proof = Json.parseToJsonElement(found.sealedIntroProofJson).jsonObject
        fun field(name: String) = proof.getValue(name).jsonPrimitive
        val signedAtMs = (field("expires").long - USERNAME_PROOF_SECS) * 1_000
        appState.linkedDevices.any { !it.isCurrentDevice && it.deviceIdHex.equals(field("device").content, ignoreCase = true) } && signedAtMs > givenUpAtMs
    }.getOrDefault(false)
}

/** A server that was silent when the user removed a username may have it from another phone by now. There it stays. */
private suspend fun AndroidHaydnBetaController.leaveWhatOthersChose() {
    if (!bundle.hasOtherDevices) return
    val theirs = bundle.pendingHandleRemovals.filter { bundle.isGivenUp(it.handle) }.groupBy { it.originOperatorUrl }.flatMap { (server, removals) ->
        val found = runCatching { ownUsernameOn(server) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        removals.filter { found != null && it.handle == found.handle && bundle.isChosenElsewhere(found) }
    }
    if (theirs.isNotEmpty()) commitBundle(syncHandleDiscoveryFields(bundle.copy(pendingHandleRemovals = bundle.pendingHandleRemovals - theirs.toSet())))
}

/** Servers can have different ones, for example after a change that one of them missed. Then the [current] one stays. */
internal fun List<PublishedHandleBinding>.usernameToShow(current: String): String? = (firstOrNull { it.handle == current } ?: firstOrNull())?.handle

/** What each of the servers has as this account's username. Those that had one before and have none now are in [dropped]. */
internal class UsernameCheck(
    val published: List<PublishedHandleBinding>,
    val answered: Set<String>,
    val dropped: List<PublishedHandleBinding>,
    /** The servers with a username that this phone gave up and another one chose, see [isChosenElsewhere]. */
    val chosenElsewhere: Set<String> = emptySet(),
)

/**
 * What waits to be published, with what a server lost. A server forgets the username of somebody who wasn't there for a year, but
 * gives it to nobody else. This phone may only have been off, so it puts the username back. If it did so [lately][putBackAtMs], it
 * waits until a day is over. Not if there is a second device, because the user may have removed it there.
 */
internal fun PersistedBetaBundle.withPutBack(
    dropped: List<PublishedHandleBinding>, published: List<PublishedHandleBinding>, nowMs: Long, putBackAtMs: Map<String, Long>,
): List<PendingHandlePublication> {
    val there = published.mapTo(HashSet()) { it.handle to it.originOperatorUrl }
    val waiting = pendingHandlePublications.filterNot { it.isPutBack && (hasOtherDevices || (it.handle to it.originOperatorUrl) in there) }
    if (hasOtherDevices) return waiting
    val lost = dropped.filter { one -> one.handle == appState.meHandle && !isGivenUp(one.handle) && pendingHandleRemovals.none { it.handle == one.handle } }
    return (waiting + lost.map {
        val from = maxOf(nowMs, putBackAtMs[it.originOperatorUrl]?.plus(PendingHandlePublication.PUT_BACK_EVERY_MS) ?: 0L)
        PendingHandlePublication(it.handle, it.originOperatorUrl, nowMs, onboardingDisplayName = appState.meName, notBeforeMs = from)
    }).distinctBy { it.handle to it.originOperatorUrl }
}

/** After each of the [servers] was asked. Nothing goes out here, it only says what is waiting. */
internal fun PersistedBetaBundle.withUsernames(check: UsernameCheck, servers: List<String>, nowMs: Long, putBackAtMs: Map<String, Long>): PersistedBetaBundle {
    // Without an answer, everything about a server stays as it was.
    val (stillThere, published) = check.published.partition {
        isGivenUp(it.handle) && it.originOperatorUrl in check.answered && it.originOperatorUrl !in check.chosenElsewhere
    }
    val pending = withPutBack(check.dropped, published, nowMs, putBackAtMs)
    val removals = (pendingHandleRemovals + stillThere.map { PendingHandleRemoval(it.handle, it.originOperatorUrl, nowMs) })
        .distinctBy { it.handle to it.originOperatorUrl }
    // A look that fails makes nothing unknown that was known before. Otherwise the account would ask again as soon as the phone is
    // unlocked or has another network, and a server could tell from the time whose chats these are.
    val known = servers.filter { it in check.answered || it in reconciledHandleDiscoveryOrigins }
    val allAnswered = stillThere.isEmpty() && servers.all { it in check.answered }
    val allReconciled = stillThere.isEmpty() && (handleDiscoveryReconciled || servers.all { it in known })
    return copy(
        publishedHandleBindings = published,
        pendingHandlePublications = pending,
        pendingHandleRemovals = removals,
        reconciledHandleDiscoveryOrigins = known,
        handleDiscoveryReconciled = allReconciled,
        appState = appState.copy(
            meHandle = published.usernameToShow(appState.meHandle) ?: pending.firstOrNull()?.handle
                ?: if (allAnswered && removals.isEmpty()) "" else appState.meHandle,
        ),
    )
}

/** A server's answer only ever counts for that server, and [renew] gets the one that needs it. */
internal suspend fun checkUsernames(
    servers: List<String>,
    before: List<PublishedHandleBinding>,
    nowMs: Long,
    ask: suspend (server: String) -> ExactHandleLookup?,
    needsNewProof: (ExactHandleLookup) -> Boolean,
    isChosenElsewhere: (ExactHandleLookup) -> Boolean,
    renew: suspend (server: String, username: String) -> Unit,
    onProblem: () -> Unit,
): UsernameCheck {
    val published = before.filterNot { it.originOperatorUrl in servers }.toMutableList()
    val answered = mutableSetOf<String>()
    val dropped = mutableListOf<PublishedHandleBinding>()
    val chosenElsewhere = mutableSetOf<String>()
    for (server in servers) {
        val here = before.filter { it.originOperatorUrl == server }
        val asked = runCatching { ask(server) }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            onProblem()
            published += here
        }
        if (asked.isFailure) continue
        answered += server
        val found = asked.getOrNull()
        if (found == null) {
            dropped += here
            continue
        }
        if (isChosenElsewhere(found)) chosenElsewhere += server
        // Also after a restore from a contact list without the key. A new one is kept even if this fails:
        // the server may have it, and requests for it may already be there.
        if (needsNewProof(found)) runCatching { renew(server, found.handle) }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            onProblem()
        }
        published += PublishedHandleBinding(found.handle, server, here.firstOrNull { it.handle == found.handle }?.publishedAtMs ?: nowMs)
    }
    return UsernameCheck(published.distinctBy { it.handle to it.originOperatorUrl }, answered, dropped, chosenElsewhere)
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

/**
 * After a server refused the new name [refused]: everything about the username is as it was [before]. Servers in [mayHaveIt]
 * may have replaced the old name already, so the new one goes from them and they get the old one again.
 */
internal fun PersistedBetaBundle.withUsernameFrom(before: PersistedBetaBundle, refused: String, mayHaveIt: List<String>, nowMs: Long): PersistedBetaBundle {
    val hadIt = (before.publishedHandleBindings.map { it.handle to it.originOperatorUrl } + before.pendingHandlePublications.map { it.handle to it.originOperatorUrl })
        .filter { (handle, _) -> handle == refused }.map { it.second }
    val undo = mayHaveIt - hadIt.toSet()
    val old = before.publishedHandleBindings.filter { it.originOperatorUrl in undo && it.handle == before.appState.meHandle }
    return copy(
        publishedHandleBindings = before.publishedHandleBindings - old.toSet(),
        pendingHandlePublications = (
            before.pendingHandlePublications + old.map { PendingHandlePublication(it.handle, it.originOperatorUrl, nowMs, onboardingDisplayName = before.appState.meName) }
            ).distinctBy { it.handle to it.originOperatorUrl },
        pendingHandleRemovals = (before.pendingHandleRemovals + undo.map { PendingHandleRemoval(refused, it, nowMs) })
            .distinctBy { it.handle to it.originOperatorUrl },
        givenUpUsernameHashesAtMs = before.givenUpUsernameHashesAtMs,
        reconciledHandleDiscoveryOrigins = before.reconciledHandleDiscoveryOrigins - undo.toSet(),
        handleDiscoveryReconciled = before.handleDiscoveryReconciled && undo.isEmpty(),
        appState = appState.copy(meHandle = before.appState.meHandle, lastSyncLabel = before.appState.lastSyncLabel),
    ).run { if (undo.isNotEmpty() && hadIt.isEmpty()) withGivenUp(listOf(refused), nowMs) else this }
}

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
    fun body(requestId: String): String = JSONObject()
        .put("sealed_request_json", sealedJson)
        .put("intro_proof_json", proofJson)
        .put("request_id", requestId)
        .toString()
}

internal suspend fun AndroidHaydnBetaController.declineOnServer(relay: HttpRelayClient, request: PendingHandleRequest) {
    val body = JSONObject()
        .put("accept", false)
        .put("decision_payload", JSONObject.NULL)
        .toString()
        .toByteArray(Charsets.UTF_8)
    val target = "/v1/handles/requests/${request.id}/decision"
    relay.decideHandleRequest(request.id, body, proofSigner("POST", target, body), strictOperatorUrl = request.originOperatorUrl.ifEmpty { null })
}

/** What a request by username needs before it can be sealed: see [PendingOutgoingHandleRequest.askedBy]. */
internal class AskingAccounts(val askedBy: ChatAccount, val me: ChatAccount, val replyKeyHex: String)

/**
 * What to ask [found] for a chat with, and its name in the list. Someone who was asked before may have accepted already, on
 * the server that got the request, and that server keeps the first hello. So another try is the same request to the same
 * server. Whoever had the username [name] before keeps their own. [take] gets accounts for the first one on a server.
 */
internal inline fun PersistedBetaBundle.requestTo(
    name: String, found: ExactHandleLookup, hello: String, nowMs: Long, take: (server: String) -> AskingAccounts,
): Pair<String, PendingOutgoingHandleRequest> {
    val another = "$name ${found.accountId}"
    val key = listOf(name, another).firstOrNull { pendingOutgoingHandles[it]?.targetAccount == found.accountId }
    val before = pendingOutgoingHandles[key]
    // After that, the server only knows it if it was accepted, and may be gone itself.
    val first = before?.takeIf { nowMs - it.createdAtMs <= SEND_REQUEST_FOR_MS }
    val server = first?.originOperatorUrl?.ifEmpty { null } ?: found.originOperatorUrl
    // An answer can still come to those of the one before.
    val accounts = before?.let { AskingAccounts(it.askedBy, it.me, it.replyKeyHex) } ?: take(server)
    return (key ?: if (name in pendingOutgoingHandles) another else name) to PendingOutgoingHandleRequest(
        handle = name.substringBefore('@'),
        targetAccount = found.accountId,
        targetDisplayName = "@$name",
        requestId = before?.requestId ?: PlatformCrypto.randomBytes(32).toHexLower(),
        originOperatorUrl = server,
        createdAtMs = first?.createdAtMs ?: nowMs,
        introText = first?.introText?.ifEmpty { null } ?: hello,
        sealedRequestJson = first?.sealedRequestJson.orEmpty(),
        submitted = first?.submitted == true,
        setup = first?.setup,
        askedBy = accounts.askedBy,
        me = accounts.me,
        replyKeyHex = accounts.replyKeyHex,
    )
}

internal suspend fun AndroidHaydnBetaController.takeAskingAccounts(server: String): AskingAccounts {
    val servers = if (server.isEmpty()) bundle.appState.relayUrls else listOf(server)
    val asks = takeChatAccount(servers)
    // Taken in two steps, or it would be the same one twice. Nothing is lost if this stops in between.
    commitBundle(bundle.withoutSpare(asks))
    return AskingAccounts(asks, takeChatAccount(servers), ChatIdentity.newReplyKey())
}

/**
 * Lets the other person's account [peerSide] into the chat that [answer] opens, and returns the answer as the server gets it:
 * sealed, so it learns nothing from it about the chat and its mailboxes. [about] is the invite's code or the request's number.
 */
private suspend fun AndroidHaydnBetaController.letInAndSeal(answer: String, about: String, peerSide: String, replyKeyHex: String, server: String): ByteArray {
    val group = JSONObject(answer).getString("group")
    // Without a key this throws, so an answer never goes out in a form that the server can read.
    val shown = ChatIdentity.hide(answer, replyKeyHex, about, group)
    relayClientForChat(server).letIn(group, peerSide, proofForJoiner(group, peerSide), strictOperatorUrl = server.ifEmpty { null })
    return JSONObject().put("accept", true).put("decision_payload", shown).toString().toByteArray(Charsets.UTF_8)
}

/** Accepts request [requestId]. The one who asked did that with an account that was only for asking. */
internal suspend fun AndroidHaydnBetaController.sendHandleAnswer(requestId: Long, answer: String, peerSide: String, replyKeyHex: String, server: String) {
    val body = letInAndSeal(answer, JSONObject(answer).getString("request_id"), peerSide, replyKeyHex, server)
    val target = "/v1/handles/requests/$requestId/decision"
    relayClient().decideHandleRequest(requestId, body, proofSigner("POST", target, body), strictOperatorUrl = server.ifEmpty { null })
}

/** Accepts whoever took the invite [token]. [me] is the account that made it, which may be gone from the list of invites by now. */
internal suspend fun AndroidHaydnBetaController.sendInviteAnswer(
    token: String, answer: String, peerSide: String, replyKeyHex: String, server: String, me: ChatAccount,
) {
    val body = letInAndSeal(answer, token, peerSide, replyKeyHex, server)
    relayClient().decideInvite(token, body, proofSigner("POST", "/v1/invites/$token/decision", body, me), strictOperatorUrl = server.ifEmpty { null })
}

private fun AndroidHaydnBetaController.proofForJoiner(group: String, account: String): OperatorProofSigner =
    proofSigner("PUT", "/v1/delivery/groups/$group/joiner", HttpRelayClient.joinerBody(account))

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

internal const val HANDLE_REQUEST_SCOPE = "haydn.handle.intro.v4"

/** Only its owner can open it, and it says who asks. Nothing else is looked at. */
internal val PendingHandleRequest.isSealed: Boolean
    get() = sealedRequestJson.isNotBlank() && introProofJson.isNotBlank() && Regex("^[0-9a-f]{64}$").matches(clientRequestId)

/** What the signature in a request to [account] covers. */
internal fun PendingHandleRequest.transcript(account: String): ByteArray = usernameTranscript(handle, asker, account, clientRequestId, sealedRequestJson)

private fun usernameTranscript(handle: String, asker: String, account: String, requestId: String, sealedJson: String): ByteArray {
    val digest = PlatformCrypto.sha256(sealedJson.toByteArray(Charsets.UTF_8)).toHexLower()
    return "haydn.handle.v4|$handle|$asker|$account|$requestId|$digest".toByteArray(Charsets.UTF_8)
}

/** Nothing is sent when the account behind [handle] has no verified key to seal it with. */
internal suspend fun AndroidHaydnBetaController.sealUsernameRequest(
    relay: HttpRelayClient,
    handle: String,
    lookup: ExactHandleLookup,
    requestId: String,
    introText: String,
    setup: SetupOffer?,
    askedBy: ChatAccount,
    me: ChatAccount,
    replyKeyHex: String,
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
            groupHex = SetupTexts.usernameKeySubject(handle),
            scopeLabel = SetupTexts.USERNAME_KEY_SCOPE,
            transcriptBytes = SetupTexts.usernameKey(handle, lookup.accountId, key),
            maxLifetimeSecs = 366L * 86_400L,
        )
    }.isSuccess
    check(verified) { HandlePolicy.CANNOT_SEAL }
    val sealed = SealedIntroCrypto.sealUsernameRequest(
        recipientPubKeyHex = key,
        aadString = SetupTexts.sealedRequest(handle, lookup.accountId, askedBy.accountIdHex, requestId),
        displayName = bundle.appState.meName,
        introText = introText,
        setup = setup,
        who = whoAsks(requestId, me, lookup.accountId, askedSide = "", replyKeyHex, tellSide = true),
    )
    return SealedUsernameRequest(sealed, signUsernameRequest(handle, lookup.accountId, requestId, sealed, askedBy))
}

internal fun AndroidHaydnBetaController.signUsernameRequest(handle: String, account: String, requestId: String, sealedJson: String, askedBy: ChatAccount): String =
    signAsyncDeviceDocument(
        groupHex = SetupTexts.requestSubject(handle),
        scopeLabel = HANDLE_REQUEST_SCOPE,
        transcriptBytes = usernameTranscript(handle, askedBy.accountIdHex, account, requestId, sealedJson),
        expiresSecs = PlatformCrypto.nowEpochMillis() / 1000L + 30L * 86_400L,
        me = askedBy,
    ).toString()
