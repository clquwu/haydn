package chat.haydn.shared

import kotlinx.coroutines.launch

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

/** A group message for this member goes out now, or once the chat with them is there. */
internal fun AndroidHaydnBetaController.canGetCopies(account: String): Boolean =
    findActiveDmMetaForAccount(account) != null || isStillConnecting(account)

internal fun AndroidHaydnBetaController.keepEarlyGroupEvent(
    sender: String,
    senderName: String,
    event: EventKind.GroupSync,
    createdAtMs: Long,
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle,
) {
    val payload = event.payloadJson ?: return
    val inner = runCatching { HaydnEvent.decode(payload.hexToBytes()) }.getOrNull() ?: return
    val now = PlatformCrypto.nowEpochMillis()
    val early = EarlyGroupEvent(event.groupId, sender, senderName, payload, createdAtMs, DisappearingMessages.localDeadline(inner, now), now)
    commitBundle(alongside(bundle.withEarlyEvent(early)))
}

/** The app can close before the chat it came from is saved. Then it is read again, and must not push out another one. */
internal fun PersistedBetaBundle.withEarlyEvent(early: EarlyGroupEvent): PersistedBetaBundle {
    val isHere = earlyGroupEvents.any {
        it.groupIdHex == early.groupIdHex && it.senderAccountIdHex == early.senderAccountIdHex && it.payloadHex == early.payloadHex
    }
    if (isHere) return this
    val kept = limitEarly(earlyGroupEvents, early)
    return withEarlyEvents(kept, dropped = earlyGroupEvents + early - kept.toSet())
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
        skipUnlessUnsaved { handleIncomingGroupSync(e.senderAccountIdHex, e.senderName, event, e.createdAtMs, knownDeadlineMs = e.expiresAtMs) }
    }
    commitBundle(bundle.copy(earlyGroupEvents = other))
}

/** An invite between two members: to pass on if this account owns the group, to use if it is for this account. */
internal fun AndroidHaydnBetaController.receiveIntroduction(sender: String, event: EventKind.GroupSync) {
    val group = bundle.smallGroups[event.groupId]?.takeIf { it.groupIdHex !in bundle.archivedGroups() } ?: return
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
        var otherServer = ""
        val pins = runCatching {
            try {
                parseInviteLinkPins(link)
            } catch (other: OtherServerException) {
                otherServer = other.server
                parseInviteLinkPins(link, allowServer = other.server)
            }
        }.getOrNull() ?: return
        if (pins.accountPin != from) return
        val expiresAtMs = PlatformCrypto.nowEpochMillis() + GROUP_INVITE_LIFE_MS
        val agreed = bundle.groupIntroductions[from]?.let { it.agreed && it.otherServer == otherServer } == true
        val introduction = GroupIntroduction(from, event.groupId, pins.token, link, expiresAtMs = expiresAtMs, otherServer = otherServer, agreed = agreed)
        commitBundle(bundle.copy(groupIntroductions = bundle.groupIntroductions + (from to introduction)))
    }
}

/** Runs after each sync. Does nothing once every member of every group has a chat with this phone. */
internal suspend fun AndroidHaydnBetaController.connectGroupMembers() {
    serializedTx {
        val next = bundle.withHeldGroupsThatFit()
        if (next != bundle) commitBundle(next)
    }
    state.value.conversations.tendGroups(::introduceMembers) {
        val (me, waiting) = serializedTx { bundle.appState.meAccountIdHex to bundle.waitingGroupEvents.keys.toList() }
        deliverWaitingEvents(me, waiting)
    }
}

private suspend fun AndroidHaydnBetaController.introduceMembers() {
    serializedTx { runCatching { finishNewGroups() } }
    sendInTurns(serializedTx { bundle.groupInvitesToPass.map { it.to }.distinct() }) { member ->
        serializedTx { passNextInviteOn(member) }
    }
    val accounts = serializedTx {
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
}

private fun AndroidHaydnBetaController.note(introduction: GroupIntroduction) = commitBundle(
    bundle.copy(groupIntroductions = bundle.groupIntroductions + (introduction.accountIdHex to introduction)),
)

/** False when nothing more can go to [member] now. */
private suspend fun AndroidHaydnBetaController.passNextInviteOn(member: String): Boolean {
    val invite = bundle.groupInvitesToPass.firstOrNull { it.to == member } ?: return false
    val chat = findActiveDmMetaForAccount(member) ?: return false
    sendIntroduction(chat, invite.groupIdHex, invite.from, invite.to, invite.link) {
        it.copy(groupInvitesToPass = it.groupInvitesToPass - invite)
    }
    return true
}

private suspend fun AndroidHaydnBetaController.sendIntroduction(
    chat: ConversationCryptoMeta,
    groupIdHex: String,
    from: String,
    to: String,
    link: String,
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
) = enqueueAndTransmitControlEvent(
    ensureConversationAuthorizedForSend(chat.groupIdHex),
    HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.GroupSync(groupId = groupIdHex, action = "introduce", memberAccounts = listOf(from, to), payloadJson = link),
    ),
    alongside = alongside,
)

private fun AndroidHaydnBetaController.noteMissingMembers() {
    // Looked up once here, because this runs with every sync and people share many groups.
    val chats = bundle.appState.conversations.filter { !it.isGroup }
    val known = chats.mapTo(HashSet()) { it.peerAccountIdHex }
    val ready = bundle.conversationMeta.values.filter { it.enrollmentComplete && !isConversationFenced(it.groupIdHex) }.mapTo(HashSet()) { it.groupIdHex }
    val reachable = chats.filter { !it.isReadOnlyArchive && it.id in ready }.mapTo(HashSet()) { it.peerAccountIdHex }
    val missing = bundle.missingMembers(canReach = reachable::contains, isKnown = known::contains)
    if (missing != bundle.groupIntroductions) commitBundle(bundle.copy(groupIntroductions = missing))
}

/** Who still has to be introduced, each through a group whose owner can do it now. */
internal fun PersistedBetaBundle.missingMembers(canReach: (String) -> Boolean, isKnown: (String) -> Boolean): Map<String, GroupIntroduction> {
    val me = appState.meAccountIdHex
    val archived = archivedGroups()
    return smallGroups.values
        .filter { !it.ownerLostReadOnly && it.groupIdHex !in archived && it.ownerAccountIdHex != me && canReach(it.ownerAccountIdHex) }
        .flatMap { group -> group.memberAccountIds.map { it to group.groupIdHex } }
        .filter { (account, _) -> account != me && !isKnown(account) }
        .groupBy({ it.first }, { it.second })
        .mapValues { (account, groups) ->
            val begun = groupIntroductions[account] ?: GroupIntroduction(account, groups.last())
            if (begun.groupIdHex in groups) begun
            // An invite from here has to go out again, through the other owner. One that this phone used is on its way already.
            else begun.copy(groupIdHex = groups.last(), sent = begun.sent && me > account)
        }
}

private suspend fun AndroidHaydnBetaController.advance(introduction: GroupIntroduction) {
    val account = introduction.accountIdHex
    val me = bundle.appState.meAccountIdHex
    val now = PlatformCrypto.nowEpochMillis()
    if (me > account) {
        // The other member makes the invite.
        if (introduction.link.isEmpty() || introduction.sent) return
        if (introduction.expiresAtMs <= now) return note(GroupIntroduction(account, introduction.groupIdHex))
        if (introduction.waitsForYes) return
        val pins = parseInviteLinkPins(introduction.link, allowServer = introduction.otherServer.ifEmpty { null })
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

/** Everything here is saved, so nobody has to wait for it. The next sync finishes what is cut off. */
internal fun AndroidHaydnBetaController.deliverInBackground(accounts: List<String>) {
    val me = bundle.appState.meAccountIdHex
    controllerScope.launch { runCatching { deliverWaitingEvents(me, accounts) } }
}

private suspend fun AndroidHaydnBetaController.deliverWaitingEvents(me: String, accounts: List<String>) {
    sendInTurns(accounts) { account ->
        serializedTx { bundle.appState.meAccountIdHex == me && sendNextWaitingEvent(account) }
    }
    serializedTx {
        settleGroupMessages()
        if (bundle.appState.meAccountIdHex == me) saveOutcomes()
    }
}

/** False when nothing more can go to [account] now. */
private suspend fun AndroidHaydnBetaController.sendNextWaitingEvent(account: String): Boolean {
    val chat = findActiveDmMetaForAccount(account) ?: return false
    val event = bundle.waitingGroupEvents[account]?.firstOrNull() ?: return false
    val wrapped = event.takeIf { it.groupIdHex !in bundle.archivedGroups() }?.wrapped(bundle.smallGroups[event.groupIdHex])
    // One that can't be sent at all must not hold up the ones behind it.
    if (wrapped == null || (event.expiresAtMs ?: Long.MAX_VALUE) <= PlatformCrypto.nowEpochMillis()) {
        commitBundle(bundle.withoutWaiting(account, event))
        return true
    }
    // It marks the message as sent to this member. If that has to wait, the outbox does so once it gets through. The next
    // member's copy is saved before it is sent, and what came of this one with it.
    val delivery = enqueueAndTransmitControlEvent(ensureConversationAuthorizedForSend(chat.groupIdHex), wrapped, saveNow = false) {
        it.withoutWaiting(account, event)
    }
    return delivery != BetaDeliveryStatus.QUARANTINED_REVOKED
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
        vault = group.vault.ifEmpty { null },
    )
}
