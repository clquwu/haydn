package chat.haydn.shared

import org.json.JSONObject

internal fun AndroidHaydnBetaController.disappearingDeadline(conversationId: String, createdAtMs: Long): Long? =
    DisappearingMessages.deadline(
        createdAtMs,
        bundle.appState.conversations.firstOrNull { it.id == conversationId }?.disappearingSeconds ?: 0,
    )

/** Tells everyone in the chat about the new timer, then uses it for messages sent from now on. */
internal suspend fun AndroidHaydnBetaController.setDisappearingTimerLocked(
    conversationId: String,
    seconds: Int,
): Result<Unit> {
    if (!DisappearingMessages.isValidTimer(seconds)) return Result.failure(IllegalArgumentException("Choose a listed time."))
    val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId }
        ?: return Result.failure(IllegalStateException("Chat not found."))
    if (chat.disappearingSeconds == seconds) return Result.success(Unit)
    // Two people can change the timer at once. The later change wins on every phone, so never go back in time.
    val setAtMs = maxOf(PlatformCrypto.nowEpochMillis(), chat.disappearingSetAtMs + 1)
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = setAtMs,
        kind = EventKind.DisappearingTimer(seconds),
    )
    val notice = timerNotice(event.eventIdHex, who = null, seconds = seconds, atMs = setAtMs)
    // Saved together with the event. Otherwise the others could hear of a timer that this phone doesn't use.
    val set = { b: PersistedBetaBundle -> b.withTimer(conversationId, seconds, setAtMs, event.eventIdHex) }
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

/** Applies a timer change, unless there already is a later one. Of two at the same moment, every phone picks the same. */
internal fun BetaConversation.withTimer(seconds: Int, setAtMs: Long, eventIdHex: String): BetaConversation =
    if (compareValuesBy(setAtMs to eventIdHex, disappearingSetAtMs to disappearingSetBy, { it.first }, { it.second }) < 0) this
    else copy(disappearingSeconds = seconds, disappearingSetAtMs = setAtMs, disappearingSetBy = eventIdHex)

internal fun PersistedBetaBundle.withTimer(conversationId: String, seconds: Int, setAtMs: Long, eventIdHex: String) = copy(
    appState = appState.copy(
        conversations = appState.conversations.map { if (it.id == conversationId) it.withTimer(seconds, setAtMs, eventIdHex) else it },
    ),
)

/**
 * Deletes everything past its deadline: the chat, quotes of it, reactions, loaded history, waiting
 * notifications, sent copies kept for retries, and the row in the SDK's own message database.
 * Works offline. A database row that cannot be deleted now stays listed and is tried again.
 */
internal suspend fun AndroidHaydnBetaController.purgeExpiredMessagesLocked(nowMs: Long) {
    purgeQueuedGroupEvents(nowMs)
    val drafts = bundle.outboxDrafts.withoutExpiredText(nowMs)
    if (drafts != bundle.outboxDrafts) commitBundle(bundle.copy(outboxDrafts = drafts))
    val (history, expiredInPages) = expireHistoryPages(bundle.localHistory, nowMs, stateStore::readHistoryPage, stateStore::writeHistoryPage)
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
            val epNs = endpointNs(meta.groupIdHex, meta.endpointAttempt)
            val offline = makeEndpointTransport(meta, relayClient(), allowEgress = false, ownerSession = null)
            withEndpoint(meta, existingEndpointConfig(meta, epNs), keyStoreFor(epNs), offline) { ep ->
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

/**
 * Sent and stopped messages are only kept here until the ones before them are through, which needs no text. One that is
 * still being sent keeps it, because the SDK must get the same bytes again.
 */
internal fun Map<String, List<PersistedOutboxDraft>>.withoutExpiredText(nowMs: Long) = mapValues { (_, drafts) ->
    drafts.map {
        val expired = it.expiresAtMs != null && it.expiresAtMs <= nowMs
        if (expired && it.status != "queued" && it.status != "prepared") it.copy(eventBytesB64 = "") else it
    }
}
