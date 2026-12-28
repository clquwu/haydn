package chat.haydn.shared

/**
 * Muting, pinning, marking as unread and blocking. All of it stays on this phone, with one exception: a locked phone can't
 * tell which group a message is for. So the phones of the other members are told, inside the encrypted chat with each of
 * them, for which groups they shouldn't wake this one.
 */
internal fun PersistedBetaBundle.withChat(id: String, change: (BetaConversation) -> BetaConversation) = copy(
    appState = appState.copy(conversations = appState.conversations.map { if (it.id == id) change(it) else it }),
)

/** What was new in it doesn't alert any more either. Missed calls do, and calls still ring. */
internal fun PersistedBetaBundle.withMuted(id: String, muted: Boolean): PersistedBetaBundle {
    val chat = appState.conversations.firstOrNull { it.id == id } ?: return this
    if (chat.muted == muted) return this
    val members = smallGroups[id]?.memberAccountIds.orEmpty() - appState.meAccountIdHex
    val told = appState.conversations.filter { !it.isGroup && it.peerAccountIdHex in members && it.id in conversationMeta }.map { it.id }
    return withChat(id) { it.copy(muted = muted) }.copy(
        chatsToTellMuted = chatsToTellMuted + told,
        unnotifiedIncomingKeys = if (muted) unnotifiedIncomingKeys.filterNot { it.startsWith("msg|$id|") } else unnotifiedIncomingKeys,
    )
}

/** The groups shared with [account] that shouldn't wake this phone. */
internal fun PersistedBetaBundle.mutedGroupsWith(account: String): List<String> = appState.conversations
    .filter { it.isGroup && it.muted && account in smallGroups[it.id]?.memberAccountIds.orEmpty() }
    .map { it.id }.sorted().take(EventKind.MutedGroups.MOST)

/** Whether a message in [conversationId] should alert. */
internal fun PersistedBetaBundle.alerts(conversationId: String): Boolean =
    appState.conversations.firstOrNull { it.id == conversationId }?.muted != true

/**
 * Wake channels that only stand for muted chats. In a chat between two people nobody has to be told: this phone knows by
 * itself. But messages of a group come the same way, so one that isn't muted keeps the channel awake.
 */
internal fun PersistedBetaBundle.quietWakeChannels(): Set<String> {
    val loudMembers = appState.conversations.filter { it.isGroup && !it.muted && !it.isReadOnlyArchive }
        .flatMapTo(HashSet()) { smallGroups[it.id]?.memberAccountIds.orEmpty() }
    return appState.conversations
        .filter { !it.isGroup && (it.muted || it.groupOnly) && it.peerAccountIdHex !in loudMembers }
        .mapTo(HashSet()) { wakeChannel(it.id, appState.meAccountIdHex) }
}

internal suspend fun AndroidHaydnBetaController.sendMutedGroups(meta: ConversationCryptoMeta) {
    ensureConversationAuthorizedForSend(meta.groupIdHex)
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.MutedGroups(bundle.mutedGroupsWith(meta.peerAccountIdHex)),
    )
    // After a crash in between it goes out twice, which changes nothing.
    enqueueAndTransmitControlEvent(meta, event, alongside = { it.copy(chatsToTellMuted = it.chatsToTellMuted - meta.groupIdHex) })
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
        unblocksToTell = archived.unblocksToTell - account,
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

/** Each server keeps blocks of its own, so all of them are told. */
internal fun PersistedBetaBundle.withUnblockedAccount(account: String): PersistedBetaBundle {
    if (account !in blockedAccounts) return this
    return copy(
        blockedAccounts = blockedAccounts - account,
        blockedNames = blockedNames - account,
        unblocksToTell = unblocksToTell + (account to appState.relayUrls.toSet()),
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
