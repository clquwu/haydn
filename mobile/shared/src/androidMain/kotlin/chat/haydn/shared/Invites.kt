package chat.haydn.shared

/** Also how long the SDK's own offer lasts, and the most that servers accept. */
internal const val INVITE_LIFE_MS = 7L * 24 * 3_600_000

/** Without those that somebody already answered, which are in the list of requests, and those for old chats, which nobody made by hand. The newest comes first. */
internal fun PersistedBetaBundle.openInvites(): List<OpenInvite> = publishedInviteOffers.values
    // Nobody has the link of one that never got to a server.
    .filter { it.originOperatorUrl.isNotEmpty() && it.again.isEmpty() && it.token !in verifiedIntroductions && "invite:${it.token}" !in pendingOwnerDecisions }
    .map { OpenInvite(it.token, madeAtMs = it.expiresAtMs - INVITE_LIFE_MS, endsAtMs = it.expiresAtMs) }
    .sortedByDescending { it.madeAtMs }

/** This phone doesn't know the invite any more. Servers delete its account, and the invite goes with it. */
internal fun PersistedBetaBundle.withInviteTakenBack(token: String, nowMs: Long): PersistedBetaBundle {
    if (openInvites().none { it.token == token }) return this
    val offer = publishedInviteOffers.getValue(token)
    val servers = (offer.me.on + offer.originOperatorUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    return copy(
        publishedInviteOffers = publishedInviteOffers - token,
        accountsToDelete = accountsToDelete + AccountToDelete(offer.me, servers.associateWith { nowMs }),
        appState = appState.withoutInvite(token),
    )
}

/** A server that doesn't answer now hears of it later. Until then it may still take a request, but nobody would see that here. */
internal suspend fun AndroidHaydnBetaController.takeBackInviteLocked(token: String) {
    val next = bundle.withInviteTakenBack(token, PlatformCrypto.nowEpochMillis())
    if (next === bundle) throw NotDoneException("Somebody has already used this invite. Look under Requests.")
    commitBundle(next)
    finishDeletedChats()
}
