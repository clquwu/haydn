package chat.haydn.shared

import android.util.Base64
import org.json.JSONObject

/*
 * Notices messages that got lost, gets them again, and says so if that doesn't work. The rules are in `MessageCounts.kt`.
 */

/** Servers keep messages for 14 days. After this long without a sync, older ones may be gone. */
private const val AWAY_MS = 13L * 24 * 3_600_000
private const val NOTE_ONLINE_MS = 12 * 3_600_000L
/** The other server of a chat may be down. */
private const val LOOK_AGAIN_MS = 30_000L
/** How far back a message that is wanted again is looked for, 32 at a time. */
private const val MOST_PAGES_BACK = 128

internal fun ConversationCryptoMeta.patience(): Patience = if (isOnQuilibrium() || readsQuilibrium()) Patience.QUILIBRIUM else Patience.SERVERS

internal fun PersistedBetaBundle.countsOf(chat: String): MessageCounts = messageCounts[chat] ?: MessageCounts()

/** An event on its way out, and what is kept about it. */
internal class CountedEvent(val number: Long, val bytes: ByteArray, val counts: MessageCounts)

internal fun PersistedBetaBundle.counted(chat: String, event: HaydnEvent, nowMs: Long): CountedEvent {
    val before = countsOf(chat)
    val (numbered, counts) = before.counted(event, nowMs)
    return try {
        CountedEvent(numbered.number ?: 0, numbered.encode(), counts)
    } catch (_: IllegalArgumentException) {
        // One that is as long as it can be goes without a number.
        CountedEvent(0, event.encode(), before)
    }
}

/** Also keeps the lines in the chat in step. */
internal fun PersistedBetaBundle.withCounts(chat: String, counts: MessageCounts, nowMs: Long): PersistedBetaBundle {
    val before = countsOf(chat)
    if (counts == before) return this
    val next = copy(messageCounts = messageCounts.filterKeys { it in conversationMeta } + (chat to counts))
    val with = appState.conversations.firstOrNull { it.id == chat } ?: return next
    return next.withLostLines(chat, with.title, before.lines, counts.lines, nowMs)
}

internal fun PersistedBetaBundle.withLostLines(chat: String, name: String, before: List<LostLine>, now: List<LostLine>, nowMs: Long): PersistedBetaBundle {
    if (before == now) return this
    val old = before.associate { it.eventIdHex to it.numbers.size }
    val new = now.associate { it.eventIdHex to it.numbers.size }
    return withChat(chat) { shown ->
        val left = shown.messages.mapNotNull {
            val count = new[it.eventIdHex]
            when {
                it.eventIdHex !in old -> it
                count == null -> null
                else -> it.copy(text = lostLineText(name, count))
            }
        }
        val added = (new - old.keys).map { (id, count) -> groupNotice(id, lostLineText(name, count), nowMs, clockTimeOf(nowMs)) }
        shown.copy(messages = left + added)
    }
}

/** No server had them yet. */
internal fun PersistedBetaBundle.withTakenBack(chat: String, drafts: List<PersistedOutboxDraft>): PersistedBetaBundle {
    val numbers = drafts.map { it.number }.filter { it > 0 }
    return if (numbers.isEmpty()) this else copy(messageCounts = messageCounts + (chat to countsOf(chat).withTakenBack(numbers)))
}

/** What came from before this may have been preceded by messages that servers deleted in time. */
internal fun PersistedBetaBundle.awayUntil(nowMs: Long): Long = if (onlineAtMs != 0L && nowMs - onlineAtMs > AWAY_MS) nowMs else awayUntilMs

/** Everything was read. */
internal fun PersistedBetaBundle.withOnline(nowMs: Long): PersistedBetaBundle =
    if (nowMs - onlineAtMs in 0 until NOTE_ONLINE_MS) this else copy(awayUntilMs = awayUntil(nowMs), onlineAtMs = nowMs)

private fun AndroidHaydnBetaController.mayTendCounts(meta: ConversationCryptoMeta) =
    meta.enrollmentComplete && !isConversationFenced(meta.groupIdHex) && meta.peerAccountIdHex !in bundle.blockedAccounts

internal fun AndroidHaydnBetaController.countsNeedWork(chat: String, nowMs: Long = PlatformCrypto.nowEpochMillis()): Boolean {
    val counts = bundle.messageCounts[chat] ?: return false
    val meta = bundle.conversationMeta[chat]?.takeIf(::mayTendCounts) ?: return false
    return counts.hasWork(nowMs, meta.patience(), mayLook = nowMs - (changeMemory.lookedForLostAtMs[chat] ?: 0L) !in 0 until LOOK_AGAIN_MS)
}

/** Whether the other server of this chat should be read too, because something is missing. */
internal fun AndroidHaydnBetaController.looksForLost(chat: String, nowMs: Long): Boolean {
    if (bundle.messageCounts[chat]?.wantsLook(nowMs) != true || nowMs - (changeMemory.lookedForLostAtMs[chat] ?: 0L) in 0 until LOOK_AGAIN_MS) return false
    changeMemory.lookedForLostAtMs[chat] = nowMs
    return true
}

/** Asks for what is missing, and answers the other phone. The chat was just read, and both accounts were checked. */
internal suspend fun AndroidHaydnBetaController.tendCounts(chat: String) {
    val meta = bundle.conversationMeta[chat]?.takeIf(::mayTendCounts) ?: return
    val nowMs = PlatformCrypto.nowEpochMillis()
    val patience = meta.patience()
    if (!bundle.countsOf(chat).hasWork(nowMs, patience, mayLook = false)) return

    val lost = bundle.countsOf(chat).toGiveUp(nowMs, patience)
    if (lost.isNotEmpty()) commitBundle(bundle.withCounts(chat, bundle.countsOf(chat).givenUp(lost, newEventId()), nowMs))

    val counts = bundle.countsOf(chat)
    if (counts.wanted.isNotEmpty()) {
        val wanted = counts.wanted.filter(counts::mayGoAgain).take(MOST_ASKED)
        // Without an answer, the other phone asks again later.
        val found = runCatching { ownMessages(meta, wanted.toSet(), nowMs) }.getOrNull()
        // Also one that is still waiting here: it comes by itself, and nobody has to miss it until then.
        val gone = if (found == null) emptyList() else wanted - found.keys
        commitBundle(bundle.withCounts(chat, counts.copy(wanted = emptyList()).withSentAgain(found.orEmpty().keys).withTakenBack(gone), nowMs))
        for (event in found.orEmpty().toSortedMap().values) queueAgain(chat, event)
    }
    suspend fun say(kind: EventKind, otherWay: Boolean, alongside: (MessageCounts) -> MessageCounts) {
        val event = HaydnEvent(eventIdHex = newEventId(), createdAtMs = nowMs, kind = kind)
        enqueueAndTransmitControlEvent(ensureConversationLocallySendable(chat), event, otherWay = otherWay) { it.withCounts(chat, alongside(it.countsOf(chat)), nowMs) }
    }
    for (part in bundle.countsOf(chat).takenBack.chunked(MOST_ASKED)) {
        say(EventKind.NotComing(part), otherWay = false) { it.copy(takenBack = it.takenBack - part.toSet()) }
    }
    val ask = bundle.countsOf(chat).toAsk(nowMs, patience)
    // Whichever server lost something may lose the question too.
    if (ask.isNotEmpty()) say(EventKind.SendAgain(ask), otherWay = true) { it.withAsked(ask, nowMs) }
    val now = bundle.countsOf(chat)
    if (now.isUnsure(nowMs, patience)) say(EventKind.HowFar(asks = true), otherWay = true) { it.copy(saidAgain = it.sent) }
    else if (now.owesWord(nowMs, patience)) say(EventKind.HowFar(), otherWay = false) { it }
    if (hasUnsent(chat)) sendWaiting(chat)
}

private fun newEventId() = PlatformCrypto.randomBytes(16).toHexLower()

/** The same message once more. The other phone shows it only once. */
private suspend fun AndroidHaydnBetaController.queueAgain(chat: String, message: OwnMessage) {
    val meta = prepareOutboxAdmission(chat, candidateDraftB64Len = message.bytesB64.length)
    val draft = PersistedOutboxDraft(
        sequence = meta.nextOutboxSequence, eventIdHex = message.event.eventIdHex, eventBytesB64 = message.bytesB64, status = "queued",
        expiresAtMs = message.event.expiresAtMs, otherWay = true,
    )
    val next = meta.copy(nextOutboxSequence = meta.nextOutboxSequence + 1)
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (chat to next),
            outboxDrafts = bundle.outboxDrafts + (chat to (bundle.outboxDrafts[chat].orEmpty() + draft)),
        ),
    )
}

internal class OwnMessage(val event: HaydnEvent, val bytesB64: String)

/** Whether the user still wants the other person to have it. */
internal fun PersistedBetaBundle.mayGoAgain(chat: String, event: HaydnEvent, nowMs: Long): Boolean =
    event.expiresAtMs?.let { it <= nowMs } != true &&
        rowsToDelete[chat].orEmpty().none { it.mine && event.isPartOf(it.target) } &&
        waitingChanges[chat].orEmpty().none { it.mine && it.text == null && event.isPartOf(it.target) }

/** By number, those of [numbers] that this phone sent and still has. */
private suspend fun AndroidHaydnBetaController.ownMessages(meta: ConversationCryptoMeta, numbers: Set<Long>, nowMs: Long): Map<Long, OwnMessage> {
    val chat = meta.groupIdHex
    val drafts = bundle.outboxDrafts[chat].orEmpty().filter { it.number in numbers }
    val found = HashMap<Long, OwnMessage>()
    fun found(event: HaydnEvent, bytesB64: String) {
        val number = event.number ?: return
        if (number in numbers && bundle.mayGoAgain(chat, event, nowMs)) found[number] = OwnMessage(event, bytesB64)
    }
    for (draft in drafts) if (!draft.isWaiting && draft.eventBytesB64.isNotEmpty()) {
        runCatching { HaydnEvent.decode(Base64.decode(draft.eventBytesB64, Base64.NO_WRAP)) }.getOrNull()?.let { found(it, draft.eventBytesB64) }
    }
    val left = numbers - drafts.mapTo(HashSet()) { it.number }
    if (left.isNotEmpty()) withEndpointOffline(meta) { ep ->
        var end = meta.messageCursor + 32
        var pages = 0
        while (end > 0 && !found.keys.containsAll(left) && pages++ < MOST_PAGES_BACK) {
            val start = (end - 32).coerceAtLeast(0L)
            val command = JSONObject().put("op", "messages").put("after", start).put("limit", 32)
            val rows = decodeOk(ep.call(command.toString().toByteArray())).optJSONArray("messages")
            for (i in 0 until (rows?.length() ?: 0)) {
                val row = rows!!.getJSONObject(i)
                if (row.optString("sender") != meta.myMemberIdHex) continue
                val bytes = row.getString("bytes").hexToBytes()
                val event = runCatching { HaydnEvent.decode(bytes) }.getOrNull() ?: continue
                if (event.number in left) found(event, Base64.encodeToString(bytes, Base64.NO_WRAP))
            }
            end = start
        }
    }
    return found
}

// --- In groups ---

/** What is missing in a group for too long is given up, with a line for each member it was from. */
internal fun PersistedBetaBundle.withLostInGroup(group: String, nowMs: Long, line: () -> String = ::newEventId): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val secrets = meta.shared
    if (secrets.onNodesAtMs != 0L && nowMs - secrets.onNodesAtMs < AFTER_OUTAGE_MS) return this
    val mayFind = secrets.mayFindMore(nowMs)
    return secrets.counts.entries.fold(this) { next, (account, counts) ->
        val lost = counts.toGiveUpInGroup(nowMs).let { all ->
            if (!mayFind) all
            else counts.missing.filter { it.number in all && nowMs - it.sinceMs >= 3L * 24 * 3_600_000L }.map { it.number }
        }
        if (lost.isEmpty()) next
        // Nothing of theirs is shown, so nothing is missing either.
        else if (account in blockedAccounts) next.withCountsInGroup(group, account, counts.withoutMissing(lost.toSet()), nowMs)
        else next.withCountsInGroup(group, account, counts.givenUp(lost, line()), nowMs)
    }
}

internal fun PersistedBetaBundle.withCountsInGroup(group: String, account: String, counts: MessageCounts, nowMs: Long): PersistedBetaBundle {
    val meta = smallGroups[group] ?: return this
    val before = meta.shared.counts.get(account) ?: MessageCounts(came = null)
    if (before == counts) return this
    return withSecrets(group) { it.copy(counts = it.counts + (account to counts)) }
        .withLostLines(group, meta.memberDisplayNames[account] ?: "Somebody", before.lines, counts.lines, nowMs)
}
