package chat.haydn.shared

/**
 * Connects the members of a group with each other.
 *
 * Group messages travel over the encrypted chat between each two members. The owner has one with everybody, but the
 * others may never have met. For each such pair, one of them makes a one-time invite for exactly that account, the
 * owner passes it on, and the other uses it. The chat it opens stays hidden and only carries group messages. The
 * owner sees the invite, but it is only accepted from the account it was made for.
 */

private const val MAX_EARLY_EVENTS = 300
private const val MAX_EARLY_PER_SENDER = 100
private const val MAX_EARLY_CHARS_PER_SENDER = 300_000
private const val MAX_MISSED_GROUPS = 20
private const val EARLY_EVENT_LIFE_MS = 7L * 24 * 60 * 60 * 1000

/** Coppice has 16 invite slots, and an unanswered invite keeps its slot for a week. The rest is for the user's own invites. */
private const val MAX_SLOTS_IN_USE = 10
private const val MAX_LINK_BYTES = 1024
private const val RETRY_MS = 60_000L

private fun AndroidHaydnBetaController.chatsWith(account: String) =
    bundle.appState.conversations.filter { !it.isGroup && it.peerAccountIdHex == account }

/** True for a member whose chat with this phone is not there yet. A paused or archived chat is never replaced. */
internal fun AndroidHaydnBetaController.isStillConnecting(account: String): Boolean {
    if (findActiveDmMetaForAccount(account) != null) return false
    return chatsWith(account).all { chat ->
        !chat.isReadOnlyArchive && !isConversationFenced(chat.id) &&
            bundle.conversationMeta[chat.id]?.enrollmentComplete == false
    }
}

internal fun AndroidHaydnBetaController.keepEarlyGroupEvent(
    sender: String,
    senderName: String,
    event: EventKind.GroupSync,
    createdAtMs: Long,
) {
    val payload = event.payloadJson ?: return
    val inner = runCatching { HaydnEvent.decode(payload.hexToBytes()) }.getOrNull() ?: return
    val now = PlatformCrypto.nowEpochMillis()
    val early = EarlyGroupEvent(event.groupId, sender, senderName, payload, createdAtMs, DisappearingMessages.localDeadline(inner, now), now)
    val kept = limitEarly(bundle.earlyGroupEvents, early)
    commitBundle(bundle.withEarlyEvents(kept, dropped = bundle.earlyGroupEvents + early - kept.toSet()))
}

/** One sender can't take the room of the others, and the oldest go first. */
internal fun limitEarly(events: List<EarlyGroupEvent>, new: EarlyGroupEvent): List<EarlyGroupEvent> {
    var chars = 0
    val (same, others) = (events + new).partition { it.senderAccountIdHex == new.senderAccountIdHex }
    val fromSender = same.takeLast(MAX_EARLY_PER_SENDER).takeLastWhile {
        chars += it.payloadHex.length
        chars <= MAX_EARLY_CHARS_PER_SENDER
    }
    return (others + fromSender).sortedBy { it.receivedAtMs }.takeLast(MAX_EARLY_EVENTS)
}

private fun PersistedBetaBundle.withEarlyEvents(kept: List<EarlyGroupEvent>, dropped: List<EarlyGroupEvent>) = copy(
    earlyGroupEvents = kept,
    missedEarlyGroups = (missedEarlyGroups + dropped.map { it.groupIdHex }).distinct().takeLast(MAX_MISSED_GROUPS),
)

private fun AndroidHaydnBetaController.noteMissedMessages(groupIdHex: String, atMs: Long) {
    val notice = BetaMessage(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        fromMe = false,
        senderName = null,
        text = "Some messages sent before this group reached your phone are missing.",
        createdAtMs = atMs,
        timeLabel = formatTime(atMs),
        isNotice = true,
    )
    commitBundle(
        bundle.copy(
            missedEarlyGroups = bundle.missedEarlyGroups - groupIdHex,
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.map { if (it.id == groupIdHex) it.copy(messages = it.messages + notice) else it },
            ),
        ),
    )
}

/** Disappearing messages are deleted on time here too, and early messages for a group that never appears after a week. */
internal fun AndroidHaydnBetaController.purgeQueuedGroupEvents(nowMs: Long) {
    val waiting = bundle.waitingGroupEvents
        .mapValues { (_, events) -> events.filter { (it.expiresAtMs ?: Long.MAX_VALUE) > nowMs } }
        .filterValues { it.isNotEmpty() }
    val (tooOld, early) = bundle.earlyGroupEvents.filter { (it.expiresAtMs ?: Long.MAX_VALUE) > nowMs }
        .partition { nowMs - it.receivedAtMs >= EARLY_EVENT_LIFE_MS }
    if (waiting == bundle.waitingGroupEvents && early == bundle.earlyGroupEvents) return
    commitBundle(bundle.copy(waitingGroupEvents = waiting).withEarlyEvents(early, dropped = tooOld))
}

/** Finishes groups whose start was interrupted after they were saved. */
private suspend fun AndroidHaydnBetaController.finishNewGroups() {
    for (groupId in bundle.newGroupsToFinish()) showEarlyMessages(bundle.smallGroups.getValue(groupId))
}

internal fun PersistedBetaBundle.newGroupsToFinish(): Set<String> =
    (missedEarlyGroups + earlyGroupEvents.map { it.groupIdHex }).filterTo(LinkedHashSet()) { it in smallGroups }

/** What arrived before the group did. */
internal suspend fun AndroidHaydnBetaController.showEarlyMessages(group: SmallGroupMeta) {
    if (group.groupIdHex in bundle.missedEarlyGroups) noteMissedMessages(group.groupIdHex, group.createdAtMs)
    replayEarlyGroupEvents(group.groupIdHex)
}

private suspend fun AndroidHaydnBetaController.replayEarlyGroupEvents(groupIdHex: String) {
    val (now, other) = bundle.earlyGroupEvents.partition { it.groupIdHex == groupIdHex }
    if (now.isEmpty()) return
    for (e in now) {
        val event = EventKind.GroupSync(groupId = groupIdHex, action = "message", payloadJson = e.payloadHex)
        skipUnlessUnsaved { handleIncomingGroupSync(e.senderAccountIdHex, e.senderName, event, e.createdAtMs) }
    }
    commitBundle(bundle.copy(earlyGroupEvents = other))
}

/** An invite between two members: to pass on if this account owns the group, to use if it is for this account. */
internal fun AndroidHaydnBetaController.receiveIntroduction(sender: String, event: EventKind.GroupSync) {
    val group = bundle.smallGroups[event.groupId] ?: return
    val me = bundle.appState.meAccountIdHex
    val (from, to) = event.memberAccounts.takeIf { it.size == 2 } ?: return
    val link = event.payloadJson?.takeIf { it.length <= MAX_LINK_BYTES } ?: return
    if (from >= to || from !in group.memberAccountIds || to !in group.memberAccountIds) return
    if (group.ownerAccountIdHex == me) {
        if (sender != from || to == me) return
        val invite = GroupInviteToPass(event.groupId, from, to, link)
        val others = bundle.groupInvitesToPass.filterNot { it.groupIdHex == event.groupId && it.from == from && it.to == to }
        commitBundle(bundle.copy(groupInvitesToPass = others + invite))
    } else if (sender == group.ownerAccountIdHex && to == me && chatsWith(from).isEmpty()) {
        val pins = runCatching { parseInviteLinkPins(link) }.getOrNull() ?: return
        if (pins.accountPin != from) return
        val introduction = GroupIntroduction(from, event.groupId, pins.token, link, expiresAtMs = PlatformCrypto.nowEpochMillis() + GROUP_INVITE_LIFE_MS)
        commitBundle(bundle.copy(groupIntroductions = bundle.groupIntroductions + (from to introduction)))
    }
}

/** Runs after each sync. Does nothing once every member of every group has a chat with this phone. */
internal suspend fun AndroidHaydnBetaController.connectGroupMembers() {
    if (state.value.conversations.none { it.isGroup && !it.isReadOnlyArchive }) return
    val accounts = serializedTx {
        runCatching { finishNewGroups() }
        runCatching { passInvitesOn() }
        noteMissingMembers()
        val now = PlatformCrypto.nowEpochMillis()
        bundle.groupIntroductions.values.filter { it.nextTryAtMs <= now }.map { it.accountIdHex }
    }
    for (account in accounts) {
        serializedTx {
            val introduction = bundle.groupIntroductions[account] ?: return@serializedTx
            runCatching { advance(introduction) }.onFailure {
                val latest = bundle.groupIntroductions[account] ?: introduction
                note(latest.copy(nextTryAtMs = PlatformCrypto.nowEpochMillis() + RETRY_MS))
            }
        }
    }
    serializedTx {
        sendWaitingEvents(bundle.waitingGroupEvents.keys)
        settleGroupMessages()
    }
}

private fun AndroidHaydnBetaController.note(introduction: GroupIntroduction) = commitBundle(
    bundle.copy(groupIntroductions = bundle.groupIntroductions + (introduction.accountIdHex to introduction)),
)

private suspend fun AndroidHaydnBetaController.passInvitesOn() {
    for (invite in bundle.groupInvitesToPass) {
        val chat = findActiveDmMetaForAccount(invite.to) ?: continue
        sendIntroduction(chat, invite.groupIdHex, invite.from, invite.to, invite.link)
        commitBundle(bundle.copy(groupInvitesToPass = bundle.groupInvitesToPass - invite))
    }
}

private suspend fun AndroidHaydnBetaController.sendIntroduction(
    chat: ConversationCryptoMeta,
    groupIdHex: String,
    from: String,
    to: String,
    link: String,
) = enqueueAndTransmitControlEvent(
    ensureConversationAuthorizedForSend(chat.groupIdHex),
    HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.GroupSync(groupId = groupIdHex, action = "introduce", memberAccounts = listOf(from, to), payloadJson = link),
    ),
)

private fun AndroidHaydnBetaController.noteMissingMembers() {
    val me = bundle.appState.meAccountIdHex
    val missing = bundle.smallGroups.values
        .filter { !it.ownerLostReadOnly && it.ownerAccountIdHex != me && findActiveDmMetaForAccount(it.ownerAccountIdHex) != null }
        .flatMap { group -> group.memberAccountIds.map { it to group.groupIdHex } }
        .filter { (account, _) -> account != me && chatsWith(account).isEmpty() }
        .associate { (account, groupId) -> account to (bundle.groupIntroductions[account] ?: GroupIntroduction(account, groupId)) }
    if (missing != bundle.groupIntroductions) commitBundle(bundle.copy(groupIntroductions = missing))
}

private suspend fun AndroidHaydnBetaController.advance(introduction: GroupIntroduction) {
    val account = introduction.accountIdHex
    val me = bundle.appState.meAccountIdHex
    val now = PlatformCrypto.nowEpochMillis()
    if (me > account) {
        // The other member makes the invite.
        if (introduction.link.isEmpty() || introduction.sent) return
        if (introduction.expiresAtMs <= now) return note(GroupIntroduction(account, introduction.groupIdHex))
        val pins = parseInviteLinkPins(introduction.link)
        check(
            reserveInviteInternal(
                token = pins.token,
                introText = "Group member",
                expectedCreatorAccount = account,
                expectedOfferSha256 = pins.offerSha256Pin!!,
                strictOriginUrl = pins.strictOriginUrl,
                groupOnly = true,
                creatorName = pins.creatorDisplayName.orEmpty(),
            ),
        )
        return note(introduction.copy(sent = true))
    }
    val request = bundle.verifiedIntroductions[introduction.token]
    if (request != null) {
        if (request.senderAccount == account) {
            acceptInviteRequest(introduction.token)
        } else {
            // Somebody else used it. Make another one later.
            declineInviteRequest(introduction.token)
            note(GroupIntroduction(account, introduction.groupIdHex, nextTryAtMs = now + RETRY_MS))
        }
        return
    }
    var invite = introduction
    if (invite.token.isEmpty() || invite.expiresAtMs <= now) {
        if (bundle.publishedInviteOffers.size + bundle.pendingSlotRetirements.size >= MAX_SLOTS_IN_USE) {
            return note(introduction.copy(nextTryAtMs = now + RETRY_MS))
        }
        // Both members have a chat with the owner, so its server is one they both use.
        val owner = bundle.smallGroups[introduction.groupIdHex]?.let { findActiveDmMetaForAccount(it.ownerAccountIdHex) }
        val (token, link) = createInvite(forGroupMember = account, server = owner?.originOperatorUrl?.ifBlank { null })
        invite = GroupIntroduction(account, introduction.groupIdHex, token, link, expiresAtMs = now + GROUP_INVITE_LIFE_MS)
        note(invite)
    }
    if (!invite.sent) {
        val group = bundle.smallGroups[invite.groupIdHex] ?: return
        val owner = findActiveDmMetaForAccount(group.ownerAccountIdHex) ?: return
        sendIntroduction(owner, invite.groupIdHex, me, account, invite.link)
        note(invite.copy(sent = true))
    }
}

internal suspend fun AndroidHaydnBetaController.sendWaitingEvents(accounts: Collection<String>) {
    for (account in accounts) runCatching { sendWaitingEvents(account) }.onFailure {
        if (it is kotlinx.coroutines.CancellationException) throw it
    }
}

private suspend fun AndroidHaydnBetaController.sendWaitingEvents(account: String) {
    val chat = findActiveDmMetaForAccount(account) ?: return
    while (true) {
        val event = bundle.waitingGroupEvents[account]?.firstOrNull() ?: return
        val wrapped = event.wrapped(bundle.smallGroups[event.groupIdHex])
        // One that can't be sent at all must not hold up the ones behind it.
        if (wrapped == null || (event.expiresAtMs ?: Long.MAX_VALUE) <= PlatformCrypto.nowEpochMillis()) {
            commitBundle(bundle.withoutWaiting(account, event))
            continue
        }
        // It marks the message as sent to this member. If that has to wait, the outbox does so once it gets through.
        val delivery = enqueueAndTransmitControlEvent(ensureConversationAuthorizedForSend(chat.groupIdHex), wrapped) {
            it.withoutWaiting(account, event)
        }
        if (delivery == BetaDeliveryStatus.QUARANTINED_REVOKED) return
    }
}

/** Null if there is nothing to send, or nothing that another phone would accept. */
internal fun WaitingGroupEvent.wrapped(group: SmallGroupMeta?): HaydnEvent? = toGroupSync(group)?.let { kind ->
    HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        // The envelope carries the deadline so each pairwise copy is deleted on time.
        expiresAtMs = expiresAtMs,
        kind = kind,
    ).takeIf { runCatching { it.encode() }.isSuccess }
}

private fun WaitingGroupEvent.toGroupSync(group: SmallGroupMeta?): EventKind.GroupSync? = when {
    action != GROUP_CREATE -> EventKind.GroupSync(groupId = groupIdHex, action = action, payloadJson = payloadHex)
    group == null -> null
    else -> EventKind.GroupSync(
        groupId = groupIdHex,
        action = GROUP_CREATE,
        title = DisplayNamePolicy.clean(group.title) ?: "Group",
        ownerAccount = group.ownerAccountIdHex,
        memberAccounts = group.memberAccountIds,
        memberNames = group.memberAccountIds.map { DisplayNamePolicy.clean(group.memberDisplayNames[it].orEmpty()) ?: "Contact" },
    )
}
