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

/** What the start of a sync found out, for the turns after it. */
private class SyncRound(
    val accountIdHex: String,
    val issues: MutableList<String>,
    val ownFresh: Boolean,
    /** The chats to look at, or null for all of them and the account itself. */
    val only: List<String>? = null,
) {
    /** Which contacts' accounts were checked in this sync, and whether that worked. */
    val peerFresh = mutableMapOf<String, Boolean>()
    /** Chats where something could be left on the server. */
    val unread = mutableSetOf<String>()
    /** Set while the current chat has more to send than fits into one turn. */
    var goOnAfter: Long? = null
}

/**
 * A full sync takes many turns with the account, one per chat, or more where a lot waits to be sent. Sending,
 * answering and hanging up only ever wait for the current turn, not for all of them.
 *
 * Keep the steps separate functions as well: Android mishandles errors in a function of more than 65,536
 * instructions, and never compiles one half that size.
 */
internal suspend fun AndroidHaydnBetaController.syncNowInternal(): Result<Unit> = syncMutex.withLock {
    if (state.value.accountDeletion != null) return@withLock Result.success(Unit)
    val startedAtMs = android.os.SystemClock.elapsedRealtime()
    checkIfOtherHungUp()
    // First, because nothing is asked or read before. If it fails, [beginSync] says why.
    if (stateStore.needsReload) serializedTx { if (stateStore.needsReload) runCatching { reloadState() } }
    val forCall = serializedTx { onlyReadsCall() }
    val (news, mail) = if (forCall) null to emptyMap() else coroutineScope {
        val mail = async { runCatching { readLinkedBrowsers() }.getOrDefault(emptyMap()) }
        askWhatChanged() to mail.await()
    }
    syncQuilibrium(news)
    if (!forCall) syncAccountNews(serversTell = news != null && news.silent.isEmpty())
    val (known, needsAll) = if (forCall) null to false else serializedTx {
        changeMemory.last = news
        runCatching { beginSync(news, mail, startedAtMs) }
    }.getOrElse { return@withLock Result.failure(it) }
    val sync = known ?: (if (needsAll) beginFullSync(news) else Result.success(null))
        .getOrElse { return@withLock Result.failure(it) }
        ?: serializedTx { beginSyncWithoutServers() }
        ?: return@withLock Result.success(Unit)
    for (groupId in sync.only ?: serializedTx { bundle.conversationMeta.keys.toList() }) {
        do serializedTx {
            val after = sync.goOnAfter
            sync.goOnAfter = null
            if (bundle.appState.meAccountIdHex == sync.accountIdHex) {
                sync.unread += groupId
                fun readTo() = bundle.conversationMeta[groupId]?.messageCursor
                val before = readTo()
                val finished = syncChat(groupId, sync, after)
                changeMemory.looked(groupId, finished, broughtSomething = readTo() != before)
                if (sync.goOnAfter == null) news?.chats?.get(groupId)?.let { mark -> changeMemory.watch.looked(groupId, mark, finished) }
            }
        } while (sync.goOnAfter != null)
    }
    serializedTx { if (bundle.appState.meAccountIdHex == sync.accountIdHex) noteRead(startedAtMs, sync.unread) }
    for (step in finishingSteps) {
        serializedTx { if (bundle.appState.meAccountIdHex == sync.accountIdHex) runCatching { step(sync) } }
    }
    serializedTx {
        if (sync.only == null) news?.account?.forEach { (name, mark) -> changeMemory.watch.looked(name, mark, sync.issues.isEmpty()) }
        runCatching { if (bundle.appState.meAccountIdHex == sync.accountIdHex) reportSync(sync) }
    }
}

/** A locked phone only alerts what came after this. Chats that still have [unread] messages stay where they were. */
private fun AndroidHaydnBetaController.noteRead(startedAtMs: Long, unread: Collection<String>) {
    readUpTo = readUpTo.after(startedAtMs, unread.map { wakeChannel(it, bundle.appState.meAccountIdHex) })
}

/** The chats to look at, if the server said which, and whether everything has to be looked at. */
private suspend fun AndroidHaydnBetaController.beginSync(news: News?, mail: Map<String, BrowserMail>, startedAtMs: Long): Pair<SyncRound?, Boolean> {
    // A save was cut off, for example by locking the phone. Only the disk knows whether it went through.
    if (stateStore.needsReload) {
        reloadState()
    }
    val app = bundle.appState
    if (!app.isOnboarded || app.storageInitState != StorageInitState.READY) return null to false
    settleRinging()
    // First, so messages also disappear on time while offline.
    runCatching { purgeExpiredMessagesLocked(PlatformCrypto.nowEpochMillis()) }
    holdUps.keepOnly { bundle.outboxDrafts.values.flatMapTo(HashSet()) { drafts -> drafts.filter { it.isWaiting }.map { it.eventIdHex } } }
    serveLinkedBrowsersLocked(mail)

    val chats = news?.let { chatsWithNews(it) }
    if (chats != null) {
        if (chats.isEmpty()) {
            noteRead(startedAtMs, emptyList())
            showSynced(syncedLabel())
            return null to false
        }
        return beginShortSync(chats) to false
    }

    // For servers that can't say what changed. Active-chat fast-path: while the user is inside an enrolled, healthy chat with no pending
    // account/invite/username housekeeping, poll ONLY the active conversation (with strict
    // self + peer statement freshness checks preserved!) and run full multi-endpoint housekeeping
    // every 6s so 1.5s active-thread polling never stalls Send taps behind txMutex.
    val nowTickMs = PlatformCrypto.nowEpochMillis()
    val fgId = foregroundThreadConversationId
    val fgMeta = fgId?.let { bundle.conversationMeta[it] }
    val hasPendingHousekeeping =
        hasUnfinishedRequests(nowTickMs) ||
        bundle.pendingOutgoingInvites.values.any { !it.groupOnly } ||
        bundle.heldInviteRequests.values.any { !it.groupOnly } ||
        bundle.pendingOutgoingHandles.any { (key, request) -> request.isToSend(nowTickMs) || isTimeToAsk(key, request.createdAtMs, nowTickMs) }
    val canUseActiveThreadFastPath =
        (news == null || news.silent.isNotEmpty()) &&
        fgId != null &&
        fgMeta != null &&
        fgMeta.enrollmentComplete &&
        fgMeta.pendingFinalizedAckJson.isEmpty() &&
        !isConversationFenced(fgId) &&
        app.relayConnected &&
        !hasPendingHousekeeping &&
        (nowTickMs - lastFullHousekeepingAtMs) < 6_000L
    if (canUseActiveThreadFastPath) {
        val activeId = fgId!!
        val activeMeta = fgMeta!!
        var read = false
        val fastRes = runCatching {
            val hasDrafts = bundle.outboxDrafts[activeId].orEmpty().isNotEmpty()
            val reconcileOk = if (hasDrafts) {
                // reconcileOutboxDrafts enforces strict own + peer statement freshness before sending
                reconcileOutboxDrafts(activeMeta)
            } else {
                refreshStatementsStrict(activeMeta.peerAccountIdHex)
                !isConversationFenced(activeId)
            }
            if (!reconcileOk || hasUnsent(activeId)) {
                if (isConversationFenced(activeId)) return@runCatching
                error("Active-chat reconciliation incomplete")
            }
            val afterReconcile = bundle.conversationMeta[activeId] ?: activeMeta
            if (!isConversationFenced(activeId)) {
                read = pollConversationMessages(afterReconcile)
            }
        }
        if (fastRes.isSuccess) {
            noteRead(startedAtMs, if (read) bundle.conversationMeta.keys - activeId else bundle.conversationMeta.keys)
            return null to false
        }
        // On any failure (e.g. server went offline), fall through immediately to full syncNow()
        // so health status and full error reconciliation run right away.
    }

    return null to true
}

/** What a full sync has to know from one step to the next. */
private class FullSync(val accountIdHex: String, val hasNews: Boolean) {
    val issues = mutableListOf<String>()
    var ownFresh = false
    /** Whether every server said which requests there are. */
    var knowsRequests = true
}

/**
 * Everything about the account itself. Every step gets its own turn, because each one waits for servers. Null without a
 * connection.
 */
private suspend fun AndroidHaydnBetaController.beginFullSync(news: News?): Result<SyncRound?> = runCatching {
    val issue = runCatching { checkServers() }.exceptionOrNull()?.let { "checking the server connection" }
    val sync = serializedTx {
        noteServersThatAreDown()
        FullSync(bundle.appState.meAccountIdHex, news?.account.orEmpty().any { (name, mark) -> changeMemory.watch.hasNews(name, mark) })
            .apply { issue?.let { issues += it } }
            // Without any server, each of the steps would only wait in vain.
            .takeIf { bundle.appState.relayConnected }
    } ?: return@runCatching null
    for (step in accountSteps) {
        var triesLeft = 3
        do {
            var finished = true
            val issuesBefore = sync.issues.size
            // Another account can have been restored between two steps.
            val goesOn = serializedTx {
                (bundle.appState.isOnboarded && bundle.appState.meAccountIdHex == sync.accountIdHex).also {
                    if (it) finished = givingWay.during { step(sync) }
                }
            }
            if (!goesOn) return@runCatching null
            // Only the user's message was in the way, not a server.
            if (!finished) while (sync.issues.size > issuesBefore) sync.issues.removeAt(sync.issues.lastIndex)
        } while (!finished && --triesLeft > 0)
    }
    SyncRound(sync.accountIdHex, sync.issues, sync.ownFresh)
}

/** In this order: the own account is checked before any chat is set up or read (Audit R2-C02, H-01, R3-H02). */
private val accountSteps: List<suspend AndroidHaydnBetaController.(FullSync) -> Unit> = listOf(
    { publishStatement(relayClient(), bundle.appState, it.issues) },
    { sync ->
        if (!updateChatServers()) sync.issues += "updating the server of a chat"
        runCatching { checkRemovalEverywhere() }
    },
    { checkOwnUsernames(relayClient(), bundle.appState, it.issues) },
    { replayOwnerDecisions(it.issues) },
    { lookForInviteRequests(it) },
    { lookForHandleRequests(it) },
    { sync -> if (sync.knowsRequests) reclaimGroupRegistrations(relayClient(), PlatformCrypto.nowEpochMillis()) },
    { checkOwnAccount(it) },
    { sendHeldInviteRequests(it.issues) },
    { advanceOutgoingInvites(relayClient(), bundle.appState, PlatformCrypto.nowEpochMillis(), it.issues) },
    { advanceOutgoingHandles(relayClient(), bundle.appState, PlatformCrypto.nowEpochMillis(), it.issues, it.hasNews) },
)

/** Saved in the same turn, or a request answered in between would come back. */
private suspend fun AndroidHaydnBetaController.lookForInviteRequests(sync: FullSync) {
    val slots = freeInviteSlots(PlatformCrypto.nowEpochMillis(), sync.issues)
    val (verified, all, failedOrigins) = checkInviteRequests(relayClient(), bundle.appState, slots, sync.issues)
    val incoming = all.filter { verified[it.token]?.senderAccount !in bundle.blockedAccounts }
    if (failedOrigins.isNotEmpty()) sync.knowsRequests = false
    val before = bundle.appState.pendingRequests.mapTo(HashSet()) { it.token }
    val toNotify = bundle.unnotifiedIncomingKeys.withRequests("inv|", incoming.map { it.token }, before)
    if (verified != bundle.verifiedIntroductions || toNotify != bundle.unnotifiedIncomingKeys || incoming != bundle.appState.pendingRequests) commitBundle(
        bundle.copy(
            verifiedIntroductions = verified,
            unnotifiedIncomingKeys = toNotify,
            appState = bundle.appState.copy(pendingRequests = incoming),
        ),
    )
}

/** Saved in the same turn, as above. */
private suspend fun AndroidHaydnBetaController.lookForHandleRequests(sync: FullSync) {
    val (incoming, failedOrigins) = checkHandleRequests(relayClient(), bundle.appState, sync.issues)
    if (failedOrigins.isNotEmpty()) sync.knowsRequests = false
    fun key(request: PendingHandleRequest) = "${request.originOperatorUrl}|${request.id}"
    val before = bundle.appState.pendingHandleRequests.mapTo(HashSet(), ::key)
    val toNotify = bundle.unnotifiedIncomingKeys.withRequests("hreq|", incoming.map(::key), before)
    if (toNotify != bundle.unnotifiedIncomingKeys || incoming != bundle.appState.pendingHandleRequests) commitBundle(
        bundle.copy(unnotifiedIncomingKeys = toNotify, appState = bundle.appState.copy(pendingHandleRequests = incoming)),
    )
}

/** What to alert, once the requests of this [kind] are [now] and were [before]. */
internal fun List<String>.withRequests(kind: String, now: List<String>, before: Set<String>): List<String> {
    val there = now.mapTo(HashSet()) { kind + it }
    return (filter { !it.startsWith(kind) || it in there } + now.filter { it !in before }.map { kind + it }).distinct()
}

/**
 * 2b. Reconcile abandoned never-activated PendingGroupRegistrations (Audit Codex R11-M03): only reclaim registrations with
 * NO pending owner decision, NO active conversation, NO active invite/handle request, and older than 24h (stamping
 * createdAtMs on legacy records first!).
 */
private suspend fun AndroidHaydnBetaController.reclaimGroupRegistrations(relay: HttpRelayClient, nowMs: Long) {
    if (bundle.pendingGroupRegistrations.isEmpty()) return
    val activeHandleKeys = bundle.appState.pendingHandleRequests.map { "handle:${it.originOperatorUrl}:${it.id}" }.toSet()
    val nextRegs = bundle.pendingGroupRegistrations.toMutableMap()
    var regsChanged = false
    for ((regKey, reg) in bundle.pendingGroupRegistrations.toMap()) {
        if (reg.createdAtMs <= 0L) {
            nextRegs[regKey] = reg.copy(createdAtMs = nowMs)
            regsChanged = true
            continue
        }
        val referencedLocally = regKey in bundle.pendingOwnerDecisions ||
            reg.groupIdHex in bundle.conversationMeta ||
            (regKey.startsWith("invite:") && (regKey.removePrefix("invite:") in bundle.verifiedIntroductions || regKey.removePrefix("invite:") in bundle.publishedInviteOffers)) ||
            (regKey.startsWith("handle:") && regKey in activeHandleKeys)
        if (!referencedLocally && nowMs - reg.createdAtMs >= 24L * 3600_000L) {
            val reclaimedOnRelay = if (reg.registeredOnRelay) {
                runCatching {
                    relay.deleteUnfinalizedDeliveryGroup(
                        groupIdHex = reg.groupIdHex,
                        proofForOp = proofSigner("DELETE", "/v1/delivery/groups/${reg.groupIdHex}"),
                        strictOperatorUrl = reg.originOperatorUrl.ifEmpty { null },
                    )
                }.getOrDefault(false)
            } else {
                true
            }
            if (reclaimedOnRelay) {
                nextRegs.remove(regKey)
                regsChanged = true
            }
        }
    }
    if (regsChanged) {
        commitBundle(bundle.copy(pendingGroupRegistrations = nextRegs))
    }
}

/** 3. Refresh the own AccountStatements strictly. Those of the contacts follow in the turns of their chats. */
private suspend fun AndroidHaydnBetaController.checkOwnAccount(sync: FullSync) {
    val relay = relayClient()
    var fresh = runCatching { refreshOwnStatementsStrict() }
    if (fresh.isFailure || relay.isWaitingForRecord(sync.accountIdHex)) {
        runCatching { sendOwnRecordAgain() }
        fresh = runCatching { refreshOwnStatementsStrict() }
    }
    sync.ownFresh = fresh
        .onFailure { sync.issues += if (relay.saysDeleted(sync.accountIdHex)) "this account was deleted" else "checking your account for changes" }
        .isSuccess
}

private suspend fun AndroidHaydnBetaController.sendHeldInviteRequests(syncIssues: MutableList<String>) {
    val nowMs = PlatformCrypto.nowEpochMillis()
    for (held in bundle.heldInviteRequests.values.filter { it.notBeforeSecs <= PlatformCrypto.nowEpochMillis() / 1000L }) {
        val tried = runCatching {
            reserveInviteInternal(
                token = held.token,
                introText = held.introText,
                expectedCreatorAccount = held.creatorAccount,
                expectedOfferSha256 = held.offerSha256,
                strictOriginUrl = held.strictOriginUrl,
                groupOnly = held.groupOnly,
                creatorName = held.creatorName,
            )
        }.onFailure { syncIssues += "sending an invite request" }
        // Once sealed, the request is retried below like any other.
        val sealed = held.token in bundle.pendingOutgoingInvites
        if (tried.isSuccess || sealed || held.expiresAtMs <= nowMs) {
            // Used, withdrawn or expired meanwhile. The user was told that it's on its way.
            val lost = tried.getOrDefault(false) != true && !sealed && !held.groupOnly
            commitBundle(
                bundle.copy(
                    heldInviteRequests = bundle.heldInviteRequests - held.token,
                    appState = bundle.appState.copy(requestNotSent = bundle.appState.requestNotSent || lost),
                ),
            )
        }
    }
}

/** Only for [chats]. */
private suspend fun AndroidHaydnBetaController.beginShortSync(chats: List<String>): SyncRound {
    val issues = mutableListOf<String>()
    val ownFresh = runCatching { refreshOwnStatementsStrict() }.onFailure { issues += "checking your account for changes" }.isSuccess
    return SyncRound(bundle.appState.meAccountIdHex, issues, ownFresh, only = chats)
}

/** Chats over Quilibrium don't need a server for every message. */
private fun AndroidHaydnBetaController.beginSyncWithoutServers(): SyncRound? {
    if (!bundle.appState.isOnboarded || bundle.appState.relayConnected || stateStore.needsReload) return null
    return chatsWithoutServers().filter { it in quilibriumMemory.news || hasUnsent(it) }.takeIf { it.isNotEmpty() }
        ?.let { SyncRound(bundle.appState.meAccountIdHex, mutableListOf(), ownFresh = false, only = it) }
}

/** Also when the account was deleted: its chats are closed then, and there is nothing more to check. */
private suspend fun AndroidHaydnBetaController.isUpToDate(peer: String, issues: MutableList<String>): Boolean {
    if (isDeletedContact(peer)) return true
    val checked = runCatching { refreshPeerStatementsStrict(peer) }.isSuccess || isDeletedContact(peer)
    if (!checked) issues += "checking your contacts’ accounts for changes"
    return checked
}

/** Something this phone started and has to finish. */
internal fun AndroidHaydnBetaController.hasUnfinishedRequests(nowMs: Long): Boolean =
    !bundle.pendingStatementPublicationJson.isNullOrBlank() ||
        bundle.pendingHandlePublications.isNotEmpty() ||
        bundle.pendingHandleRemovals.isNotEmpty() ||
        bundle.pendingOwnerDecisions.isNotEmpty() ||
        // An unused invite holds its slot for days. Until then there is nothing to do.
        bundle.pendingSlotRetirements.any {
            !it.receiptHex.isNullOrEmpty() ||
                if (it.sdkOfferExpiresSecs > 0L) nowMs / 1000L >= it.sdkOfferExpiresSecs else nowMs >= it.expiresAtMs
        } ||
        bundle.pendingGroupRegistrations.isNotEmpty() ||
        !bundle.handleDiscoveryReconciled

/**
 * 5. Advance enrollment, reconcile encrypted outbox drafts (H-03), and poll messages of one chat, STRICTLY ONLY when
 * statement freshness succeeded for BOTH self & peer AND the conversation is unfenced (Audit R4-H01 / R5-M13)!
 * True when nothing is left to do until something changes.
 */
private suspend fun AndroidHaydnBetaController.syncChat(groupId: String, sync: SyncRound, after: Long?): Boolean {
    val syncIssues = sync.issues
    // Gone when the chat was deleted since the sync began.
    val peer = bundle.conversationMeta[groupId]?.peerAccountIdHex ?: return true
    // Nothing happens in an archived chat any more, so nobody has to ask its server, which may be gone.
    if (isConversationFenced(groupId) && bundle.appState.conversations.any { it.id == groupId && it.isReadOnlyArchive }) return true
    // In the turn of the chat, because checking all contacts in one would hold up every message and call.
    val checked = sync.ownFresh && sync.peerFresh.getOrPut(peer) { isUpToDate(peer, syncIssues) }
    if (checked) bundle.conversationMeta[groupId]?.let { noteAccountsChecked(it) }
    else if (bundle.conversationMeta[groupId]?.let { goesOnWithoutServers(it) } != true) return false
    // Read after the check, which can change or stop the chat.
    val liveMeta = bundle.conversationMeta[groupId] ?: return true
    if (isConversationFenced(groupId)) return true
    val issuesBefore = syncIssues.size
    var finished = false
    refusedChats.remove(groupId)

    if (!checked) {
        // Setting up a chat needs its server.
    } else if (liveMeta.isOwner) {
        runCatching { serviceOwnerPendingRpcsAndEnrollment(liveMeta) }
            .onFailure { syncIssues += "setting up a chat you started" }
    } else if (!liveMeta.enrollmentComplete ||
        liveMeta.pendingFinalizedAckJson.isNotEmpty() ||
        liveMeta.messageCursor == 0L
    ) {
        // Audit Codex R12-M03: before first message exchange, activated joiner continues
        // servicing any retransmitted `era_finalized` frames with a fresh `era_finalized_ack`!
        runCatching { advanceJoinerEnrollment(liveMeta) }
            .onFailure { syncIssues += "setting up a chat you joined" }
    }
    val latestMeta = bundle.conversationMeta[groupId] ?: return true
    if (latestMeta.enrollmentComplete && !isConversationFenced(groupId)) {
        if (bundle.owesProfile(groupId)) {
            runCatching { sendProfile(latestMeta) }.onFailure { syncIssues += "sending your name and picture" }
        }
        if (groupId in bundle.chatsToTellMuted) {
            runCatching { sendMutedGroups(latestMeta) }.onFailure { syncIssues += "muting a group" }
        }
        if (groupId in bundle.chatsToTellRead) {
            runCatching { sendReadReceipt(groupId) }.onFailure { syncIssues += "sending a read receipt" }
        }
        bundle.conversationMeta[groupId]?.takeIf { checked && serversNeedWork(it) }?.let { settleServers(it) }
        if (quilibriumNeedsWork(latestMeta)) settleQuilibrium(groupId)
        // Both accounts were just checked, so a chat with nothing left to send needs no second check.
        val unsent = hasUnsent(groupId)
        val reconcileRes = runCatching {
            if (unsent) reconcileOutboxDrafts(latestMeta, after) { sync.goOnAfter = it } else { retireResolvedPrefixIfNeeded(groupId, forceIfAny = false); true }
        }
        val reconcileOk = reconcileRes.getOrDefault(false)
        if (!reconcileOk) sync.goOnAfter = null
        if (sync.goOnAfter != null) return false
        if (!reconcileOk || hasUnsent(groupId)) {
            syncIssues += "sending queued messages"
        }
        val afterReconcile = bundle.conversationMeta[groupId] ?: latestMeta
        // Audit R4-H01 / R5-H09: NEVER invoke pollConversationMessages if reconcileOutboxDrafts failed or tripped fence!
        if (reconcileOk && !isConversationFenced(groupId)) {
            runCatching {
                // More can come in while this reads.
                val news = quilibriumMemory.news[groupId]
                finished = pollConversationMessages(afterReconcile)
                if (finished) {
                    sync.unread -= groupId
                    if (news != null) {
                        quilibrium.wasRead(groupId, news)
                        quilibriumMemory.news.remove(groupId, news)
                    }
                }
            }.onFailure { syncIssues += "checking for new messages" }
        }
    }
    if (!latestMeta.isOwner && latestMeta.enrollmentComplete && groupId in refusedChats && !hasUnsent(groupId)) {
        // Only its owner can open it again, and the server then has news. A message that can't be sent is still reported.
        while (syncIssues.size > issuesBefore) syncIssues.removeAt(syncIssues.lastIndex)
        return true
    }
    val settled = bundle.conversationMeta[groupId]?.let {
        it.pendingFinalizedAckJson.isEmpty() && (it.isOwner || it.messageCursor > 0L)
    } ?: true
    return finished && settled && syncIssues.size == issuesBefore
}

private val finishingSteps: List<suspend AndroidHaydnBetaController.(SyncRound) -> Unit> = listOf(
    { sync -> if (sync.only == null) tellServersOfUnblocks() },
    { sync ->
        // Audit Neon R9-M02 / Codex R9-M01: sweep cross-chat resolved prefixes whenever global active outbox
        // bytes exceed half the 4 MiB ceiling so sub-threshold chats can NEVER deadlock global admission!
        runCatching {
            retireAcrossActiveChatsIfNearByteBudget(
                candidateBytes = 0,
                pressureThresholdBytes = ANDROID_MAX_OUTBOX_BYTES / 2,
            )
        }.onFailure { sync.issues += "clearing old sending records" }
    },
    // Layer 2: event-driven recovery directory sync (ONLY uploads when contacts/profile/relays changed!)
    { syncRecoveryDirectoryLocked(force = false) },
    // Layer 3: the message backup, or what is left to delete of one that was turned off.
    { syncMessageArchiveLocked() },
    { closeOldChats() },
    { keepOwnHistory() },
    // Seed-free device linking: poll active 5-minute pairing session if user opened QR/code!
    { if (bundle.appState.activeDeviceLinkSession != null) pollDeviceLinkSessionLocked() },
)

private fun AndroidHaydnBetaController.syncedLabel() = "Synced · ${formatTime(PlatformCrypto.nowEpochMillis())}"

/** Only the time changed, which is not worth writing everything. The next save includes it. */
private fun AndroidHaydnBetaController.showSynced(label: String) {
    if (label == bundle.appState.lastSyncLabel) return
    bundle = bundle.copy(appState = bundle.appState.copy(lastSyncLabel = label))
    publishUiState(bundle)
}

private fun AndroidHaydnBetaController.reportSync(sync: SyncRound) {
    val uniqueIssues = sync.issues.distinct()
    val syncLabel = if (uniqueIssues.isEmpty()) {
        syncedLabel()
    } else {
        "Sync incomplete · ${uniqueIssues.first().let { if (it == HaydnErrorCopy.MANY_NEW_ACCOUNTS) "confirming your account" else it }}"
    }
    val syncErr = when {
        uniqueIssues.isEmpty() -> null
        // This one is also shown where people make invites, because those don't work before.
        HaydnErrorCopy.MANY_NEW_ACCOUNTS in uniqueIssues -> HaydnErrorCopy.MANY_NEW_ACCOUNTS
        else -> "Sync issues: ${uniqueIssues.joinToString(", ")}"
    }
    if (syncErr != bundle.appState.lastError) {
        commitBundle(bundle.copy(appState = bundle.appState.copy(lastSyncLabel = syncLabel, lastError = syncErr)))
    } else {
        showSynced(syncLabel)
    }
    if (sync.only == null) lastFullHousekeepingAtMs = PlatformCrypto.nowEpochMillis()
    if (syncErr != null) error(syncErr)
}

private suspend fun AndroidHaydnBetaController.publishStatement(
    relay: HttpRelayClient,
    app: HaydnAppState,
    syncIssues: MutableList<String>,
) {
    // 0. Retry any pending own AccountStatement publication across all operators (Audit R4-H02 / Codex R10-L06 / R11-L03)
    val pendingPub = bundle.pendingStatementPublicationJson
    if (!pendingPub.isNullOrBlank()) {
        val expectedMeta = verifyStatementJsonAndMeta(app.meAccountIdHex, pendingPub, previousJson = null)
        val requireAll = relay.operatorUrls.size >= 2
        if (PlatformCrypto.nowEpochMillis() < newAccountAgainAtMs) {
            syncIssues += HaydnErrorCopy.MANY_NEW_ACCOUNTS
            return
        }
        val published = runCatching {
            // Audit Codex R11-L03: check current remote head FIRST so a superseded revision reconciles
            // cleanly instead of repeatedly posting a stale revision into 409 Conflict!
            when (
                val pre = relay.fetchLatestAccountStatementChecked(
                    app.meAccountIdHex,
                    statementVerifier(),
                    requireAllOperators = requireAll,
                )
            ) {
                is StatementFetchResult.Found -> {
                    when {
                        pre.revision == expectedMeta.revision && pre.verifiedDigestHex == expectedMeta.digestHex -> true
                        pre.revision > expectedMeta.revision -> {
                            // Reconcile newer remote history onto local account BEFORE clearing superseded pendingPub!
                            refreshOwnStatementsStrict()
                            val latestLocal = bundle.myLatestStatementJson?.let {
                                verifyStatementJsonAndMeta(app.meAccountIdHex, it, previousJson = null)
                            }
                            latestLocal != null && latestLocal.revision >= pre.revision
                        }
                        else -> {
                            relay.publishAccountStatement(
                                app.meAccountIdHex,
                                pendingPub,
                                requireAllOperators = requireAll,
                            )
                            val confirm = relay.fetchLatestAccountStatementChecked(
                                app.meAccountIdHex,
                                statementVerifier(),
                                requireAllOperators = requireAll,
                            )
                            confirm is StatementFetchResult.Found &&
                                confirm.revision == expectedMeta.revision &&
                                confirm.verifiedDigestHex == expectedMeta.digestHex
                        }
                    }
                }
                StatementFetchResult.NotFound -> {
                    relay.publishAccountStatement(
                        app.meAccountIdHex,
                        pendingPub,
                        requireAllOperators = requireAll,
                    )
                    val confirm = relay.fetchLatestAccountStatementChecked(
                        app.meAccountIdHex,
                        statementVerifier(),
                        requireAllOperators = requireAll,
                    )
                    confirm is StatementFetchResult.Found &&
                        confirm.revision == expectedMeta.revision &&
                        confirm.verifiedDigestHex == expectedMeta.digestHex
                }
                else -> false
            }
        }
        if (published.getOrDefault(false)) {
            commitBundle(bundle.copy(pendingStatementPublicationJson = null))
        } else if (published.exceptionOrNull() is NewAccountsLaterException) {
            // The wait is longer than this, but the phone can be in another network by then.
            newAccountAgainAtMs = PlatformCrypto.nowEpochMillis() + 5 * 60_000L
            syncIssues += HaydnErrorCopy.MANY_NEW_ACCOUNTS
        } else {
            syncIssues += "confirming your account"
        }
    }
}

private suspend fun AndroidHaydnBetaController.checkOwnUsernames(relay: HttpRelayClient, app: HaydnAppState, syncIssues: MutableList<String>) {
    // 0c. Reconcile ambiguous pre-PUT public handle publications & retry pending removals (Audit Codex R11-H04 / R12-H04)
    if (bundle.pendingHandlePublications.isNotEmpty()) {
        val pubLeft = runCatching { reconcilePendingHandlePublicationsInternal() }
            .getOrDefault(bundle.pendingHandlePublications.size)
        if (pubLeft > 0) {
            syncIssues += WAITING_FOR_USERNAME
        }
    }
    // Audit Codex R15-H01: drain any pending handle removals FIRST via the centralized routine
    // (which invalidates reconciliation BEFORE DELETE and runs authoritative post-DELETE account-level
    // verification AFTER DELETE!). Only when no removals were drained do we run the standalone refresh!
    var ranPostDeleteVerify = false
    if (bundle.pendingHandleRemovals.isNotEmpty()) {
        ranPostDeleteVerify = true
        val remLeft = runCatching {
            drainPendingHandleRemovalsInternal(
                verifyAfterDrain = true,
                requeueDiscoveredAsRemoval = false,
            )
        }.getOrDefault(bundle.pendingHandleRemovals.size + 1)
        if (remLeft > 0 || !bundle.handleDiscoveryReconciled) {
            syncIssues += WAITING_TO_REMOVE_USERNAME
        }
    }
    removeUsernamesLeftBehind()
    // Audit Neon R13-H02 / Codex R13-H04 / Codex R14-H01 / Neon R15-L02:
    // Refresh authenticated account-scoped self-discovery across ALL configured operators on EVERY sync
    // (preserving `publishedAtMs` for unchanged bindings so idle foreground ticks don't rewrite state!).
    if (!ranPostDeleteVerify && relay.operatorUrls.isNotEmpty() && app.meAccountIdHex.isNotEmpty()) {
        val check = checkUsernames(
            servers = relay.operatorUrls,
            before = bundle.publishedHandleBindings,
            nowMs = PlatformCrypto.nowEpochMillis(),
            ask = { ownUsernameOn(it) },
            needsNewProof = { needsNewProof(it) },
            renew = { server, username -> registerHandle(listOf(server), username, app.meName) },
            onProblem = { syncIssues += CHECKING_USERNAME },
        )
        val refreshedReconciled = check.answered
        val allReconciled = relay.operatorUrls.all { it in refreshedReconciled }
        val dedupPublished = check.published
        val discoveredHandleName = dedupPublished.usernameToShow(bundle.appState.meHandle)
            ?: bundle.pendingHandlePublications.firstOrNull()?.handle
            ?: if (allReconciled && bundle.pendingHandleRemovals.isEmpty()) "" else bundle.appState.meHandle
        if (refreshedReconciled != bundle.reconciledHandleDiscoveryOrigins.toSet() ||
            dedupPublished != bundle.publishedHandleBindings ||
            allReconciled != bundle.handleDiscoveryReconciled ||
            discoveredHandleName != bundle.appState.meHandle
        ) {
            commitBundle(
                syncHandleDiscoveryFields(
                    bundle.copy(
                        publishedHandleBindings = dedupPublished,
                        reconciledHandleDiscoveryOrigins = refreshedReconciled.toList(),
                        handleDiscoveryReconciled = allReconciled,
                        appState = bundle.appState.copy(meHandle = discoveredHandleName),
                    ),
                ),
            )
        }
    }
}

private suspend fun AndroidHaydnBetaController.replayOwnerDecisions(syncIssues: MutableList<String>) {
    // 0a. Replay any durable pending owner acceptance decisions from an interrupted accept (Audit R5-H06 / Codex R9-L01)
    for ((_, pendingDec) in bundle.pendingOwnerDecisions.toMap()) {
        val repRes = runCatching { replayPendingOwnerDecision(pendingDec) }
        if (repRes.isFailure) {
            syncIssues += "sending your reply to a request"
        } else {
            when (val outcome = repRes.getOrThrow()) {
                is DecisionReplayResult.Published -> Unit
                is DecisionReplayResult.TerminalFailed -> {
                    syncIssues += outcome.reason
                }
            }
        }
    }
}

private suspend fun AndroidHaydnBetaController.freeInviteSlots(
    nowMs: Long,
    syncIssues: MutableList<String>,
): Map<Int, NativeIntroSlotState>? {
    // 0b. Reconcile & retry pending IntroductionInbox slot retirements + prune expired outgoing records
    // (Audit R4-M12 / R5-M10 / R8-M24 / R8-L01 / Codex R9-M05 / Codex R9-L10)
    val nowSecs = nowMs / 1000L
    val pruneRes = runCatching { pruneExpiredOutgoingIntroductions() }
    if (pruneRes.isFailure) {
        val diag = pruneRes.exceptionOrNull()?.message?.take(160) ?: "unknown error"
        if (bundle.lastPruneDiagnostic != diag) {
            commitBundle(bundle.copy(lastPruneDiagnostic = diag))
        }
    } else if (bundle.lastPruneDiagnostic != null) {
        commitBundle(bundle.copy(lastPruneDiagnostic = null))
    }
    val activeSlotStates: Map<Int, NativeIntroSlotState>? = runCatching { queryNativeIntroductionSlotStates() }.getOrNull()
    val expiredOffers = bundle.publishedInviteOffers.values.filter { it.expiresAtMs > 0L && it.expiresAtMs < nowMs }
    val combinedRetirements = (
        bundle.pendingSlotRetirements +
            expiredOffers.map { pub ->
                val verifiedRec = bundle.verifiedIntroductions[pub.token]
                PendingIntroSlotRetirement(
                    slot = pub.slot,
                    offerIdHex = pub.offerIdHex,
                    receiptHex = verifiedRec?.receiptHex,
                    sdkOfferExpiresSecs = maxOf(pub.sdkOfferExpiresSecs, verifiedRec?.sdkOfferExpiresSecs ?: 0L),
                    expiresAtMs = pub.expiresAtMs,
                )
            }
        ).distinctBy { it.slot to it.offerIdHex }
    if (combinedRetirements.isNotEmpty()) {
        val stillPending = mutableListOf<PendingIntroSlotRetirement>()
        for (r in combinedRetirements) {
            // Audit R8-M24 / Codex R9-M05 / Codex R10-M03 / Neon R10-L03:
            // Inspect live SDK slot offer ID, state (`offered`|`received`|`retired`), receipt, AND `acknowledged`!
            // A retired slot with a non-null receipt and `acknowledged == false` MUST remain in the retry loop
            // until `acknowledged` succeeds so the slot is not stranded for 7 days!
            var resolvedReceipt = r.receiptHex
            if (activeSlotStates != null) {
                val liveSlot = activeSlotStates[r.slot]
                if (liveSlot == null || liveSlot.offerIdHex != r.offerIdHex) {
                    continue
                }
                if (liveSlot.stateKind == "retired" && (liveSlot.receiptHex == null || liveSlot.acknowledged)) {
                    continue
                }
                if ((liveSlot.stateKind == "received" || liveSlot.stateKind == "retired") &&
                    resolvedReceipt.isNullOrEmpty() &&
                    !liveSlot.receiptHex.isNullOrEmpty()
                ) {
                    resolvedReceipt = liveSlot.receiptHex
                }
            }
            val canAttemptNow = !resolvedReceipt.isNullOrEmpty() ||
                (r.sdkOfferExpiresSecs > 0L && nowSecs >= r.sdkOfferExpiresSecs) ||
                (r.sdkOfferExpiresSecs == 0L && nowMs >= r.expiresAtMs)
            if (!canAttemptNow) {
                stillPending += r.copy(receiptHex = resolvedReceipt)
                continue
            }
            val ok = retireAndAcknowledgeIntroductionSlot(r.slot, r.offerIdHex, resolvedReceipt)
            if (!ok) {
                stillPending += r.copy(receiptHex = resolvedReceipt)
                syncIssues += "clearing old invites"
            }
        }
        val expiredTokens = expiredOffers.map { it.token }.toSet()
        val expiredRegKeys = expiredTokens.map { "invite:$it" }.toSet()
        val clearActiveInvite = bundle.appState.activeInviteCode != null &&
            bundle.appState.activeInviteCode in expiredTokens
        if (stillPending != bundle.pendingSlotRetirements || expiredTokens.isNotEmpty()) {
            commitBundle(
                bundle.copy(
                    publishedInviteOffers = bundle.publishedInviteOffers - expiredTokens,
                    verifiedIntroductions = bundle.verifiedIntroductions - expiredTokens,
                    pendingGroupRegistrations = bundle.pendingGroupRegistrations - expiredRegKeys,
                    pendingSlotRetirements = stillPending,
                    appState = if (clearActiveInvite) {
                        bundle.appState.copy(activeInviteCode = null, activeInviteLink = null)
                    } else bundle.appState,
                ),
            )
        }
    }
    return activeSlotStates
}

private data class InviteRequests(
    val verified: MutableMap<String, VerifiedIntroductionRecord>,
    val incoming: List<PendingInviteRequest>,
    val failedOrigins: Set<String>,
)

private suspend fun AndroidHaydnBetaController.checkInviteRequests(
    relay: HttpRelayClient,
    app: HaydnAppState,
    activeSlotStates: Map<Int, NativeIntroSlotState>?,
    syncIssues: MutableList<String>,
): InviteRequests {
    // 1. Authenticated invite inbox + MANDATORY NTRU introduction verification (Audit R2-C01, R2-H01, Codex R11-M05)
    // Preserve cached per-origin invite requests whenever an operator fails during a partial refresh!
    val inviteFetchRes = runCatching {
        val target = "/v1/invites/inbox/${app.meAccountIdHex}"
        val inviteServers = bundle.publishedInviteOffers.values.map { it.originOperatorUrl }.toSet()
        relay.listInviteRequestsChecked(app.meAccountIdHex, proofSigner("GET", target), chatServerUrls = inviteServers)
    }.onFailure { syncIssues += "checking invites" }.getOrNull()
    val inviteSucceededOrigins = inviteFetchRes?.succeededOrigins.orEmpty()
    val inviteFailedOrigins = if (inviteFetchRes != null) {
        inviteFetchRes.failedOrigins
    } else {
        relay.operatorUrls.toSet()
    }
    val incomingReqsRaw = if (inviteFetchRes != null) {
        val preservedFromFailed = bundle.appState.pendingRequests.filter { req ->
            val orig = req.originOperatorUrl.ifEmpty { relay.operatorUrls.firstOrNull().orEmpty() }
            orig !in inviteSucceededOrigins
        }
        (inviteFetchRes.items + preservedFromFailed).distinctBy { it.token }
    } else {
        bundle.appState.pendingRequests
    }

    val verifiedMap = bundle.verifiedIntroductions.toMutableMap()
    val verifiedIncomingReqs = mutableListOf<PendingInviteRequest>()
    for (req in incomingReqsRaw) {
        val existing = verifiedMap[req.token]
        // Answered by connectGroupMembers, never shown as a request.
        val forGroup = bundle.publishedInviteOffers[req.token]?.forGroupMember.orEmpty().isNotEmpty()
        if (existing != null) {
            if (forGroup) continue
            // Audit R2-H01: NEVER allow relay to mutate sender or intro on an already-verified token!
            if (existing.senderAccount == req.joinerAccount) {
                verifiedIncomingReqs += req.copy(
                    joinerAccount = existing.senderAccount,
                    joinerDisplayName = existing.senderDisplayName,
                    introText = existing.introText,
                    originOperatorUrl = existing.originOperatorUrl.ifEmpty { req.originOperatorUrl },
                )
            }
            continue
        }
        // Audit R3-H04 & M-08: REQUIRE matching locally published offer metadata BEFORE opening envelope,
        // and verify envelope's offer ID, slot, and sender strictly match!
        val offerMeta = bundle.publishedInviteOffers[req.token] ?: continue
        if (req.sealedIntroJson.isBlank()) continue
        val envObj = runCatching { JSONObject(req.sealedIntroJson) }.getOrNull() ?: continue
        if (envObj.optString("offer") != offerMeta.offerIdHex ||
            envObj.optInt("slot", -1) != offerMeta.slot ||
            envObj.optString("sender") != req.joinerAccount
        ) {
            continue
        }
        val opened = runCatching {
            val senderRelay = relayClientForChat(req.originOperatorUrl)
            val senderStmt = when (
                val r = senderRelay.fetchLatestAccountStatementChecked(
                    req.joinerAccount,
                    statementVerifier(),
                    requireAllOperators = (senderRelay.operatorUrls.size >= 2),
                    allowOutage = true,
                )
            ) {
                is StatementFetchResult.Found -> {
                    verifyStatementJsonAndMeta(req.joinerAccount, r.statementJson, null)
                    r.statementJson
                }
                else -> return@runCatching null
            }
            // Audit R7-M05 / Codex R9-M05: advance IntroductionInbox peer checkpoint before opening sealed envelope,
            // AND if a prior crash happened AFTER SDK `receive` committed and BEFORE Android persisted
            // `verifiedIntroductions`, recover the opened introduction via `pending(slot, receipt)`!
            ensureIntroductionPeerCheckpointUpToDate(req.joinerAccount, senderStmt, senderRelay)
            val liveSlot = activeSlotStates?.get(offerMeta.slot)
            if (liveSlot != null &&
                liveSlot.offerIdHex == offerMeta.offerIdHex &&
                liveSlot.stateKind == "received" &&
                !liveSlot.receiptHex.isNullOrEmpty()
            ) {
                reopenPendingIntroductionJson(offerMeta.slot, liveSlot.receiptHex)
            } else {
                openIntroductionEnvelopeJson(senderStmt, req.sealedIntroJson)
            }
        }.getOrNull() ?: continue

        if (opened.senderAccount != req.joinerAccount) continue
        // Metadata reduction: decode joiner display name & intro text from NTRU-sealed body v2 (or fallback for legacy).
        val (decodedSenderName, decodedIntroText) = SealedIntroCrypto.decodeInviteIntro(
            rawBody = opened.bodyText,
            fallbackDisplayName = req.joinerDisplayName,
        )
        if (decodedIntroText.encodeToByteArray().size > HaydnConstants.MAX_INTRO_TEXT_BYTES) continue
        val record = VerifiedIntroductionRecord(
            token = req.token,
            senderAccount = opened.senderAccount,
            senderDisplayName = DisplayNamePolicy.clean(decodedSenderName) ?: NEW_CONTACT,
            introText = decodedIntroText,
            receiptHex = opened.receiptHex,
            offerSha256 = offerMeta.offerSha256,
            offerSlot = offerMeta.slot,
            offerIdHex = offerMeta.offerIdHex,
            sdkOfferExpiresSecs = offerMeta.sdkOfferExpiresSecs,
            originOperatorUrl = offerMeta.originOperatorUrl.ifEmpty { req.originOperatorUrl },
            setup = SealedIntroCrypto.setupIn(opened.bodyText),
        )
        verifiedMap[req.token] = record
        if (forGroup) continue
        verifiedIncomingReqs += req.copy(
            joinerAccount = record.senderAccount,
            joinerDisplayName = record.senderDisplayName,
            introText = record.introText,
            originOperatorUrl = record.originOperatorUrl,
        )
    }
    return InviteRequests(verifiedMap, verifiedIncomingReqs, inviteFailedOrigins)
}

/** The requests, and the servers that did not answer. */
private suspend fun AndroidHaydnBetaController.checkHandleRequests(
    relay: HttpRelayClient,
    app: HaydnAppState,
    syncIssues: MutableList<String>,
): Pair<List<PendingHandleRequest>, Set<String>> {
    // 2. Authenticated exact-match handle inbox + recipient-side async DeviceDocument verification
    //    (Audit Neon H-01 / R5-M08 / R5-M09 / Codex R11-H04 / Codex R11-M05)
    //    Keep polling while published OR while any removal obligation is still pending, and preserve
    //    previously verified cached requests on partial operator failures OR transient verification errors!
    val handleInboxActive = app.publicHandlePublished ||
        bundle.publishedHandleBindings.isNotEmpty() ||
        bundle.pendingHandlePublications.isNotEmpty() ||
        bundle.pendingHandleRemovals.isNotEmpty() ||
        !bundle.handleDiscoveryReconciled
    val prevVerifiedHandleByKey = bundle.appState.pendingHandleRequests.associateBy { "${it.originOperatorUrl}|${it.id}" }
    var handleFailedOrigins: Set<String> = emptySet()
    val incomingHandleReqs = if (handleInboxActive) {
        val handleFetchRes = runCatching {
            val target = "/v1/handles/inbox/${app.meAccountIdHex}"
            relay.listHandleRequestsChecked(app.meAccountIdHex, proofSigner("GET", target))
        }.onFailure { syncIssues += "checking username requests" }.getOrNull()
        val handleSucceededOrigins = handleFetchRes?.succeededOrigins.orEmpty()
        handleFailedOrigins = if (handleFetchRes != null) {
            handleFetchRes.failedOrigins
        } else {
            relay.operatorUrls.toSet()
        }
        val preservedFromFailed = bundle.appState.pendingHandleRequests.filter { hreq ->
            val orig = hreq.originOperatorUrl.ifEmpty { relay.operatorUrls.firstOrNull().orEmpty() }
            orig !in handleSucceededOrigins
        }
        // All of them at once: nothing can be sent while this waits.
        val statements = coroutineScope {
            handleFetchRes?.items.orEmpty().map { it.senderAccount }.distinct().filter { it !in bundle.blockedAccounts }.associateWith { sender ->
                async {
                    try {
                        Result.success(
                            relay.fetchLatestAccountStatementChecked(
                                sender, statementVerifier(), requireAllOperators = (relay.operatorUrls.size >= 2), allowOutage = true,
                            ),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
            }.mapValues { it.value.await() }
        }
        val freshlyVerified = mutableListOf<PendingHandleRequest>()
        for (hreq in handleFetchRes?.items.orEmpty()) {
            if (hreq.senderAccount in bundle.blockedAccounts) {
                // Blocked on another server. If this one doesn't answer, the next sync tells it.
                runCatching { declineOnServer(relay, hreq, block = true) }
                continue
            }
            if (hreq.introProofJson.isBlank() ||
                !Regex("^[0-9a-f]{64}$").matches(hreq.clientRequestId)
            ) {
                continue
            }
            val hk = "${hreq.originOperatorUrl}|${hreq.id}"
            // Only from what the sender sealed. The server could put one beside it.
            var resolvedHreq = hreq.copy(setup = null)
            val verifyOutcome: Boolean? = try {
                when (
                    val r = statements.getValue(hreq.senderAccount).getOrThrow()
                ) {
                    is StatementFetchResult.Found -> {
                        verifyStatementJsonAndMeta(hreq.senderAccount, r.statementJson, null)
                        val handleGroupHex = PlatformCrypto.sha256(
                            "haydn.handle.group.v1|${hreq.handle}".toByteArray(Charsets.UTF_8),
                        ).toHexLower()
                        val isSealedV4 = hreq.sealedRequestJson.isNotBlank()
                        val scopeLabel = hreq.proofScope
                        val expectedBody = if (isSealedV4) {
                            val sealedSha = PlatformCrypto.sha256(hreq.sealedRequestJson.toByteArray(Charsets.UTF_8)).toHexLower()
                            "haydn.handle.v4|${hreq.handle}|${hreq.senderAccount}|${app.meAccountIdHex}|${hreq.clientRequestId}|$sealedSha"
                                .toByteArray(Charsets.UTF_8)
                        } else {
                            "haydn.handle.v3|${hreq.handle}|${hreq.senderAccount}|${app.meAccountIdHex}|${hreq.clientRequestId}|${hreq.introText}"
                                .toByteArray(Charsets.UTF_8)
                        }
                        val (nonce, _) = verifyPeerAsyncDeviceDocument(
                            peerAccountIdHex = hreq.senderAccount,
                            peerLatestStmtJson = r.statementJson,
                            docEnvObj = JSONObject(hreq.introProofJson),
                            groupHex = handleGroupHex,
                            scopeLabel = scopeLabel,
                            transcriptBytes = expectedBody,
                            maxLifetimeSecs = 30L * 86_400L,
                        )
                        val scopedKey = "${hreq.senderAccount}|$scopeLabel|$nonce"
                        val freshNonce = scopedKey !in bundle.usedScopedReplayNonces && nonce !in bundle.usedHandleIntroNonces
                        if (freshNonce && isSealedV4) {
                            if (bundle.sealedIntroPrivHex.length == 64 && bundle.sealedIntroPubHex.length == 64) {
                                val aad = "haydn.handle_req.v1|${hreq.handle}|${app.meAccountIdHex}|${hreq.senderAccount}|${hreq.clientRequestId}"
                                val openedPayload = SealedIntroCrypto.openUsernameRequest(
                                    recipientPrivKeyHex = bundle.sealedIntroPrivHex,
                                    recipientPubKeyHex = bundle.sealedIntroPubHex,
                                    aadString = aad,
                                    sealedJson = hreq.sealedRequestJson,
                                )
                                resolvedHreq = hreq.copy(
                                    senderDisplayName = openedPayload.displayName,
                                    introText = openedPayload.introText,
                                    setup = openedPayload.setup?.takeIf { it.isValid },
                                )
                                true
                            } else {
                                false
                            }
                        } else {
                            freshNonce
                        }
                    }
                    is StatementFetchResult.NetworkError -> null // Transient — preserve prior verified copy!
                    else -> false
                }
            } catch (_: IOException) {
                null // Transient network error — preserve prior verified copy!
            } catch (_: Throwable) {
                false
            }
            when (verifyOutcome) {
                true -> freshlyVerified += resolvedHreq.copy(
                    senderDisplayName = DisplayNamePolicy.clean(resolvedHreq.senderDisplayName) ?: NEW_CONTACT,
                )
                null -> {
                    syncIssues += "verifying a username request"
                    prevVerifiedHandleByKey[hk]?.let { freshlyVerified += it }
                }
                false -> Unit
            }
        }
        (freshlyVerified + preservedFromFailed).distinctBy { "${it.originOperatorUrl}|${it.id}" }
    } else {
        emptyList()
    }
    return incomingHandleReqs to handleFailedOrigins
}

private suspend fun AndroidHaydnBetaController.advanceOutgoingInvites(
    relay: HttpRelayClient,
    app: HaydnAppState,
    nowMs: Long,
    syncIssues: MutableList<String>,
) {
    // 4a. Retry any unsubmitted outgoing invite reservations idempotently (R7-H05), then advance decisions!
    for ((token, saved) in bundle.pendingOutgoingInvites.toMap()) {
        fun keep(invite: PendingOutgoingInvite) = commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites + (token to invite)))
        // Older versions didn't note when it ends.
        val pinned = if (saved.expiresAtMs > 0L) saved else saved.copy(expiresAtMs = nowMs + 7L * 86_400_000L).also(::keep)
        fun dropIfOver() {
            if (pinned.isOver(nowMs)) commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites - token))
        }
        // Its server may be gone for good.
        fun noAnswer(issue: String) {
            dropIfOver()
            if (!pinned.isExpired(nowMs)) syncIssues += issue
        }
        if (!pinned.submitted && pinned.sealedIntroJson.isNotBlank()) {
            val bodyBytes = JSONObject()
                .put("joiner_account", app.meAccountIdHex)
                .put("joiner_display_name", pinned.joinerDisplayName)
                .put("sealed_intro_json", pinned.sealedIntroJson)
                .toString()
                .toByteArray(Charsets.UTF_8)
            val target = "/v1/invites/$token/reserve"
            val retryRes = runCatching {
                relay.reserveInvite(
                    token,
                    bodyBytes,
                    proofSigner("POST", target, bodyBytes),
                    strictOperatorUrl = pinned.originOperatorUrl.ifEmpty { null },
                )
            }
            if (retryRes.isFailure) {
                noAnswer("sending an invite request")
                continue
            }
            val (ok, originOp) = retryRes.getOrThrow()
            if (ok) {
                commitBundle(
                    bundle.copy(
                        pendingOutgoingInvites = bundle.pendingOutgoingInvites + (
                            token to pinned.copy(originOperatorUrl = originOp, submitted = true)
                        ),
                    ),
                )
            } else {
                // Audit R8-H05 / Neon R8-M01 / Neon R9-L01 / Codex R9-M03: before discarding on 410 GONE,
                // poll authenticated decision ONCE and DISTINGUISH transient failure from authoritative 404!
                val decisionCheckRes = runCatching {
                    val decTarget = "/v1/invites/$token/decision"
                    relay.fetchInviteDecision(
                        token,
                        proofSigner("GET", decTarget),
                        strictOperatorUrl = pinned.originOperatorUrl.ifEmpty { null },
                    )
                }
                if (decisionCheckRes.isFailure) {
                    noAnswer("checking replies to invites")
                    continue
                }
                val decisionCheck = decisionCheckRes.getOrNull()
                if (decisionCheck != null && (decisionCheck.status == "accepted" || decisionCheck.status == "reserved")) {
                    commitBundle(
                        bundle.copy(
                            pendingOutgoingInvites = bundle.pendingOutgoingInvites + (
                                token to pinned.copy(submitted = true)
                            ),
                        ),
                    )
                } else {
                    commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites - token))
                    continue
                }
            }
        }
        val livePinned = bundle.pendingOutgoingInvites[token] ?: continue
        val decisionFetchRes = runCatching {
            val target = "/v1/invites/$token/decision"
            relay.fetchInviteDecision(
                token,
                proofSigner("GET", target),
                strictOperatorUrl = livePinned.originOperatorUrl.ifEmpty { null },
            )
        }
        if (decisionFetchRes.isFailure) {
            noAnswer("checking replies to invites")
            continue
        }
        val decisionResp = decisionFetchRes.getOrNull()
        if (decisionResp == null) {
            // Audit Codex R9-M03 / Codex R10-M04 / Codex R11-L02 / Codex R12-H03:
            // Relay retains accepted invite decisions for 30 days past acceptance; keep polling
            // submitted invites through expiresAtMs + 30d before pruning on authoritative 404!
            dropIfOver()
            continue
        }
        if (decisionResp.status == "accepted" && !decisionResp.decisionPayload.isNullOrBlank()) {
            runCatching {
                completeJoinerBootstrapFromDecision(
                    pendingKey = token,
                    expectedCreatorAccount = livePinned.creatorAccount,
                    originOperatorUrl = livePinned.originOperatorUrl,
                    inviteBindContext = InviteDecisionBindContext(
                        token = livePinned.token,
                        offerSha256 = livePinned.creatorOfferSha256,
                        introReceiptHex = livePinned.introReceiptHex,
                    ),
                    isHandleFlow = false,
                    decisionJson = decisionResp.decisionPayload,
                )
            }.onFailure { syncIssues += "starting a chat from an invite" }
        } else if (decisionResp.status == "declined" || decisionResp.status == "expired") {
            commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites - token))
        }
    }
}

private fun AndroidHaydnBetaController.isTimeToAsk(handleKey: String, requestedAtMs: Long, nowMs: Long): Boolean =
    nowMs - (handleAskedAtMs[handleKey] ?: 0L) >= SyncPollingPolicy.answerPauseMs(nowMs - requestedAtMs)

private suspend fun AndroidHaydnBetaController.advanceOutgoingHandles(
    relay: HttpRelayClient,
    app: HaydnAppState,
    nowMs: Long,
    syncIssues: MutableList<String>,
    /** The server said that something about the account changed, which may be the answer. */
    hasNews: Boolean,
) {
    // 4b. Retry unsubmitted handle requests idempotently (R8-M03 / Neon R9-L03 / Codex R10-M05 / R10-M06 / R11-M04 / R11-L02), then advance decisions!
    for ((handleKey, pendingHandleRaw) in bundle.pendingOutgoingHandles.toMap()) {
        // Audit Codex R11-L02: migrate legacy handle requests with createdAtMs <= 0 so they age cleanly!
        var pendingHandle = if (pendingHandleRaw.createdAtMs <= 0L) {
            val stamped = pendingHandleRaw.copy(createdAtMs = nowMs)
            commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles + (handleKey to stamped)))
            stamped
        } else {
            pendingHandleRaw
        }
        val reqAgeMs = (nowMs - pendingHandle.createdAtMs).coerceAtLeast(0L)
        val hasDurableReqId = Regex("^[0-9a-f]{64}$").matches(pendingHandle.requestId)
        // Audit Codex R10-M06 / Codex R11-M04 / Codex R12-H03 / Codex R12-M05:
        // Relay retains pending handle requests 30d and accepted decisions 30d (60d total window)!
        // Stop new submission retries after 30d, AND NEVER skip decision polling when a durable
        // requestId exists — even if submission retry failed or returned 404 (handle removed/renamed)!
        if (reqAgeMs > 60L * 86_400_000L) {
            commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles - handleKey))
            continue
        }
        val sendsNow = pendingHandle.isToSend(nowMs)
        if (sendsNow) {
            val target = "/v1/handles/${pendingHandle.handle}/request"
            val retryHandle = runCatching {
                if (pendingHandle.sealedRequestJson.isBlank()) {
                    // Saved by an older version, in a form the server could read.
                    val sealed = sealWaitingUsernameRequest(relay, pendingHandle)
                    pendingHandle = sealed ?: pendingHandle.triedInVain(nowMs)
                    commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles + (handleKey to pendingHandle)))
                    if (sealed == null) return@runCatching null
                }
                val bodyBytes = SealedUsernameRequest(pendingHandle.sealedRequestJson, pendingHandle.introProofJson)
                    .body(pendingHandle.requestId).toByteArray(Charsets.UTF_8)
                relay.submitHandleRequest(
                    pendingHandle.handle,
                    bodyBytes,
                    proofSigner("POST", target, bodyBytes),
                    strictOperatorUrl = pendingHandle.originOperatorUrl.ifEmpty { null },
                )
            }
            if (retryHandle.isFailure) {
                syncIssues += "sending a username request"
                // Audit Codex R12-M05: do NOT `continue`! Still poll decision below using durable requestId!
            } else {
                when (val outcome = retryHandle.getOrThrow()) {
                    null -> Unit
                    is HandleSubmitResult.Accepted -> {
                        val finalReqId = outcome.requestId
                            .takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: pendingHandle.requestId
                        commitBundle(
                            bundle.copy(
                                pendingOutgoingHandles = bundle.pendingOutgoingHandles + (
                                    handleKey to pendingHandle.copy(
                                        requestId = finalReqId,
                                        originOperatorUrl = outcome.originOperatorUrl,
                                        submitted = true,
                                        retryAfterMs = 0L,
                                    )
                                ),
                            ),
                        )
                    }
                    // Somebody may have accepted it before the username went away, so the answer is still checked below.
                    is HandleSubmitResult.NotFound -> commitBundle(
                        bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles + (handleKey to pendingHandle.triedInVain(nowMs))),
                    )
                    is HandleSubmitResult.RateLimited -> {
                        commitBundle(
                            bundle.copy(
                                pendingOutgoingHandles = bundle.pendingOutgoingHandles + (
                                    handleKey to pendingHandle.copy(
                                        originOperatorUrl = outcome.originOperatorUrl,
                                        retryAfterMs = nowMs + 600_000L,
                                    )
                                ),
                            ),
                        )
                    }
                }
            }
        } else if (!pendingHandle.submitted && reqAgeMs > 30L * 86_400_000L && !hasDurableReqId) {
            // Unsubmitted legacy entry without a durable 64-hex requestId cannot be reconciled past 30d
            commitBundle(bundle.copy(pendingOutgoingHandles = bundle.pendingOutgoingHandles - handleKey))
            continue
        }
        val livePendingHandle = bundle.pendingOutgoingHandles[handleKey] ?: continue
        if (!sendsNow && !hasNews && !isTimeToAsk(handleKey, pendingHandle.createdAtMs, nowMs)) continue
        handleAskedAtMs[handleKey] = nowMs
        val reqId = livePendingHandle.requestId.takeIf { Regex("^[0-9a-f]{64}$").matches(it) }
        val decisionFetch = runCatching {
            val target = if (reqId != null) {
                "/v1/handles/outgoing/${livePendingHandle.handle}/decision?request_id=$reqId"
            } else {
                "/v1/handles/outgoing/${livePendingHandle.handle}/decision"
            }
            relay.fetchHandleDecision(
                livePendingHandle.handle,
                proofSigner("GET", target),
                requestId = reqId,
                strictOperatorUrl = livePendingHandle.originOperatorUrl.ifEmpty { null },
            )
        }.onFailure { syncIssues += "checking replies to username requests" }
        val decisionResp = decisionFetch.getOrNull()
        if (decisionResp != null && decisionResp.status == "accepted" && !decisionResp.decisionPayload.isNullOrBlank()) {
            runCatching {
                completeJoinerBootstrapFromDecision(
                    pendingKey = handleKey,
                    expectedCreatorAccount = livePendingHandle.targetAccount,
                    originOperatorUrl = livePendingHandle.originOperatorUrl,
                    inviteBindContext = null,
                    handleRequestId = reqId,
                    isHandleFlow = true,
                    decisionJson = decisionResp.decisionPayload,
                )
            }.onFailure { syncIssues += "starting a chat by username" }
        }
    }
}
