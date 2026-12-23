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

/** [call] rang here and nobody answered. */
internal fun AndroidHaydnBetaController.noteMissedCall(call: ActiveCallState) {
    val notice = missedCallNotice(PlatformCrypto.randomBytes(16).toHexLower(), call.videoEnabled, PlatformCrypto.nowEpochMillis())
    // The phone may have locked while it rang. Nothing can be saved until it is unlocked.
    runCatching { addIncomingMessage(call.conversationId, notice) }.onFailure { unsavedMissedCalls += call.conversationId to notice }
}

/** Adds something new from someone else to a chat, and saves it together with what [alongside] changes. */
internal fun AndroidHaydnBetaController.addIncomingMessage(
    conversationId: String,
    message: BetaMessage,
    alongside: (PersistedBetaBundle) -> PersistedBetaBundle = { it },
) = commitBundle(alongside(bundle.withIncomingMessage(conversationId, message, open = foregroundThreadConversationId == conversationId)))

/** Unless the chat is [open], the message counts as unread and its notification is queued. */
internal fun PersistedBetaBundle.withIncomingMessage(conversationId: String, message: BetaMessage, open: Boolean) = copy(
    unnotifiedIncomingKeys = if (open) unnotifiedIncomingKeys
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
        _activeCall.value = callSm.resetToIdle()
        current
    }
    groupCall.endCall()
    webRtcEngine.endSession(end.callIdHex)
    return current
}
