package chat.haydn.shared

import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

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

/** Groups that the user archived, which stops everything that isn't sent yet. One that lost its owner still delivers. */
internal fun PersistedBetaBundle.archivedGroups(): Set<String> = appState.conversations
    .filter { it.isReadOnlyArchive && smallGroups[it.id]?.ownerLostReadOnly == false }.mapTo(HashSet()) { it.id }

/** What waits in the outbox of [conversationId] but disappeared since, or is a copy for a group that was archived since. */
internal fun PersistedBetaBundle.copiesToStop(conversationId: String, nowMs: Long = PlatformCrypto.nowEpochMillis()): List<PersistedOutboxDraft> {
    val archived = archivedGroups()
    return outboxDrafts[conversationId].orEmpty().filter { draft ->
        draft.disappearedWaiting(nowMs) || archived.isNotEmpty() && draft.isWaiting && draft.bringsGroup in archived
    }
}

/** Archives a chat or group in one step with everything in it that waits to be sent. */
internal fun PersistedBetaBundle.withArchivedChat(id: String): PersistedBetaBundle {
    val everybodyElse = (smallGroups[id]?.memberAccountIds?.size ?: 0) - 1
    val inOutbox by lazy { copiesInOutbox() }
    fun stopped(message: BetaMessage): BetaMessage = when {
        !message.isUndelivered -> message
        message.delivery == BetaDeliveryStatus.SENT_TO_SOME || message.notSentTo.size in 1 until everybodyElse -> message.copy(delivery = BetaDeliveryStatus.SENT_TO_SOME)
        else -> message.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
        // A server may have one of those already.
    }.let { stopped -> if (stopped === message) message else stopped.copy(copiesWaiting = message.notSentTo.any { GroupCopy(it, id, message.eventIdHex) in inOutbox }) }
    val title = appState.conversations.firstOrNull { it.id == id }?.title.orEmpty()
    return copy(
        waitingGroupEvents = waitingGroupEvents.mapValues { (_, events) -> events.filter { it.groupIdHex != id } }.filterValues { it.isNotEmpty() },
        groupInvitesToPass = groupInvitesToPass.filter { it.groupIdHex != id },
        conversationMeta = conversationMeta[id]?.let { conversationMeta + (id to it.copy(egressFenced = true)) } ?: conversationMeta,
        outboxDrafts = outboxDrafts[id]?.let { drafts ->
            outboxDrafts + (id to drafts.map { d ->
                if (d.status == "queued" || d.status == "prepared") d.copy(status = "quarantined", quarantineReason = "Archived for replacement chat") else d
            })
        } ?: outboxDrafts,
        appState = appState.copy(
            conversations = appState.conversations.map { chat ->
                if (chat.id != id) chat
                else chat.copy(isReadOnlyArchive = true, archiveDividerNote = "Archived · Share a new invite to chat again", messages = chat.messages.map(::stopped))
            },
            lastSyncLabel = "Chat archived · Send $title a new invite to chat again",
        ),
    )
}

/** Throws if [save] didn't work. When only the disk knows that, it is asked before anything else can happen. */
internal fun saveOrReload(save: () -> Unit, reload: () -> Unit, isSaved: () -> Boolean) {
    try {
        save()
    } catch (uncertain: UncertainWitnessCommitException) {
        reload()
        if (!isSaved()) throw uncertain
    }
}

/**
 * [sendNext] sends one copy to a member and is false after the last. Each member gets one per round, so nobody waits for all
 * that another one missed. In between, others get their turn. Where it fails, only that member has to wait for the next sync.
 */
internal suspend fun sendInTurns(accounts: List<String>, sendNext: suspend (String) -> Boolean) {
    var left = accounts
    while (left.isNotEmpty()) left = left.filter {
        yield()
        runCatching { sendNext(it) }.getOrElse { e -> if (e is CancellationException) throw e else false }
    }
}

/** A group that lost its owner [connect]s nobody any more, but what was sent before still goes out. */
internal suspend fun List<BetaConversation>.tendGroups(connect: suspend () -> Unit, deliver: suspend () -> Unit) {
    if (none { it.isGroup }) return
    if (any { it.isGroup && !it.isReadOnlyArchive }) connect()
    deliver()
}

/** [account] has its copy of a group message now. */
internal fun PersistedBetaBundle.withGroupCopySent(groupIdHex: String, eventIdHex: String, account: String): PersistedBetaBundle =
    mapGroupMessages(groupIdHex) { message ->
        // It may have been on its way already when the group was archived.
        if (message.eventIdHex != eventIdHex || !(message.isUndelivered || account in message.notSentTo)) return@mapGroupMessages message
        val missing = message.notSentTo - account
        message.copy(
            notSentTo = missing,
            copiesWaiting = if (groupIdHex in archivedGroups()) copiesInOutbox().let { left -> missing.any { GroupCopy(it, groupIdHex, eventIdHex) in left } }
            else missing.isNotEmpty(),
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
    val (group, message) = groupMessageIn(eventBytes) ?: return this
    return withGroupCopySent(group, message, account)
}

/** The IDs of the group and of its message that these bytes are a copy of. */
private fun groupMessageIn(eventBytes: ByteArray): Pair<String, String>? {
    val copy = runCatching { HaydnEvent.decode(eventBytes).kind }.getOrNull() as? EventKind.GroupSync
    if (copy?.action != "message") return null
    val message = runCatching { copy.payloadJson?.let { HaydnEvent.decode(it.hexToBytes()) } }.getOrNull() ?: return null
    return copy.groupId to message.eventIdHex
}

private data class GroupCopy(val account: String, val groupIdHex: String, val eventIdHex: String)

/** Which copies the outbox still has for whom. Something else that waits there says nothing about a group message. */
private fun PersistedBetaBundle.copiesInOutbox(): Set<GroupCopy> = conversationMeta.values.flatMapTo(HashSet()) { meta ->
    outboxDrafts[meta.groupIdHex].orEmpty().filter { it.isWaiting }.mapNotNull { draft ->
        runCatching { Base64.getDecoder().decode(draft.eventBytesB64) }.getOrNull()?.let(::groupMessageIn)
            ?.let { (group, message) -> GroupCopy(meta.peerAccountIdHex, group, message) }
    }
}

/** Says of every group message that isn't with everybody whether it is still waiting, partly sent or not sent. */
internal fun PersistedBetaBundle.withSettledGroupMessages(): PersistedBetaBundle {
    val inOutbox by lazy { copiesInOutbox() }
    val archived = archivedGroups()
    // One that some got and nothing waits for any more stays as it is. In an archived group, only a copy on its way can change something.
    fun isOpen(groupId: String, message: BetaMessage) = if (groupId in archived) message.copiesWaiting else message.isUndelivered && message.notSentTo.isNotEmpty() &&
        (message.delivery != BetaDeliveryStatus.SENT_TO_SOME || message.copiesWaiting)
    // Every sync comes by here, and mostly there is nothing to settle.
    val open = appState.conversations.filter { chat -> chat.id in smallGroups && chat.messages.any { isOpen(chat.id, it) } }.map { it.id }
    return open.fold(this) { next, groupId ->
        next.mapGroupMessages(groupId) { message ->
            if (!isOpen(groupId, message)) return@mapGroupMessages message
            val others = smallGroups.getValue(groupId).memberAccountIds.size - 1
            val waiting = message.notSentTo.any { account ->
                waitingGroupEvents[account].orEmpty().any { it.eventIdHex == message.eventIdHex } ||
                    GroupCopy(account, groupId, message.eventIdHex) in inOutbox
            }
            if (groupId in archived) return@mapGroupMessages message.copy(copiesWaiting = waiting)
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
    val gone = bundle.waitingGroupEvents.keys.filterNot(::canGetCopies)
    val next = bundle.copy(waitingGroupEvents = bundle.waitingGroupEvents - gone.toSet()).withSettledGroupMessages()
    if (next != bundle) commitBundle(next)
}
