package chat.haydn.shared

import kotlinx.coroutines.launch

/** The newest message of the other person in this chat, if they still have to hear that it was read. */
private fun BetaConversation.unconfirmedRead(): String? =
    if (isGroup || groupOnly || isReadOnlyArchive) null
    else messages.lastOrNull { !it.fromMe && !it.isNotice }?.eventIdHex?.takeIf { it != toldReadUpTo }

/** [chatId] was on the screen. One receipt covers everything up to the newest message. */
internal fun PersistedBetaBundle.withReceiptDue(chatId: String): PersistedBetaBundle =
    if (!appState.readReceiptsEnabled || chatId in chatsToTellRead ||
        appState.conversations.firstOrNull { it.id == chatId }?.unconfirmedRead() == null
    ) this
    else copy(chatsToTellRead = chatsToTellRead + chatId)

/** The other person read my message [upToId] and everything before it. */
internal fun BetaConversation.withReadByPeer(upToId: String, atMs: Long, vararg loaded: List<BetaMessage>): BetaConversation {
    val mine = loaded.firstNotNullOfOrNull { messages -> messages.lastOrNull { it.fromMe && it.eventIdHex == upToId } } ?: return this
    return if (mine.createdAtMs <= readByPeerUpToMs) this else copy(readByPeerUpToMs = mine.createdAtMs, readByPeerAtMs = atMs)
}

/** Turned off: who sends none sees none either. */
internal fun PersistedBetaBundle.withoutReadReceipts() = copy(
    chatsToTellRead = emptySet(),
    appState = appState.copy(conversations = appState.conversations.map { it.copy(readByPeerUpToMs = 0L, readByPeerAtMs = 0L) }),
)

/** Doesn't hold up whoever opens the chat. Without a connection, the next sync does it. */
internal fun AndroidHaydnBetaController.tellReadSoon(chatId: String) {
    controllerScope.launch {
        serializedTx {
            if (chatId in bundle.chatsToTellRead) runCatching {
                ensureConversationAuthorizedForSend(chatId)
                sendReadReceipt(chatId)
            }
        }
    }
}

/** Both accounts have just been checked. Goes out inside the encrypted chat, like a message, but alerts nobody. */
internal suspend fun AndroidHaydnBetaController.sendReadReceipt(chatId: String) {
    val upTo = bundle.appState.conversations.firstOrNull { it.id == chatId }?.unconfirmedRead()
    if (upTo == null || !bundle.appState.readReceiptsEnabled) {
        commitBundle(bundle.copy(chatsToTellRead = bundle.chatsToTellRead - chatId))
        return
    }
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.ReadReceipt(sentId(upTo)),
    )
    enqueueAndTransmitControlEvent(ensureConversationLocallySendable(chatId), event) {
        it.copy(
            chatsToTellRead = it.chatsToTellRead - chatId,
            appState = it.appState.copy(
                conversations = it.appState.conversations.map { chat -> if (chat.id == chatId) chat.copy(toldReadUpTo = upTo) else chat },
            ),
        )
    }
}
