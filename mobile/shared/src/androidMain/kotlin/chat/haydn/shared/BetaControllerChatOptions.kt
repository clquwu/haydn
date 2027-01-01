package chat.haydn.shared

/**
 * Muting, pinning and marking as unread stay on this phone. Blocking is in the contact list (up to the last 64).
 */
internal fun PersistedBetaBundle.withChat(id: String, change: (BetaConversation) -> BetaConversation) = copy(
    appState = appState.copy(conversations = appState.conversations.map { if (it.id == id) change(it) else it }),
)

/** What was new in it doesn't alert any more either. Missed calls do, and calls still ring. */
internal fun PersistedBetaBundle.withMuted(id: String, muted: Boolean): PersistedBetaBundle {
    val chat = appState.conversations.firstOrNull { it.id == id } ?: return this
    if (chat.muted == muted) return this
    return withChat(id) { it.copy(muted = muted) }.copy(
        unnotifiedIncomingKeys = if (muted) unnotifiedIncomingKeys.filterNot { it.startsWith("msg|$id|") } else unnotifiedIncomingKeys,
    )
}

/** Whether a message in [conversationId] should alert. */
internal fun PersistedBetaBundle.alerts(conversationId: String): Boolean =
    appState.conversations.firstOrNull { it.id == conversationId }?.muted != true

/** Wake channels of muted chats. Each chat and each group has its own, so nobody else has to be told. */
internal fun PersistedBetaBundle.quietWakeChannels(): Set<String> = appState.conversations.filter { it.muted }.mapNotNullTo(HashSet()) { chat ->
    if (chat.isGroup) smallGroups[chat.id]?.shared?.wakeChannel() else ownWakeChannel(chat.id)
}

/** Archives the chat, so nothing of theirs is fetched any more, and turns away what they send as a request. */
internal fun PersistedBetaBundle.withBlocked(id: String): PersistedBetaBundle {
    val chat = requireNotNull(appState.conversations.firstOrNull { it.id == id && !it.isGroup && it.peerAccountIdHex.isNotEmpty() }) { "Chat not found" }
    val account = chat.peerAccountIdHex
    val open = appState.conversations.filter { !it.isGroup && !it.isReadOnlyArchive && it.peerAccountIdHex == account }
    val archived = open.fold(this) { next, one -> next.withArchivedChat(one.id) }
    val requests = archived.appState.pendingRequests.filter { verifiedIntroductions[it.token]?.senderAccount == account }.map { it.token }
    val handles = archived.appState.pendingHandleRequests.filter { it.senderAccount == account }
    val gone = requests.map { "inv|$it" } + handles.map { "hreq|${it.originOperatorUrl}|${it.id}" } + open.map { "msg|${it.id}|" }
    return archived.copy(
        blockedAccounts = archived.blockedAccounts + account,
        unblockedHere = archived.unblockedHere - account,
        unnotifiedIncomingKeys = archived.unnotifiedIncomingKeys.filterNot { key -> gone.any { key == it || it.endsWith('|') && key.startsWith(it) } },
        appState = archived.appState.copy(
            conversations = archived.appState.conversations.map {
                if (it.isGroup || it.peerAccountIdHex != account) it else it.copy(blocked = true, unreadCount = 0, unreadIds = emptyList(), markedUnread = false)
            },
            pendingRequests = archived.appState.pendingRequests.filter { it.token !in requests },
            pendingHandleRequests = archived.appState.pendingHandleRequests - handles.toSet(),
            lastSyncLabel = "Blocked ${chat.title}",
        ),
    )
}

/** The chat stays archived. To write again, one of the two needs a new invite. */
internal fun PersistedBetaBundle.withUnblocked(id: String): PersistedBetaBundle {
    return withUnblockedAccount(appState.conversations.firstOrNull { it.id == id }?.peerAccountIdHex.orEmpty())
}

private const val MOST_ASKERS = 8
private const val MOST_DECLINED = 200

/** Saves the block before telling the server, so a lost reply can’t lose it. */
internal fun PersistedBetaBundle.withBlockedAsker(request: PendingHandleRequest): PersistedBetaBundle = copy(
    blockedAccounts = blockedAccounts + request.senderAccount,
    blockedNames = if (request.senderDisplayName.isNotBlank()) blockedNames + (request.senderAccount to request.senderDisplayName) else blockedNames,
)

/** [request] was declined. Whoever asks again sends the same one, and the server goes on declining it until it hears otherwise. */
internal fun PersistedBetaBundle.withDeclined(request: PendingHandleRequest): PersistedBetaBundle {
    val askers = declinedAskers[request.senderAccount].orEmpty()
    if (request.askedBy in askers) return this
    val next = (declinedAskers - request.senderAccount) + (request.senderAccount to (askers + request.askedBy).takeLast(MOST_ASKERS))
    // The oldest go first, but nobody who is blocked.
    val gone = next.keys.filter { it !in blockedAccounts && it != request.senderAccount }.take((next.size - MOST_DECLINED).coerceAtLeast(0))
    return copy(declinedAskers = next - gone.toSet())
}

/** Each server goes on declining the requests that were declined there, so all of them are told. Of the block itself they never heard. */
internal fun PersistedBetaBundle.withUnblockedAccount(account: String, nowMs: Long = PlatformCrypto.nowEpochMillis()): PersistedBetaBundle {
    if (account !in blockedAccounts) return this
    return copy(
        declinedAskers = declinedAskers - account,
        blockedAccounts = blockedAccounts - account,
        unblockedHere = if (directoryUnchecked.isNotEmpty()) unblockedHere + account else unblockedHere,
        blockedNames = blockedNames - account,
        unblocksToTell = unblocksToTell + declinedAskers[account].orEmpty().associateWith { appState.relayUrls.toSet() },
        askedOwnAccountAtMs = nowMs,
        appState = appState.copy(conversations = appState.conversations.map { if (it.peerAccountIdHex == account && !it.isGroup) it.copy(blocked = false) else it }),
    )
}

internal fun PersistedBetaBundle.blockedPeople(): List<BlockedPerson> = blockedAccounts.map { account ->
    val chat = appState.conversations.lastOrNull { !it.isGroup && it.peerAccountIdHex == account && it.title.isNotBlank() && it.title != NEW_CONTACT }
    BlockedPerson(account, chat?.title ?: blockedNames[account] ?: "Account ${account.take(8)}")
}.sortedBy { it.name.lowercase() }

/** Until each server heard it, or no longer is one of this account's. */
internal suspend fun AndroidHaydnBetaController.tellServersOfUnblocks() {
    for ((account, servers) in bundle.unblocksToTell) {
        val left = servers.filterTo(mutableSetOf()) { server ->
            server in bundle.appState.relayUrls && runCatching {
                relayClient().unblockSender(account, proofSigner("DELETE", "/v1/handles/blocks/$account"), server)
            }.isFailure
        }
        if (left == servers) continue
        val rest = if (left.isEmpty()) bundle.unblocksToTell - account else bundle.unblocksToTell + (account to left)
        commitBundle(bundle.copy(unblocksToTell = rest))
    }
}
