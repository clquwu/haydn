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
    val sent = if (conversationId in bundle.smallGroups) {
        sendGroupInnerEvent(conversationId, event, localPreviewMessage = { notice.copy(delivery = it) })
            .onFailure { removeMessage(conversationId, event.eventIdHex) }
    } else {
        sendEventInternal(conversationId, event, asyncTransmit = true) { seq, delivery, _ ->
            notice.copy(outboxSequence = seq, delivery = delivery)
        }
    }
    return sent.onSuccess {
        updateConversation(conversationId) { it.copy(disappearingSeconds = seconds, disappearingSetAtMs = setAtMs) }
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

/** Applies a timer change from someone else, unless this phone already has a later one. */
internal fun BetaConversation.withIncomingTimer(seconds: Int, setAtMs: Long, notice: BetaMessage): BetaConversation {
    val next = copy(messages = messages + notice)
    return if (setAtMs < disappearingSetAtMs) next
    else next.copy(disappearingSeconds = seconds, disappearingSetAtMs = setAtMs)
}

/**
 * Deletes everything past its deadline: the chat, quotes of it, reactions, loaded history, waiting
 * notifications, sent copies kept for retries, and the row in the SDK's own message database.
 * Works offline. A database row that cannot be deleted now stays listed and is tried again.
 */
internal suspend fun AndroidHaydnBetaController.purgeExpiredMessagesLocked(nowMs: Long) {
    purgeQueuedGroupEvents(nowMs)
    val drafts = bundle.outboxDrafts.withoutExpiredText(nowMs)
    if (drafts != bundle.outboxDrafts) commitBundle(bundle.copy(outboxDrafts = drafts))
    val expiredByChat = bundle.appState.conversations.mapNotNull { chat ->
        val ids = (chat.messages + hydratedOlderMessages[chat.id].orEmpty())
            .filter { it.isExpired(nowMs) }.map { it.eventIdHex }.toSet()
        if (ids.isEmpty()) null else chat.id to ids
    }.toMap()
    val dueRows = bundle.expiringRows
        .mapValues { (_, rows) -> rows.filterValues { it <= nowMs }.keys }
        .filterValues { it.isNotEmpty() }
    if (expiredByChat.isEmpty() && dueRows.isEmpty()) return

    if (expiredByChat.isNotEmpty()) {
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
                appState = bundle.appState.copy(
                    conversations = bundle.appState.conversations.map { it.withoutExpired(nowMs) ?: it },
                ),
            ),
        )
        for ((chat, ids) in expiredByChat) {
            hydratedOlderMessages[chat]?.let { older ->
                hydratedOlderMessages[chat] = older.filterNot { it.eventIdHex in ids }.map {
                    if (it.replyToEventIdHex in ids) it.copy(replyPreviewText = null) else it
                }
            }
        }
        publishUiState(bundle)
    }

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

private fun AndroidHaydnBetaController.updateConversation(id: String, change: (BetaConversation) -> BetaConversation) {
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.map { if (it.id == id) change(it) else it },
            ),
        ),
    )
}

private fun AndroidHaydnBetaController.removeMessage(conversationId: String, eventIdHex: String) =
    updateConversation(conversationId) { c -> c.copy(messages = c.messages.filterNot { it.eventIdHex == eventIdHex }) }
