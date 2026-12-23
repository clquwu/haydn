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

/** Adds something new from someone else to a chat, counts it as unread and queues its notification. */
internal fun AndroidHaydnBetaController.addIncomingMessage(conversationId: String, message: BetaMessage) {
    val open = foregroundThreadConversationId == conversationId
    commitBundle(
        bundle.copy(
            unnotifiedIncomingKeys = if (open) bundle.unnotifiedIncomingKeys
            else (bundle.unnotifiedIncomingKeys + "msg|$conversationId|${message.eventIdHex}").distinct(),
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.map { c ->
                    if (c.id != conversationId) c
                    else if (open) c.copy(messages = c.messages + message)
                    else c.copy(
                        messages = c.messages + message,
                        unreadCount = c.unreadCount + 1,
                        unreadIds = c.unreadIds + message.eventIdHex,
                    )
                },
            ),
        ),
    )
}

/** Ends the current call if [end] is about it, and returns how it stood. An end for any other call changes nothing. */
internal fun AndroidHaydnBetaController.endCallFromPeer(end: EventKind.CallEnd): ActiveCallState? {
    val current = synchronized(callSm) {
        val current = callSm.state.takeIf { it.callIdHex == end.callIdHex && it.phase != CallPhase.IDLE } ?: return null
        callSm.endCall(end.reason)
        _activeCall.value = callSm.resetToIdle()
        current
    }
    groupCall.endCall()
    webRtcEngine.endSession()
    return current
}
