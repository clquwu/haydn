package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

/**
 * What waits for a member of a group is saved before it goes out through the chat with them, so one that is interrupted
 * halfway is finished with the next sync.
 */

private const val MAX_WAITING_PER_MEMBER = 500

/** Lets go of the oldest questions when a member stays out of reach for too long, but never of the key to a group. */
internal fun limitWaiting(events: List<WaitingGroupEvent>): List<WaitingGroupEvent> {
    var count = events.size
    return events.filter { event -> (count <= MAX_WAITING_PER_MEMBER || event.action == GROUP_KEYS).also { stays -> if (!stays) count-- } }
}

internal fun PersistedBetaBundle.withWaiting(accounts: List<String>, event: WaitingGroupEvent) = copy(
    waitingGroupEvents = waitingGroupEvents +
        accounts.associateWith { limitWaiting(waitingGroupEvents[it].orEmpty() + event) },
)

internal fun PersistedBetaBundle.withoutWaiting(account: String, event: WaitingGroupEvent): PersistedBetaBundle {
    val left = waitingGroupEvents[account].orEmpty() - event
    return copy(waitingGroupEvents = if (left.isEmpty()) waitingGroupEvents - account else waitingGroupEvents + (account to left))
}

/** Groups that the user left or that are over. One that only lost its owner isn't among them. */
internal fun PersistedBetaBundle.archivedGroups(): Set<String> = appState.conversations
    .filter { it.isReadOnlyArchive && smallGroups[it.id]?.ownerLostReadOnly == false }.mapTo(HashSet()) { it.id }

/** Archives a chat in one step with everything in it that waits to be sent. */
internal fun PersistedBetaBundle.withArchivedChat(id: String): PersistedBetaBundle {
    fun stopped(message: BetaMessage) = if (!message.isUndelivered) message else message.copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
    val title = appState.conversations.firstOrNull { it.id == id }?.title.orEmpty()
    return copy(
        conversationMeta = conversationMeta[id]?.let { conversationMeta + (id to it.copy(egressFenced = true)) } ?: conversationMeta,
        outboxDrafts = outboxDrafts[id]?.let { drafts ->
            outboxDrafts + (id to drafts.map { d ->
                if (d.status == "queued" || d.status == "prepared") d.copy(status = "quarantined", quarantineReason = "Archived for replacement chat") else d
            })
        } ?: outboxDrafts,
        // Then no new phone goes on with it.
        restoredChats = restoredChats[id]?.let { restoredChats + (id to it.copy(goesOn = null, opened = "", keys = null)) } ?: restoredChats,
        waitingSends = waitingSends - id,
        appState = appState.copy(
            conversations = appState.conversations.map { chat ->
                if (chat.id != id) chat
                else chat.copy(isReadOnlyArchive = true, archiveDividerNote = "Archived · Share a new invite to chat again", messages = chat.messages.map(::stopped))
            },
            lastSyncLabel = "Chat archived · Send $title a new invite to chat again",
        ),
    )
}

private val BetaMessage.isUndelivered: Boolean
    get() = fromMe && (delivery == BetaDeliveryStatus.SENDING || delivery == BetaDeliveryStatus.QUEUED_OFFLINE)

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
 * [sendNext] sends one thing to a member and is false after the last. Each member gets one per round, so nobody waits for all
 * that another one missed. In between, others get their turn. Where it fails, only that member has to wait for the next sync.
 */
internal suspend fun sendInTurns(accounts: List<String>, sendNext: suspend (String) -> Boolean) {
    var left = accounts
    while (left.isNotEmpty()) left = left.filter {
        yield()
        runCatching { sendNext(it) }.getOrElse { e -> if (e is CancellationException) throw e else false }
    }
}

/** The key of a group goes to them once there is a chat again. */
internal fun PersistedBetaBundle.withoutWaitingFor(gone: List<String>): PersistedBetaBundle =
    gone.fold(copy(waitingGroupEvents = waitingGroupEvents - gone.toSet())) { next, account ->
        waitingGroupEvents[account].orEmpty().filter { it.action == GROUP_KEYS }.fold(next) { b, event ->
            b.withSecrets(event.groupIdHex) { if (account in it.slots) it.copy(toInvite = it.toInvite + account) else it }
        }
    }
