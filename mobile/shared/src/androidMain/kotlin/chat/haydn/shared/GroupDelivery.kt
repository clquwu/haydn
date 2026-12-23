package chat.haydn.shared

/**
 * A group message is saved for every member before the first copy goes out, so one that is interrupted halfway is
 * finished with the next sync. The message knows who still has no copy.
 */

private const val MAX_WAITING_PER_MEMBER = 500
private const val MAX_WAITING_CHARS_PER_MEMBER = 500_000

internal const val GROUP_CREATE = "create"

/** Lets go of the oldest messages when a member stays out of reach for too long, but never of the invite to the group. */
internal fun limitWaiting(events: List<WaitingGroupEvent>): List<WaitingGroupEvent> {
    var count = events.size
    var chars = events.sumOf { it.payloadHex.length }
    return events.filter {
        val drop = it.action != GROUP_CREATE && (count > MAX_WAITING_PER_MEMBER || chars > MAX_WAITING_CHARS_PER_MEMBER)
        if (drop) {
            count--
            chars -= it.payloadHex.length
        }
        !drop
    }
}

internal fun PersistedBetaBundle.withWaiting(accounts: List<String>, event: WaitingGroupEvent) = copy(
    waitingGroupEvents = waitingGroupEvents +
        accounts.associateWith { limitWaiting(waitingGroupEvents[it].orEmpty() + event) },
)

internal fun PersistedBetaBundle.withoutWaiting(account: String, event: WaitingGroupEvent): PersistedBetaBundle {
    val left = waitingGroupEvents[account].orEmpty() - event
    return copy(waitingGroupEvents = if (left.isEmpty()) waitingGroupEvents - account else waitingGroupEvents + (account to left))
}

/** [account] has its copy of a group message now. */
internal fun PersistedBetaBundle.withGroupCopySent(groupIdHex: String, eventIdHex: String, account: String): PersistedBetaBundle =
    mapGroupMessages(groupIdHex) { message ->
        if (message.eventIdHex != eventIdHex || !message.isUndelivered) return@mapGroupMessages message
        val missing = message.notSentTo - account
        message.copy(
            notSentTo = missing,
            copiesWaiting = missing.isNotEmpty(),
            delivery = when {
                missing.isEmpty() -> BetaDeliveryStatus.SENT_TO_RELAY
                // Its other copies are on their way right now.
                message.delivery == BetaDeliveryStatus.SENDING -> BetaDeliveryStatus.SENDING
                else -> BetaDeliveryStatus.SENT_TO_SOME
            },
        )
    }

/** [account] has the event with these bytes now, which may be a copy of a group message. */
internal fun PersistedBetaBundle.withCopySent(eventBytes: ByteArray, account: String): PersistedBetaBundle {
    val copy = runCatching { HaydnEvent.decode(eventBytes).kind }.getOrNull() as? EventKind.GroupSync
    if (copy?.action != "message") return this
    val message = runCatching { copy.payloadJson?.let { HaydnEvent.decode(it.hexToBytes()) } }.getOrNull() ?: return this
    return withGroupCopySent(copy.groupId, message.eventIdHex, account)
}

/** Says of every group message that isn't with everybody whether it is still waiting, partly sent or not sent. */
internal fun PersistedBetaBundle.withSettledGroupMessages(): PersistedBetaBundle {
    val busyAccounts = conversationMeta.values
        .filter { meta -> outboxDrafts[meta.groupIdHex].orEmpty().any { it.status == "queued" || it.status == "prepared" } }
        .mapTo(HashSet()) { it.peerAccountIdHex }
    return smallGroups.keys.fold(this) { next, groupId ->
        next.mapGroupMessages(groupId) { message ->
            if (!message.isUndelivered || message.notSentTo.isEmpty()) return@mapGroupMessages message
            val others = smallGroups.getValue(groupId).memberAccountIds.size - 1
            val waiting = message.notSentTo.any { account ->
                account in busyAccounts || waitingGroupEvents[account].orEmpty().any { it.eventIdHex == message.eventIdHex }
            }
            message.copy(
                delivery = when {
                    message.notSentTo.size < others -> BetaDeliveryStatus.SENT_TO_SOME
                    waiting -> BetaDeliveryStatus.QUEUED_OFFLINE
                    else -> BetaDeliveryStatus.FAILED
                },
                copiesWaiting = waiting,
            )
        }
    }
}

/** For the screen: who doesn't have a message that others already got. */
internal fun List<BetaMessage>.withMissingNames(group: SmallGroupMeta?): List<BetaMessage> =
    if (group == null) this else map { message ->
        if (message.delivery != BetaDeliveryStatus.SENT_TO_SOME || message.notSentTo.isEmpty()) message
        else message.copy(notSentToNames = message.notSentTo.map { group.memberDisplayNames[it] ?: "Member" })
    }

private val BetaMessage.isUndelivered: Boolean
    get() = fromMe && (delivery == BetaDeliveryStatus.SENDING || delivery == BetaDeliveryStatus.QUEUED_OFFLINE ||
        delivery == BetaDeliveryStatus.SENT_TO_SOME)

private fun PersistedBetaBundle.mapGroupMessages(groupIdHex: String, change: (BetaMessage) -> BetaMessage): PersistedBetaBundle {
    val chat = appState.conversations.firstOrNull { it.id == groupIdHex } ?: return this
    val messages = chat.messages.map(change)
    if (messages == chat.messages) return this
    return copy(
        appState = appState.copy(
            conversations = appState.conversations.map { if (it.id == groupIdHex) it.copy(messages = messages) else it },
        ),
    )
}

/** A paused or archived chat gets nothing any more, so messages stop waiting for it. */
internal fun AndroidHaydnBetaController.settleGroupMessages() {
    val gone = bundle.waitingGroupEvents.keys.filter { findActiveDmMetaForAccount(it) == null && !isStillConnecting(it) }
    val next = bundle.copy(waitingGroupEvents = bundle.waitingGroupEvents - gone.toSet()).withSettledGroupMessages()
    if (next != bundle) commitBundle(next)
}
