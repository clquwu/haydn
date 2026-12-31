package chat.haydn.shared

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceEndpoint
import org.json.JSONObject

internal fun AndroidHaydnBetaController.disappearingDeadline(conversationId: String, createdAtMs: Long): Long? =
    DisappearingMessages.deadline(
        createdAtMs,
        bundle.appState.conversations.firstOrNull { it.id == conversationId }?.disappearingSeconds ?: 0,
    )

/** A phone's clock never goes beyond this, the year 2100. */
private const val LAST_CLOCK_MS = 4_102_444_800_000L

/** Tells everyone in the chat about the new timer, then uses it for messages sent from now on. */
internal suspend fun AndroidHaydnBetaController.setDisappearingTimerLocked(
    conversationId: String,
    seconds: Int,
): Result<Unit> {
    if (!DisappearingMessages.isValidTimer(seconds)) return Result.failure(IllegalArgumentException("Choose a listed time."))
    val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId }
        ?: return Result.failure(IllegalStateException("Chat not found."))
    if (chat.disappearingSeconds == seconds) return Result.success(Unit)
    val nowMs = PlatformCrypto.nowEpochMillis()
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = chat.nextTimerAtMs(nowMs),
        kind = EventKind.DisappearingTimer(seconds),
    )
    val notice = timerNotice(event.eventIdHex, who = null, seconds = seconds, atMs = nowMs)
    // Saved together with the event. Otherwise the others could hear of a timer that this phone doesn't use.
    val set = { b: PersistedBetaBundle -> b.withTimer(conversationId, event) }
    return if (conversationId in bundle.smallGroups) {
        sendGroupInnerEvent(conversationId, event, alongside = set, localPreviewMessage = { notice.copy(delivery = it) })
    } else {
        sendEventInternal(conversationId, event, asyncTransmit = true, alongside = set) { seq, delivery, _ ->
            notice.copy(outboxSequence = seq, delivery = delivery)
        }
    }
}

internal fun AndroidHaydnBetaController.timerNotice(eventIdHex: String, who: String?, seconds: Int, atMs: Long) =
    BetaMessage(
        eventIdHex = eventIdHex,
        fromMe = who == null,
        senderName = who,
        text = DisappearingMessages.notice(who, seconds),
        createdAtMs = atMs,
        timeLabel = formatTime(atMs),
        isNotice = true,
    )

/** The time that a new change says. It comes after the last one, also when that is from a phone whose clock is ahead. */
internal fun BetaConversation.nextTimerAtMs(nowMs: Long): Long = maxOf(nowMs, disappearingSetAtMs + 1)

/**
 * Applies a timer change, unless there already is a later one. Of two at the same moment, every phone picks the same.
 * They compare the times as they were sent, however wrong those are, because each phone has to see the same numbers.
 */
internal fun BetaConversation.withTimer(change: HaydnEvent): BetaConversation {
    val timer = change.kind as? EventKind.DisappearingTimer ?: return this
    // Nobody can use up the numbers, so there is always room for the next change.
    val setAtMs = minOf(change.createdAtMs, maxOf(disappearingSetAtMs, LAST_CLOCK_MS) + 1_000)
    val isOlder = setAtMs < disappearingSetAtMs || (setAtMs == disappearingSetAtMs && change.eventIdHex < disappearingSetBy)
    return if (isOlder) this
    else copy(disappearingSeconds = timer.seconds, disappearingSetAtMs = setAtMs, disappearingSetBy = change.eventIdHex)
}

/** Only one that counts is [shown]. A notice about an older one would say something that isn't so. */
internal fun BetaConversation.withTimer(change: HaydnEvent, shown: (BetaConversation) -> Unit): BetaConversation =
    withTimer(change).also { if (it !== this) shown(it) }

internal fun PersistedBetaBundle.withTimer(conversationId: String, change: HaydnEvent) = copy(
    appState = appState.copy(
        conversations = appState.conversations.map { if (it.id == conversationId) it.withTimer(change) else it },
    ),
)

/**
 * Deletes everything past its deadline: the chat, quotes of it, reactions, loaded history, waiting
 * notifications, sent copies kept for retries, and the row in the SDK's own message database.
 * Works offline. A database row that cannot be deleted now stays listed and is tried again.
 */
internal suspend fun AndroidHaydnBetaController.purgeExpiredMessagesLocked(nowMs: Long) {
    stopDisappearedSends(nowMs)
    runCatching { settleChanges() }
    runCatching { deleteRowsLocked() }
    val drafts = bundle.outboxDrafts.withoutExpiredText(nowMs)
    if (drafts != bundle.outboxDrafts) commitBundle(bundle.copy(outboxDrafts = drafts))
    val (history, expiredInPages) = expireHistoryPages(bundle.localHistory, nowMs, stateStore::readHistoryPage, stateStore::writeHistoryPage) { old, new ->
        if (old in loadedHistoryPages) loadedHistoryPages += new
    }
    val expiredByChat = bundle.appState.conversations.mapNotNull { chat ->
        val ids = (chat.messages + hydratedOlderMessages[chat.id].orEmpty())
            .filter { it.isExpired(nowMs) }.map { it.eventIdHex }.toSet() + expiredInPages[chat.id].orEmpty()
        if (ids.isEmpty()) null else chat.id to ids
    }.toMap()
    val left = bundle.appState.conversations.map { (it.withoutExpired(nowMs) ?: it).withoutUnread(expiredByChat[it.id].orEmpty()) }
    val dueRows = bundle.expiringRows
        .mapValues { (_, rows) -> rows.filterValues { it <= nowMs }.keys }
        .filterValues { it.isNotEmpty() }

    // Quotes can expire without any message here doing so.
    if (expiredByChat.isNotEmpty() || left != bundle.appState.conversations || history != bundle.localHistory) {
        val keys = expiredByChat.flatMap { (chat, ids) -> ids.map { "msg|$chat|$it" } }.toSet()
        commitBundle(
            bundle.copy(
                reactionIndex = bundle.reactionIndex.mapValues { (chat, byMessage) ->
                    byMessage - expiredByChat[chat].orEmpty()
                }.filterValues { it.isNotEmpty() },
                conversationMeta = bundle.conversationMeta.mapValues { (chat, meta) ->
                    val ids = expiredByChat[chat] ?: return@mapValues meta
                    if (meta.hiddenEventIds.none { it in ids }) meta
                    else meta.copy(hiddenEventIds = meta.hiddenEventIds.filterNot { it in ids })
                },
                unnotifiedIncomingKeys = bundle.unnotifiedIncomingKeys.filterNot { it in keys },
                localHistory = history,
                appState = bundle.appState.copy(conversations = left),
            ),
        )
    }
    var changed = false
    for ((chat, older) in hydratedOlderMessages.toMap()) {
        hydratedOlderMessages[chat] = older.withoutExpired(nowMs) ?: continue
        changed = true
    }
    if (changed) publishUiState(bundle)

    for ((groupId, rows) in dueRows) {
        val meta = bundle.conversationMeta[groupId]
        val done = meta == null || runCatching {
            withEndpointOffline(meta) { ep ->
                for (id in rows) {
                    decodeOk(ep.call(JSONObject().put("op", "purge_message").put("id", id).toString().toByteArray()))
                }
            }
        }.isSuccess
        if (done) {
            val left = bundle.expiringRows[groupId].orEmpty() - rows
            commitBundle(
                bundle.copy(
                    expiringRows = if (left.isEmpty()) bundle.expiringRows - groupId else bundle.expiringRows + (groupId to left),
                ),
            )
        }
        // The outbox keeps sent bytes so a retry matches exactly. Drop them once they are safely uploaded.
        runCatching { retireResolvedPrefixIfNeeded(groupId, forceIfAny = true) }
    }
}

/** Somebody can set the phone's clock, and waiting doesn't notice that. */
private const val LOOK_AT_CLOCK_MS = 5_000L

/** While the app is in front. Hides first, because deleting has to wait for whatever is being sent or read. */
suspend fun AndroidHaydnBetaController.hideExpiredMessages() = withContext(Dispatchers.Default) {
    _state.hideExpired {
        // Not cut off by the next change of the state.
        controllerScope.launch { serializedTx { runCatching { purgeExpiredMessagesLocked(PlatformCrypto.nowEpochMillis()) } } }
    }
}

internal suspend fun MutableStateFlow<HaydnAppState>.hideExpired(hidden: () -> Unit = {}) = collectLatest { shown ->
    val deadline = shown.conversations.minOfOrNull { it.nextDeadlineMs } ?: Long.MAX_VALUE
    if (deadline == Long.MAX_VALUE) return@collectLatest
    while (PlatformCrypto.nowEpochMillis() < deadline) delay(minOf(deadline - PlatformCrypto.nowEpochMillis(), LOOK_AT_CLOCK_MS))
    val nowMs = PlatformCrypto.nowEpochMillis()
    update { state -> state.copy(conversations = state.conversations.map { it.withoutExpired(nowMs) ?: it }) }
    hidden()
}

internal fun <T> AndroidHaydnBetaController.withEndpointOffline(meta: ConversationCryptoMeta, block: (CoppiceEndpoint) -> T): T {
    val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
    val offline = makeEndpointTransport(meta, relayClient(), allowEgress = false, ownerSession = null)
    return withEndpoint(meta, existingEndpointConfig(meta, epNs), keyStoreFor(epNs), offline, block)
}

/** Takes what disappeared before it was sent out of the outbox. Nobody could read it any more, and it takes up room. */
private fun AndroidHaydnBetaController.stopDisappearedSends(nowMs: Long) {
    for ((groupId, drafts) in bundle.outboxDrafts) {
        val gone = drafts.filter { it.disappearedWaiting(nowMs) }
        val meta = bundle.conversationMeta[groupId]
        if (gone.isEmpty() || meta == null || isConversationFenced(groupId)) continue
        runCatching {
            // The SDK first, because it sends what it has encrypted by itself. It has nothing before the chat is set up.
            val stopped = if (!meta.enrollmentComplete) gone else withEndpointOffline(meta) { ep -> gone.filter { takeBack(ep, it.sequence) } }
            if (stopped.isNotEmpty()) commitBundle(bundle.withoutSends(groupId, stopped))
        }
    }
}

internal val PersistedOutboxDraft.isWaiting: Boolean get() = status == "queued" || status == "prepared"

internal fun PersistedOutboxDraft.disappearedWaiting(nowMs: Long): Boolean = isWaiting && expiresAtMs != null && expiresAtMs <= nowMs

/** A stopped chat never sends anything again, so what waited in it must not take up the room of others. Its messages stay as not sent. */
internal fun PersistedBetaBundle.withoutStoppedText(): PersistedBetaBundle {
    val stopped = outboxDrafts.filter { (chat, drafts) -> conversationMeta[chat]?.egressFenced == true && drafts.any { it.eventBytesB64.isNotEmpty() } }
    if (stopped.isEmpty()) return this
    return copy(outboxDrafts = outboxDrafts + stopped.mapValues { (_, drafts) -> drafts.map { it.copy(eventBytesB64 = "") } })
}

/** Their numbers are never used again, and the SDK forgets them together with the ones after them. */
internal fun PersistedBetaBundle.withoutSends(conversationId: String, stopped: List<PersistedOutboxDraft>): PersistedBetaBundle {
    val numbers = stopped.mapTo(HashSet()) { it.sequence }
    return copy(outboxDrafts = outboxDrafts + (conversationId to outboxDrafts[conversationId].orEmpty().filter { it.sequence !in numbers })).withTakenBack(conversationId, stopped)
}

/**
 * Sent and stopped messages are only kept here until the ones before them are through, which needs no text. One that is
 * still being sent keeps it, because the SDK must get the same bytes again.
 */
internal fun Map<String, List<PersistedOutboxDraft>>.withoutExpiredText(nowMs: Long) = mapValues { (_, drafts) ->
    drafts.map {
        val expired = it.expiresAtMs != null && it.expiresAtMs <= nowMs
        if (expired && !it.isWaiting) it.copy(eventBytesB64 = "") else it
    }
}
