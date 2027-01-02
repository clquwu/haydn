package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException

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
internal suspend fun AndroidHaydnBetaController.syncNowInternal(): Result<Unit> = orFailure {
    syncMutex.withLock {
        // First, because nothing is asked or read before. If it fails, [beginSync] says why.
        reloadIfCutOff()
        if (state.value.accountDeletion != null) return@withLock Result.success(Unit)
        ownClock.touch()
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        checkIfOtherHungUp()
        val forCall = serializedTx { onlyReadsCall() }
        if (forCall) return@withLock syncTheRest(null, emptyMap(), startedAtMs, forCall = true)
        val (news, mail) = coroutineScope {
            val mail = async { runCatching { readLinkedBrowsers() }.getOrDefault(emptyMap()) }
            // A server that is silent doesn't hold up the chats on the others.
            askWhatChanged(soFar = { readFirst(it) }) to mail.await()
        }
        if (news == null) return@withLock syncTheRest(null, mail, startedAtMs, forCall = false)
        news.own.forEach { (server, mark) -> noteOwnMark(server, mark) }
        readFirst(news)
        val known = news.chats.toMutableMap()
        withLooksBeside(look = { readBeside(known) }) { syncTheRest(news, mail, startedAtMs, forCall = false) }
    }
}.onFailure { if (testBuild) android.util.Log.w("HaydnSync", "round failed", it) }

internal suspend fun reloadIf(needed: () -> Boolean, reload: suspend () -> Unit): Result<Unit> =
    if (!needed()) Result.success(Unit) else runCatching { reload() }.onFailure { if (it is CancellationException) throw it }

/** A save was cut off, for example by locking the phone. Only the disk knows whether it went through. */
internal suspend fun AndroidHaydnBetaController.reloadIfCutOff(): Result<Unit> =
    reloadIf({ stateStore.needsReload }) { serializedTx { if (stateStore.needsReload) reloadState() } }

/** New messages, before anything else that a round does. What doesn't work here, the rest of the round tries again and reports. */
private suspend fun AndroidHaydnBetaController.readFirst(news: News) {
    try {
        val sync = serializedTx {
            if (!mayReadFirst()) return@serializedTx null
            val chats = chatsToReadFirst(news).ifEmpty { return@serializedTx null }
            changeMemory.last = news
            beginShortSync(chats)
        } ?: return
        val chats = sync.only.orEmpty()
        if (sync.ownFresh) askAboutListsFirst(chats)
        for (group in inOrder(chats)) readChat(group, sync, marks = news.chats)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // As above.
    }
}

/** Not before a new record of the own account is on the servers. The usual steps bring it there before any chat goes on. */
private fun AndroidHaydnBetaController.mayReadFirst(): Boolean {
    val app = bundle.appState
    return app.isOnboarded && app.storageInitState == StorageInitState.READY && !stateStore.needsReload && bundle.pendingStatementPublicationJson.isNullOrBlank()
}

/** What came in since the round began. [known] are the marks that were read already, or that the round reads itself. */
private suspend fun AndroidHaydnBetaController.readBeside(known: MutableMap<String, ChangeMark>) {
    val newer = newestMarks(known).filter { (name, mark) -> known[name]?.let { it != mark } == true }
    if (newer.isEmpty() || !mayReadFirst()) return
    known += newer
    val (sync, groups) = urgentTx {
        val last = changeMemory.last?.takeIf { mayReadFirst() } ?: return@urgentTx null
        val news = last.copy(chats = last.chats + newer)
        changeMemory.last = news
        val groups = groupsWithNews(news).filter { group -> bundle.smallGroups[group]?.shared?.readable.orEmpty().any { it.box.id in newer } }
        chatsToReadFirst(news).filter { it in newer }.takeIf { it.isNotEmpty() }?.let { beginShortSync(it) } to groups
    } ?: return
    sync?.only?.let { chats -> for (chat in inOrder(chats)) readChat(chat, sync, marks = newer, isUrgent = true) }
    for (group in groups) readGroup(group, News(newer, emptyMap()))
}

private fun AndroidHaydnBetaController.inOrder(chats: Collection<String>): List<String> = slowOnesLast(chats, ::isSlow)

/** Its server is silent, or a look took long and led to nothing. */
private fun AndroidHaydnBetaController.isSlow(chat: String): Boolean = chat in changeMemory.slow ||
    bundle.conversationMeta[chat]?.originOperatorUrl?.let { serverOutages.isSilent(OhttpRoutingPolicy.normalizeOrigin(it)) } == true

/** Everything for one chat, in as many turns as that needs. With the [marks] of the servers from before. */
private suspend fun AndroidHaydnBetaController.readChat(groupId: String, sync: SyncRound, marks: Map<String, ChangeMark>?, isUrgent: Boolean = false) {
    suspend fun inTurn(block: suspend () -> Unit) = if (isUrgent) urgentTx { block() } else serializedTx { block() }
    do inTurn {
        val after = sync.goOnAfter
        sync.goOnAfter = null
        if (bundle.appState.meAccountIdHex == sync.accountIdHex) {
            sync.unread += groupId
            fun readTo() = bundle.conversationMeta[groupId]?.messageCursor
            val before = readTo()
            val beganAtMs = android.os.SystemClock.elapsedRealtime()
            var finished = false
            // Nobody else waits for a chat that led to nothing the last time.
            if (isSlow(groupId)) givingWay.during { finished = syncChat(groupId, sync, after) } else finished = syncChat(groupId, sync, after)
            // Setting one up takes long by itself, and has to get on.
            val tookLong = android.os.SystemClock.elapsedRealtime() - beganAtMs > SLOW_AFTER_MS
            if (!finished && tookLong && bundle.conversationMeta[groupId]?.enrollmentComplete == true) changeMemory.slow += groupId else changeMemory.slow -= groupId
            changeMemory.looked(groupId, finished, broughtSomething = readTo() != before)
            if (sync.goOnAfter == null) marks?.get(groupId)?.let { mark -> changeMemory.watch.looked(groupId, mark, finished) }
        }
    } while (sync.goOnAfter != null)
}

/** Everything that isn't a new message, and the chats where something else is to be done. */
private suspend fun AndroidHaydnBetaController.syncTheRest(news: News?, mail: Map<String, BrowserMail>, startedAtMs: Long, forCall: Boolean): Result<Unit> {
    // What was read first, or leaving the app, can have been cut off since the round began. Nothing can be saved before this.
    reloadIfCutOff().onFailure { return Result.failure(it) }
    // Servers that answer are quicker than the nodes. Asking servers that are silent takes long, so then the nodes come first.
    if (news != null) readGroups(news)
    syncQuilibrium(news)
    if (!forCall) syncGroupsOnNodes()
    if (!forCall && news == null) readGroups(null)
    if (!forCall) syncAccountNews(serversTell = news != null && news.silent.isEmpty())
    val (known, needsAll) = if (forCall) null to false else serializedTx {
        changeMemory.begins(news)
        runCatching { beginSync(news, mail, startedAtMs) }
    }.getOrElse { return Result.failure(it) }
    val sync = known ?: (if (needsAll) beginFullSync(news) else Result.success(null))
        .getOrElse { return Result.failure(it) }
        ?: serializedTx { beginSyncWithoutServers() }
        ?: return Result.success(Unit)
    val chats = sync.only ?: serializedTx { bundle.conversationMeta.keys.toList() }
    if (sync.ownFresh) askAboutListsFirst(chats)
    // Read beside this in the meantime, so with what is known now.
    for (groupId in inOrder(chats)) readChat(groupId, sync, marks = if (news == null) null else serializedTx { changeMemory.last?.chats })
    serializedTx { if (bundle.appState.meAccountIdHex == sync.accountIdHex) noteRead(startedAtMs, sync.unread) }
    if (sync.only == null) tendGroups()
    runSteps(finishingSteps.map { step -> suspend { step(sync) } }, givingWay, { serializedTx { it() } }, mutableListOf(), tries = 1) { bundle.appState.meAccountIdHex == sync.accountIdHex }
    return serializedTx {
        if (sync.only == null) news?.account?.forEach { (name, mark) -> changeMemory.watch.looked(name, mark, sync.issues.isEmpty()) }
        runCatching { if (bundle.appState.meAccountIdHex == sync.accountIdHex) reportSync(sync) }
    }
}

/** A locked phone only alerts what came after this. Chats that still have [unread] messages stay where they were. */
private fun AndroidHaydnBetaController.noteRead(startedAtMs: Long, unread: Collection<String>) {
    readUpTo = readUpTo.after(startedAtMs, unread.map { bundle.ownWakeChannel(it) })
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
        hasUnfinishedRequests() ||
        bundle.pendingOutgoingInvites.isNotEmpty() ||
        bundle.heldInviteRequests.isNotEmpty() ||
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

/** What a full sync, or a turn of [OwnClock], has to know from one step to the next. */
internal class FullSync(val accountIdHex: String, val hasNews: Boolean, private val serversTell: Boolean = true) {
    /** There is news about invites, or a server that can't say. */
    val asksAll get() = hasNews || !serversTell
    val issues = mutableListOf<String>()
    var ownFresh = false
    /** Whether usernames and requests are looked at. That has to be signed. */
    var looks = false
    var marks: Map<String, ChangeMark> = emptyMap()
    /** Whether every server said which requests by username there are. */
    var knowsRequests = true
}

/**
 * What has to be done before the chats, with accounts that are only for one of them. Every step gets its own turn, because each
 * one waits for servers. Null without a connection.
 */
private suspend fun AndroidHaydnBetaController.beginFullSync(news: News?): Result<SyncRound?> = runCatching {
    val issue = runCatching { checkServers() }.exceptionOrNull()?.let { "checking the server connection" }
    val sync = serializedTx {
        leaveServersOffTheList()
        noteServersThatAreDown()
        FullSync(bundle.appState.meAccountIdHex, news?.account.orEmpty().any { (name, mark) -> changeMemory.watch.hasNews(name, mark) }, news != null && news.silent.isEmpty())
            .apply { issue?.let { issues += it } }
            // Without any server, each of the steps would only wait in vain.
            .takeIf { bundle.appState.relayConnected }
    } ?: return@runCatching null
    // Another account can have been restored between two steps.
    val isDone = runSteps(accountSteps.map { step -> suspend { step(sync) } }, givingWay, { serializedTx { it() } }, sync.issues, tries = 3) {
        bundle.appState.isOnboarded && bundle.appState.meAccountIdHex == sync.accountIdHex
    }
    if (!isDone) return@runCatching null
    SyncRound(sync.accountIdHex, sync.issues, sync.ownFresh)
}

/** In this order: the own account is checked before any chat is set up or read (Audit R2-C02, H-01, R3-H02). */
private val accountSteps: List<suspend AndroidHaydnBetaController.(FullSync) -> Unit> = listOf(
    // Only while somebody waits for it: after making the account, or after adding or removing a device.
    { publishStatement(relayClient(), bundle.appState, it.issues) },
    { planRecords(); planWordsAboutNodes() },
    { shareChatAccounts { server -> isGivenUp(server) || serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(server)) } },
    // The same: an answer that the person gave.
    { replayOwnerDecisions(it.issues) },
    { lookForInviteRequests(it) },
    { sync ->
        sync.ownFresh = runCatching { checkOwnList() }.onFailure { sync.issues += "checking your account for changes" }.isSuccess
    },
    { renewOffers() },
    { sync -> if (sync.ownFresh) lookForNewPhones() },
    { checkNewContacts() },
    { checkArchivedMembers() },
    { lookAgainForDeletedContacts() },
    { sendHeldInviteRequests(it.issues) },
    { advanceOutgoingInvites(relayClient(), bundle.appState, PlatformCrypto.nowEpochMillis(), it.issues, it.asksAll) },
    { advanceOutgoingHandles(relayClient(), bundle.appState, PlatformCrypto.nowEpochMillis(), it.issues, it.hasNews) },
    { runCatching { eraseUnusedChatAccounts() } },
)

/** What the user's real account does by itself, see [OwnClock]. Never add a step here that something in a chat waits for. */
private val ownSteps: List<suspend AndroidHaydnBetaController.(FullSync) -> Unit> = listOf(
    { planRecords() },
    { bringOwnRecord() },
    { sync ->
        if (!updateChatServers()) sync.issues += "updating the server of a chat"
        runCatching { checkRemovalEverywhere() }
    },
    { sync -> if (sync.looks || bundle.hasUrgentOwnWork()) checkOwnUsernames(relayClient(), bundle.appState, sync.issues) },
    { sync -> if (sync.looks) lookForHandleRequests(sync) },
    { sync -> if (sync.looks && sync.knowsRequests && knowsInviteRequests) reclaimGroupRegistrations(relayClient(), PlatformCrypto.nowEpochMillis()) },
    { checkOwnAccount(it) },
    { fillVouchers() },
    { sync -> if (sync.looks || bundle.hasUrgentOwnWork()) tellServersOfUnblocks() },
    { tendSaves() },
)

/** Everything that is due for the user's real account. Not part of a sync, so that no server sees it together with a chat. */
internal suspend fun AndroidHaydnBetaController.ownTurn() {
    val sync = serializedTx {
        val app = bundle.appState
        if (!mayTendAccount()) return@serializedTx null
        val marks = ownAccount.marks.toMap()
        val hasNews = marks.any { (server, mark) -> changeMemory.watch.hasNews(OWN + server, mark) && ownAccount.isTimeToTry(server, mark) }
        // Where no question says so, looking is the only way.
        val isBlind = app.relayUrls.any { it.trim().trimEnd('/') !in marks }
        FullSync(app.meAccountIdHex, hasNews).also {
            it.marks = marks
            it.looks = hasNews || ownAccount.isTimeToLook() || isBlind && ownAccount.isTimeToLookBlind() ||
                (bundle.waitsForUsername() || bundle.unblocksToTell.isNotEmpty()) && ownAccount.isTimeToTry()
        }
    } ?: return
    val isDone = runSteps(ownSteps.map { step -> suspend { step(sync) } }, givingWay, { serializedTx { it() } }, sync.issues, tries = 3) {
        bundle.appState.isOnboarded && bundle.appState.meAccountIdHex == sync.accountIdHex && !stateStore.needsReload
    }
    if (!isDone) return
    serializedTx {
        if (bundle.appState.meAccountIdHex != sync.accountIdHex) return@serializedTx
        for ((server, mark) in sync.marks) changeMemory.watch.looked(OWN + server, mark, sync.issues.isEmpty())
        if (sync.looks) ownAccount.looked(finished = sync.issues.isEmpty() && bundle.unblocksToTell.isEmpty(), sync.marks)
        if (sync.looks && sync.knowsRequests) notedRequests(sync.marks)
        ownAccount.issues = sync.issues.distinct()
        // A problem with a chat stays, and the next sync names both.
        if (bundle.appState.lastError.let { it == null || it == ownError }) showIssues(emptyList())
    }
}

internal fun AndroidHaydnBetaController.mayTendAccount(): Boolean {
    val app = bundle.appState
    return app.isOnboarded && app.storageInitState == StorageInitState.READY && app.relayConnected && !stateStore.needsReload &&
        state.value.accountDeletion == null && bundle.pendingStatementPublicationJson == null
}

private const val OWN = "own|"

/** Saved in the same turn, or a request answered in between would come back. */
private suspend fun AndroidHaydnBetaController.lookForInviteRequests(sync: FullSync) {
    val nowMs = PlatformCrypto.nowEpochMillis()
    dropExpiredInvites(nowMs)
    openInviteAskedAtMs.keys.retainAll(bundle.publishedInviteOffers.keys)
    val toAsk = bundle.invitesToAskAbout(sync.asksAll, openInviteAskedAtMs, nowMs)
    val (verified, all, failedOrigins, answers) = checkInviteRequests(sync.issues, toAsk)
    val again = bundle.publishedInviteOffers.filterValues { it.again.isNotEmpty() }.mapValues { it.value.again }
    val incoming = all.filter { verified[it.token]?.senderAccount !in bundle.blockedAccounts && it.token !in again }
    knowsInviteRequests = failedOrigins.isEmpty()
    val before = bundle.appState.pendingRequests.mapTo(HashSet()) { it.token }
    val toNotify = bundle.unnotifiedIncomingKeys.withRequests("inv|", incoming.map { it.token }, before)
    if (verified != bundle.verifiedIntroductions || toNotify != bundle.unnotifiedIncomingKeys || incoming != bundle.appState.pendingRequests) commitBundle(
        bundle.copy(
            verifiedIntroductions = verified,
            unnotifiedIncomingKeys = toNotify,
            appState = bundle.appState.copy(pendingRequests = incoming),
        ),
    )
    // Only once it is saved, or a round that was cut off would lose a request.
    openInviteAskedAtMs.heardOf(answers, incoming.mapTo(HashSet()) { it.token }, nowMs)
    // Nobody has to accept these: they are for chats that go on.
    for ((token, chat) in again) verified[token]?.let { asks ->
        runCatching { letBackIn(asks, chat) }.onFailure { if (it is CancellationException) throw it else sync.issues += "setting up a chat again" }
    }
}

/** Saved in the same turn, as above. With [fetched], what the servers said before counts. */
internal suspend fun AndroidHaydnBetaController.lookForHandleRequests(sync: FullSync, fetched: FetchedRequests? = null) {
    val (incoming, failedOrigins) = checkHandleRequests(relayClient(), bundle.appState, sync.issues, fetched)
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
 * NO pending owner decision, NO active conversation, NO active invite/handle request, and older than 24h.
 */
private suspend fun AndroidHaydnBetaController.reclaimGroupRegistrations(relay: HttpRelayClient, nowMs: Long) {
    if (bundle.pendingGroupRegistrations.isEmpty()) return
    val activeHandleKeys = bundle.appState.pendingHandleRequests.map { "handle:${it.originOperatorUrl}:${it.id}" }.toSet()
    val nextRegs = bundle.pendingGroupRegistrations.toMutableMap()
    var regsChanged = false
    for ((regKey, reg) in bundle.pendingGroupRegistrations.toMap()) {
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
    var fresh = runCatching { lookAtOwnList(sync.hasNews) }
    if (fresh.isFailure || relay.isWaitingForRecord(sync.accountIdHex)) {
        runCatching { sendOwnRecordAgain() }
        fresh = runCatching { fetchOwnList() }
    }
    fresh
        .onFailure { sync.issues += if (relay.saysDeleted(sync.accountIdHex)) "this account was deleted" else "checking your account for changes" }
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
                creatorName = held.creatorName,
                creatorReal = held.creatorReal,
            )
        }.onFailure { syncIssues += "sending an invite request" }
        // Once sealed, the request is retried below like any other.
        val sealed = held.token in bundle.pendingOutgoingInvites
        if (tried.isSuccess || sealed || held.expiresAtMs <= nowMs) {
            // Used, withdrawn or expired meanwhile. The user was told that it's on its way.
            val lost = tried.getOrDefault(false) != true && !sealed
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
    val ownFresh = runCatching { checkOwnList() }.onFailure { issues += "checking your account for changes" }.isSuccess
    return SyncRound(bundle.appState.meAccountIdHex, issues, ownFresh, only = chats)
}

/** Chats over Quilibrium don't need a server for every message. */
private fun AndroidHaydnBetaController.beginSyncWithoutServers(): SyncRound? {
    if (!bundle.appState.isOnboarded || bundle.appState.relayConnected || stateStore.needsReload) return null
    return chatsWithoutServers().filter { it in quilibriumMemory.news || hasUnsent(it) }.takeIf { it.isNotEmpty() }
        ?.let { SyncRound(bundle.appState.meAccountIdHex, mutableListOf(), ownFresh = false, only = it) }
}

/** Also when the account was deleted: its chats are closed then, and there is nothing more to check. */
private suspend fun AndroidHaydnBetaController.isUpToDate(peer: String, quiet: Boolean, issues: MutableList<String>): Boolean {
    if (isDeletedContact(peer)) {
        unprovenDeletionPauses.end(peer)
        return true
    }
    val now = System.currentTimeMillis()
    if (!unprovenDeletionPauses.isOver(peer, now)) return false
    val result = runCatching { checkListOf(peer, quiet) }
    if (result.isSuccess || isDeletedContact(peer)) {
        unprovenDeletionPauses.end(peer)
        return true
    }
    if (result.exceptionOrNull() is UnprovenAccountDeletionException) {
        // Keep the chat open and messages waiting, without reporting "Sync incomplete" or forcing full syncs every round.
        unprovenDeletionPauses.failed(peer, now, offline = !state.value.relayConnected)
        return false
    }
    issues += "checking your contacts’ accounts for changes"
    return false
}

/** Something this phone started and has to finish. What is about usernames is up to [OwnClock]. */
internal fun AndroidHaydnBetaController.hasUnfinishedRequests(): Boolean =
    !bundle.pendingStatementPublicationJson.isNullOrBlank() || bundle.pendingOwnerDecisions.isNotEmpty() || bundle.pendingGroupRegistrations.isNotEmpty()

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
    // Where nothing happened, what the server said some minutes ago is enough. Asking about everybody at once would tell it who they are.
    val quiet = isQuiet(groupId)
    if (quiet && canWaitForList(peer)) return true
    val checked = sync.ownFresh && if (quiet) sync.peerFresh[peer] ?: isUpToDate(peer, quiet = true, syncIssues)
    else sync.peerFresh.getOrPut(peer) { isUpToDate(peer, quiet = false, syncIssues) }
    if (checked) bundle.conversationMeta[groupId]?.let { noteAccountsChecked(it, ageMs = if (quiet) RecordWatch.OLDEST_MS else ownAccount.ageMs(ownClock.activeSinceMs)) }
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
        if (bundle.owesProfileNow(groupId)) {
            runCatching { sendProfile(latestMeta) }.onFailure { syncIssues += "sending your name and picture" }
        }
        if (groupId in bundle.chatsToTellRead) {
            runCatching { sendReadReceipt(groupId) }.onFailure { syncIssues += "sending a read receipt" }
        }
        bundle.conversationMeta[groupId]?.takeIf { checked && serversNeedWork(it) }?.let { settleServers(it) }
        if (checked && !hasUnsent(groupId)) runCatching { readLeftServers(groupId) }.onFailure { if (it is CancellationException) throw it }
        if (quilibriumMayWorkNow(latestMeta)) settleQuilibrium(groupId)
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
            if (checked) runCatching { tendCounts(groupId) }.onFailure { if (it is CancellationException) throw it }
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
    { sync -> if (sync.only == null) { tendLargeFiles(); tendLostFiles() } },
    { sync ->
        val next = if (sync.only == null && sync.issues.isEmpty()) bundle.withOnline(PlatformCrypto.nowEpochMillis()) else bundle
        if (next != bundle) commitBundle(next)
    },
    { closeArchivedChats() },
    { finishDeletedChats() },
    { keepOwnHistory() },
    // Seed-free device linking: poll active 5-minute pairing session if user opened QR/code!
    { if (bundle.appState.activeDeviceLinkSession != null) pollDeviceLinkSessionLocked() },
    // Last, because it only makes later chats faster.
    { sync -> if (sync.only == null && bundle.appState.relayConnected) fillSpareAccounts() },
)

private fun AndroidHaydnBetaController.syncedLabel() = "Synced · ${formatTime(PlatformCrypto.nowEpochMillis())}"

/** Only the time changed, which is not worth writing everything. The next save includes it. */
private fun AndroidHaydnBetaController.showSynced(label: String) {
    if (label == bundle.appState.lastSyncLabel) return
    bundle = bundle.copy(appState = bundle.appState.copy(lastSyncLabel = label))
    publishUiState(bundle)
}

private fun AndroidHaydnBetaController.reportSync(sync: SyncRound) {
    val syncErr = showIssues(sync.issues)
    if (sync.only == null) lastFullHousekeepingAtMs = PlatformCrypto.nowEpochMillis()
    if (syncErr != null) error(syncErr)
}

/** Those of the chats, and what the last turn of [OwnClock] couldn't do. Returns what the screen says. */
private fun AndroidHaydnBetaController.showIssues(ofChats: List<String>): String? {
    val uniqueIssues = (ofChats + ownAccount.issues).distinct()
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
    ownError = syncErr.takeIf { ofChats.isEmpty() }
    return syncErr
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

internal suspend fun AndroidHaydnBetaController.checkOwnUsernames(relay: HttpRelayClient, app: HaydnAppState, syncIssues: MutableList<String>) {
    // 0c. Reconcile ambiguous pre-PUT public handle publications & retry pending removals (Audit Codex R11-H04 / R12-H04)
    if (bundle.pendingHandlePublications.isNotEmpty()) {
        val pubLeft = runCatching { reconcilePendingHandlePublicationsInternal() }
            .getOrDefault(if (bundle.hasUsernameToSend(PlatformCrypto.nowEpochMillis())) 1 else 0)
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
            needsNewProof = { !bundle.isGivenUp(it.handle) && needsNewProof(it) },
            isChosenElsewhere = { bundle.isChosenElsewhere(it) },
            renew = { server, username -> registerHandle(listOf(server), username, app.meName) },
            onProblem = { syncIssues += CHECKING_USERNAME },
        )
        val nowMs = PlatformCrypto.nowEpochMillis()
        val next = syncHandleDiscoveryFields(bundle.withUsernames(check, relay.operatorUrls, nowMs, usernamesPutBackAtMs))
        val isNew = next.pendingHandlePublications != bundle.pendingHandlePublications
        if (next != bundle) commitBundle(next)
        if (isNew && bundle.hasUsernameToSend(nowMs)) runCatching { reconcilePendingHandlePublicationsInternal() }.onFailure { if (it is CancellationException) throw it }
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

/** Its account goes away together with the invite. */
private fun AndroidHaydnBetaController.dropExpiredInvites(nowMs: Long) {
    val expired = bundle.publishedInviteOffers.values.filter { it.expiresAtMs in 1 until nowMs }.mapTo(HashSet()) { it.token }
    if (expired.isEmpty()) return
    commitBundle(
        bundle.copy(
            publishedInviteOffers = bundle.publishedInviteOffers - expired,
            verifiedIntroductions = bundle.verifiedIntroductions - expired,
            pendingGroupRegistrations = bundle.pendingGroupRegistrations - expired.map { "invite:$it" }.toSet(),
            appState = if (bundle.appState.activeInviteCode in expired) bundle.appState.copy(activeInviteCode = null, activeInviteLink = null) else bundle.appState,
        ),
    )
}

private data class InviteRequests(
    val verified: MutableMap<String, VerifiedIntroductionRecord>,
    val incoming: List<PendingInviteRequest>,
    val failedOrigins: Set<String>,
    val answers: Map<String, List<PendingInviteRequest>?>,
)

private suspend fun AndroidHaydnBetaController.checkInviteRequests(
    syncIssues: MutableList<String>,
    toAsk: Collection<PublishedInviteOfferMeta>,
): InviteRequests {
    // 1. Authenticated invite inbox + MANDATORY NTRU introduction verification (Audit R2-C01, R2-H01, Codex R11-M05)
    // Preserve cached per-origin invite requests whenever an operator fails during a partial refresh!
    val offers = bundle.publishedInviteOffers
    val answers = askForInviteRequests(toAsk)
    if (answers.values.any { it == null }) syncIssues += "checking invites"
    val inviteFailedOrigins = answers.filterValues { it == null }.keys.mapTo(HashSet()) { offers.getValue(it).originOperatorUrl }
    val incomingReqsRaw = answers.values.filterNotNull().flatten() + bundle.appState.pendingRequests.filter { answers[it.token] == null }

    val verifiedMap = bundle.verifiedIntroductions.toMutableMap()
    val verifiedIncomingReqs = mutableListOf<PendingInviteRequest>()
    for (req in incomingReqsRaw) {
        val existing = verifiedMap[req.token]
        if (existing != null) {
            // Audit R2-H01: NEVER allow relay to mutate sender or intro on an already-verified token!
            if (req.joinerAccount == existing.senderAccount || req.joinerAccount == existing.peer.side) {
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
        val me = offerMeta.me
        val opened = runCatching {
            val sender = statementOfSide(req.joinerAccount, req.originOperatorUrl)
            // Audit Codex R9-M05: if a crash happened after the SDK received it and before it was saved here, it is opened again.
            val slot = queryNativeIntroductionSlotStates(me)[offerMeta.slot]
            val receipt = slot?.takeIf { it.offerIdHex == offerMeta.offerIdHex && it.stateKind == "received" }?.receiptHex
            if (receipt.isNullOrEmpty()) openIntroductionEnvelopeJson(sender, req.sealedIntroJson, me)
            else reopenPendingIntroductionJson(offerMeta.slot, receipt, me)
        }.getOrNull() ?: continue

        if (opened.senderAccount != req.joinerAccount) continue
        // Without a proof of who asks there is nobody to show.
        val hello = SealedIntroCrypto.openInviteIntro(opened.bodyText) ?: continue
        val who = hello.who
        // Such an answer could only go out in the open.
        if (who.replyKey == null) continue
        val peer = try {
            checkAsker(who, req.token, side = opened.senderAccount, askedSide = me.accountIdHex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Nothing was asked for this, so it would be the same the next time.
            continue
        }
        if (hello.text.encodeToByteArray().size > HaydnConstants.MAX_INTRO_TEXT_BYTES) continue
        val record = VerifiedIntroductionRecord(
            token = req.token,
            senderAccount = who.account,
            senderDisplayName = DisplayNamePolicy.clean(hello.name) ?: NEW_CONTACT,
            introText = hello.text,
            receiptHex = opened.receiptHex,
            offerSha256 = offerMeta.offerSha256,
            offerIdHex = offerMeta.offerIdHex,
            originOperatorUrl = offerMeta.originOperatorUrl.ifEmpty { req.originOperatorUrl },
            setup = hello.setup?.takeIf { it.isValid },
            peer = peer,
        )
        verifiedMap[req.token] = record
        verifiedIncomingReqs += req.copy(
            joinerAccount = record.senderAccount,
            joinerDisplayName = record.senderDisplayName,
            introText = record.introText,
            originOperatorUrl = record.originOperatorUrl,
        )
    }
    return InviteRequests(verifiedMap, verifiedIncomingReqs, inviteFailedOrigins, answers)
}

/** By invite, what is waiting for it, or null if its server didn't answer. */
private suspend fun AndroidHaydnBetaController.askForInviteRequests(
    offers: Collection<PublishedInviteOfferMeta>,
): Map<String, List<PendingInviteRequest>?> = coroutineScope {
    offers.filter { it.originOperatorUrl.isNotEmpty() }.map { offer ->
        async {
            val account = offer.me.accountIdHex
            offer.token to try {
                relayClientFor(listOf(offer.originOperatorUrl), through = bundle.appState.relayUrls)
                    .listInviteRequestsChecked(account, proofSigner("GET", "/v1/invites/inbox/$account", me = offer.me))
                    .takeIf { it.failedOrigins.isEmpty() }?.items?.filter { it.token == offer.token }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }.awaitAll().toMap()
}

private suspend fun AndroidHaydnBetaController.declineBlocked(relay: HttpRelayClient, request: PendingHandleRequest) {
    // Known before the server is, or an unblock could miss it.
    bundle.withDeclined(request).let { if (it != bundle) commitBundle(it) }
    runCatching { declineOnServer(relay, request) }
}

/** What the servers have, and the records of those who ask. This needs none of the phone's keys, except for what [proof] signs. */
internal class FetchedRequests(
    val account: String,
    /** Those that this phone knew of. If somebody answers one meanwhile, it must not come back. */
    val before: List<PendingHandleRequest>,
    val inbox: InboxFetchResult<PendingHandleRequest>,
    val received: List<PendingHandleRequest>,
    val records: Map<String, Result<StatementFetchResult>>,
)

/** It was checked before, and is again once it is accepted. Asking for the same account over and over would tell who it is from. */
private fun PendingHandleRequest.isSameAs(before: PendingHandleRequest?): Boolean =
    before?.peer != null && before.asker == asker && before.sealedRequestJson == sealedRequestJson &&
        before.introProofJson == introProofJson && before.clientRequestId == clientRequestId

internal suspend fun AndroidHaydnBetaController.fetchHandleRequests(relay: HttpRelayClient, app: HaydnAppState, proof: OperatorProofSigner): FetchedRequests {
    val before = app.pendingHandleRequests.associateBy { "${it.originOperatorUrl}|${it.id}" }
    val inbox = relay.listHandleRequestsChecked(app.meAccountIdHex, proof)
    // What only this phone knows about a request isn't for the server to say. One that the server could have read or changed is nobody's.
    val received = inbox.items.filter { it.isSealed }.map { it.copy(senderDisplayName = "", introText = "", setup = null, askedBy = "", peer = null) }
    // All of them at once: nothing can be sent while this waits.
    val records = coroutineScope {
        received.filterNot { it.isSameAs(before["${it.originOperatorUrl}|${it.id}"]) }.associateBy { it.asker }.mapValues { (sender, request) ->
            async {
                // An account that was made for the request is only on the server that got it.
                val from = relayClientFor(listOf(request.originOperatorUrl), through = relay.operatorUrls)
                try {
                    Result.success(from.fetchLatestAccountStatementChecked(sender, statementVerifier(), requireAllOperators = false, allowOutage = true))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
        }.mapValues { it.value.await() }
    }
    return FetchedRequests(app.meAccountIdHex, app.pendingHandleRequests, inbox, received, records)
}

/** Whether people can ask this account by username, as far as this phone knows. */
internal fun PersistedBetaBundle.getsRequests(): Boolean = appState.publicHandlePublished || publishedHandleBindings.isNotEmpty() ||
    pendingHandlePublications.isNotEmpty() || pendingHandleRemovals.isNotEmpty() || !handleDiscoveryReconciled

/** The requests, and the servers that did not answer. */
private suspend fun AndroidHaydnBetaController.checkHandleRequests(
    relay: HttpRelayClient,
    app: HaydnAppState,
    syncIssues: MutableList<String>,
    fetched: FetchedRequests? = null,
): Pair<List<PendingHandleRequest>, Set<String>> {
    // 2. Authenticated exact-match handle inbox + recipient-side async DeviceDocument verification
    //    (Audit Neon H-01 / R5-M08 / R5-M09 / Codex R11-H04 / Codex R11-M05)
    //    Keep polling while published OR while any removal obligation is still pending, and preserve
    //    previously verified cached requests on partial operator failures OR transient verification errors!
    val prevVerifiedHandleByKey = bundle.appState.pendingHandleRequests.associateBy { "${it.originOperatorUrl}|${it.id}" }
    var handleFailedOrigins: Set<String> = emptySet()
    // What was fetched before is only read. Somebody who is blocked must not be able to make this account sign something at each unlock.
    suspend fun refuse(request: PendingHandleRequest) { if (fetched == null) declineBlocked(relay, request) }
    val incomingHandleReqs = if (bundle.getsRequests()) {
        val requests = runCatching {
            fetched ?: fetchHandleRequests(relay, app, proofSigner("GET", "/v1/handles/inbox/${app.meAccountIdHex}"))
        }.onFailure { syncIssues += "checking username requests" }.getOrNull()
        val handleFetchRes = requests?.inbox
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
        val freshlyVerified = mutableListOf<PendingHandleRequest>()
        for (hreq in requests?.received.orEmpty()) {
            val hk = "${hreq.originOperatorUrl}|${hreq.id}"
            val before = prevVerifiedHandleByKey[hk]
            if (before != null && hreq.isSameAs(before)) {
                if (before.senderAccount in bundle.blockedAccounts) refuse(before)
                else freshlyVerified += before
                continue
            }
            var resolvedHreq = hreq
            val verifyOutcome: Boolean? = try {
                when (
                    val r = requests!!.records.getValue(hreq.asker).getOrThrow()
                ) {
                    is StatementFetchResult.Found -> {
                        verifyStatementJsonAndMeta(hreq.senderAccount, r.statementJson, null)
                        val handleGroupHex = SetupTexts.requestSubject(hreq.handle)
                        val (nonce, _) = verifyPeerAsyncDeviceDocument(
                            peerAccountIdHex = hreq.senderAccount,
                            peerLatestStmtJson = r.statementJson,
                            docEnvObj = JSONObject(requireShallowJson(hreq.introProofJson)),
                            groupHex = handleGroupHex,
                            scopeLabel = HANDLE_REQUEST_SCOPE,
                            transcriptBytes = hreq.transcript(app.meAccountIdHex),
                            maxLifetimeSecs = 30L * 86_400L,
                        )
                        val freshNonce = "${hreq.senderAccount}|$HANDLE_REQUEST_SCOPE|$nonce" !in bundle.usedScopedReplayNonces
                        if (freshNonce) {
                            if (bundle.sealedIntroPrivHex.length == 64 && bundle.sealedIntroPubHex.length == 64) {
                                val aad = SetupTexts.sealedRequest(hreq.handle, app.meAccountIdHex, hreq.senderAccount, hreq.clientRequestId)
                                val openedPayload = SealedIntroCrypto.openUsernameRequest(
                                    recipientPrivKeyHex = bundle.sealedIntroPrivHex,
                                    recipientPubKeyHex = bundle.sealedIntroPubHex,
                                    aadString = aad,
                                    sealedJson = hreq.sealedRequestJson,
                                )
                                val who = openedPayload.who
                                require(ChatIdentity.isValid(who)) { "Not an account" }
                                val side = requireNotNull(who.chat) { "No account for the chat" }
                                require(side != hreq.senderAccount) { "The request and the chat need their own accounts" }
                                resolvedHreq = hreq.copy(
                                    senderAccount = who.account,
                                    askedBy = hreq.senderAccount,
                                    peer = checkAsker(who, hreq.clientRequestId, side, askedSide = ""),
                                    senderDisplayName = openedPayload.displayName,
                                    introText = openedPayload.introText,
                                    setup = openedPayload.setup?.takeIf { it.isValid },
                                )
                                true
                            } else {
                                false
                            }
                        } else {
                            false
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
                true -> if (resolvedHreq.senderAccount in bundle.blockedAccounts) {
                    // The server only knows an account that was made for this request, so there is nothing for it to block.
                    refuse(resolvedHreq)
                } else freshlyVerified += resolvedHreq.copy(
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
    asksAll: Boolean,
) {
    sentInviteAskedAtMs.keys.retainAll(bundle.pendingOutgoingInvites.keys)
    // 4a. Retry any unsubmitted outgoing invite reservations idempotently (R7-H05), then advance decisions!
    for ((token, pinned) in bundle.pendingOutgoingInvites.toMap()) {
        fun dropIfOver() {
            if (pinned.isOver(nowMs)) commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites - token))
        }
        // Its server may be gone for good.
        fun noAnswer(issue: String) {
            dropIfOver()
            if (!pinned.isExpired(nowMs)) syncIssues += issue
        }
        if (!pinned.submitted) {
            val bodyBytes = JSONObject()
                .put("joiner_account", pinned.me.accountIdHex)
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
        // One that was only sent just now is always asked about.
        if (pinned.submitted && !asksAll && !livePinned.isTimeToAsk(sentInviteAskedAtMs[token], nowMs)) continue
        // Only an answer that leaves nothing to do counts, see below.
        sentInviteAskedAtMs.remove(token)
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
            sentInviteAskedAtMs[token] = nowMs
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
                    decisionJson = requireNotNull(ChatIdentity.reveal(decisionResp.decisionPayload, livePinned.replyKeyHex, token)) { "Not an answer to this invite" },
                    me = livePinned.me,
                    creatorReal = livePinned.creatorReal,
                    replyKeyHex = livePinned.replyKeyHex,
                )
            }.onFailure { syncIssues += "starting a chat from an invite" }
        } else if (decisionResp.status == "declined" || decisionResp.status == "expired") {
            commitBundle(bundle.copy(pendingOutgoingInvites = bundle.pendingOutgoingInvites - token))
        } else sentInviteAskedAtMs[token] = nowMs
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
    for ((handleKey, pendingHandle) in bundle.pendingOutgoingHandles.toMap()) {
        val reqAgeMs = (nowMs - pendingHandle.createdAtMs).coerceAtLeast(0L)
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
                val bodyBytes = SealedUsernameRequest(pendingHandle.sealedRequestJson, pendingHandle.introProofJson)
                    .body(pendingHandle.requestId).toByteArray(Charsets.UTF_8)
                relay.submitHandleRequest(
                    pendingHandle.handle,
                    bodyBytes,
                    proofSigner("POST", target, bodyBytes, pendingHandle.askedBy),
                    strictOperatorUrl = pendingHandle.originOperatorUrl.ifEmpty { null },
                )
            }
            if (retryHandle.isFailure) {
                syncIssues += "sending a username request"
                // Audit Codex R12-M05: do NOT `continue`! Still poll decision below using durable requestId!
            } else {
                when (val outcome = retryHandle.getOrThrow()) {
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
        }
        val livePendingHandle = bundle.pendingOutgoingHandles[handleKey] ?: continue
        if (!sendsNow && !hasNews && !isTimeToAsk(handleKey, pendingHandle.createdAtMs, nowMs)) continue
        handleAskedAtMs[handleKey] = nowMs
        val reqId = livePendingHandle.requestId
        val decisionFetch = runCatching {
            val target = "/v1/handles/outgoing/${livePendingHandle.handle}/decision?request_id=$reqId"
            relay.fetchHandleDecision(
                livePendingHandle.handle,
                proofSigner("GET", target, me = livePendingHandle.askedBy),
                requestId = reqId,
                strictOperatorUrl = livePendingHandle.originOperatorUrl.ifEmpty { null },
            )
        }.onFailure { syncIssues += "checking replies to username requests" }
        val decisionResp = decisionFetch.getOrNull()
        if (decisionResp != null && decisionResp.status == "accepted" && !decisionResp.decisionPayload.isNullOrBlank()) {
            runCatching {
                completeJoinerBootstrapFromDecision(
                    pendingKey = handleKey,
                    // The account for the chat only becomes known with the answer.
                    expectedCreatorAccount = null,
                    originOperatorUrl = livePendingHandle.originOperatorUrl,
                    inviteBindContext = null,
                    handleRequestId = reqId,
                    isHandleFlow = true,
                    decisionJson = requireNotNull(ChatIdentity.reveal(decisionResp.decisionPayload, livePendingHandle.replyKeyHex, reqId)) { "Not an answer to this request" },
                    me = livePendingHandle.me,
                    creatorReal = livePendingHandle.targetAccount,
                    replyKeyHex = livePendingHandle.replyKeyHex,
                )
            }.onFailure { syncIssues += "starting a chat by username" }
        }
    }
}
