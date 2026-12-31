package chat.haydn.shared

/** The [HaydnBetaController.endActiveCall] reason when a call rang out. */
const val CALL_NOT_ANSWERED = "no answer"

internal fun AndroidHaydnBetaController.missedCallNotice(eventIdHex: String, video: Boolean, atMs: Long) = BetaMessage(
    eventIdHex = eventIdHex,
    fromMe = false,
    senderName = null,
    text = if (video) "Missed video call" else "Missed audio call",
    createdAtMs = atMs,
    timeLabel = formatTime(atMs),
    isNotice = true,
)

/** The last call that was over on this phone. It is [missed] if it rang until then and nobody declined it. */
internal class CallOver(val callIdHex: String, val missed: Boolean)

/**
 * After a failed save the same offer is read again. Null if this phone didn't ring for the call yet, false if it did and
 * the call was missed, true if it still rings, was answered or was declined.
 */
internal fun AndroidHaydnBetaController.dealtWith(callIdHex: String): Boolean? =
    synchronized(callSm) { if (callSm.state.callIdHex == callIdHex) true else callOver?.takeIf { it.callIdHex == callIdHex }?.let { !it.missed } }

/** [call] if it still rings here. */
internal fun AndroidHaydnBetaController.ifRinging(call: RingingCall): RingingCall? =
    synchronized(callSm) { call.takeIf { callSm.state.callIdHex == it.callIdHex && callSm.state.phase == CallPhase.INCOMING_RINGING } }

/** [next] with the missed call in its chat, once the call that rang is over. */
internal fun AndroidHaydnBetaController.settled(next: PersistedBetaBundle): PersistedBetaBundle = synchronized(callSm) {
    next.withRingingSettled(callSm.state.callIdHex, callOver, ::wasTurnedAway) { it == foregroundThreadConversationId }
}

/** The caller gave up before this phone was unlocked, so it read the call and its end at once and never declined it here. */
private fun AndroidHaydnBetaController.wasTurnedAway(call: RingingCall): Boolean {
    val caller = call.notice.senderAccount ?: bundle.conversationMeta.values.firstOrNull { it.groupIdHex == call.conversationId }?.peerAccountIdHex
    return caller != null && isTurnedAway(caller, call.notice.createdAtMs, call.conversationId)
}

/**
 * A call that rings is saved together with its offer, and answering it deletes it. So one that is still there when
 * nothing rings was missed, also if the app was ended or the phone was locked. Only one that was declined was not.
 */
internal fun PersistedBetaBundle.withRingingSettled(
    current: String, over: CallOver?, turnedAway: (RingingCall) -> Boolean = { false }, isOpen: (String) -> Boolean,
): PersistedBetaBundle {
    val call = ringing?.takeIf { it.callIdHex != current } ?: return this
    val settled = copy(ringing = null)
    val declined = turnedAway(call) || over != null && over.callIdHex == call.callIdHex && !over.missed
    val chat = appState.conversations.firstOrNull { it.id == call.conversationId }
    return if (declined || chat == null || chat.messages.any { it.eventIdHex == call.notice.eventIdHex }) settled
    else settled.withIncomingMessage(call.conversationId, call.notice, isOpen(call.conversationId), alerts = true)
}

/** While the phone is locked nothing can be saved. Then the next sync does it. */
internal fun AndroidHaydnBetaController.settleRinging() {
    val next = settled(bundle)
    if (next !== bundle) runCatching { commitBundle(next) }
}

/** Adds something new from someone else to a chat. Unless the chat is [open], the message counts as unread and its notification is queued. */
internal fun PersistedBetaBundle.withIncomingMessage(
    conversationId: String, message: BetaMessage, open: Boolean, alerts: Boolean = alerts(conversationId),
) = copy(
    unnotifiedIncomingKeys = if (open || !alerts) unnotifiedIncomingKeys
    else (unnotifiedIncomingKeys + "msg|$conversationId|${message.eventIdHex}").distinct(),
    appState = appState.copy(
        conversations = appState.conversations.map { c ->
            if (c.id != conversationId) c
            else if (open) c.copy(messages = c.messages + message)
            else c.copy(
                messages = c.messages + message,
                unreadCount = c.unreadCount + 1,
                unreadIds = c.unreadIds + message.eventIdHex,
            )
        },
    ),
)

/** Ends the current call if [end] is about it, and returns how it stood. An end for any other call changes nothing. */
internal fun AndroidHaydnBetaController.endCallFromPeer(end: EventKind.CallEnd): ActiveCallState? {
    val current = synchronized(callSm) {
        val current = callSm.endOnly(end.callIdHex, end.reason) ?: return null
        callOver = CallOver(current.callIdHex, missed = current.phase == CallPhase.INCOMING_RINGING)
        _activeCall.value = callSm.resetToIdle()
        current
    }
    groupCall.endCall()
    webRtcEngine.endSession(end.callIdHex)
    return current
}
