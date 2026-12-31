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

/** A server says when somebody uses an invite. One that hides it is still asked this often. */
private const val INVITE_LOOK_MS = 15 * 60_000L

/** [askedAtMs]: when each invite was last asked about with nothing left to do. */
internal fun PersistedBetaBundle.invitesToAskAbout(all: Boolean, askedAtMs: Map<String, Long>, nowMs: Long): List<PublishedInviteOfferMeta> {
    val shown = appState.pendingRequests.mapTo(HashSet()) { it.token }
    return publishedInviteOffers.values.filter { offer ->
        val asked = askedAtMs[offer.token]
        offer.originOperatorUrl.isNotEmpty() && (all || asked == null || nowMs - asked !in 0 until INVITE_LOOK_MS ||
            // Its sender was unblocked, or accepting it failed.
            offer.token in verifiedIntroductions && offer.token !in shown)
    }
}

/** No answer, or a request that couldn't be opened or shown: the next round asks again. */
internal fun MutableMap<String, Long>.heardOf(answers: Map<String, List<PendingInviteRequest>?>, shown: Set<String>, nowMs: Long) {
    for ((token, requests) in answers) if (requests != null && requests.all { it.token in shown }) put(token, nowMs) else remove(token)
}

/** Whether to look for the answer, although no server said that there is one. */
internal fun PendingOutgoingInvite.isTimeToAsk(askedAtMs: Long?, nowMs: Long): Boolean =
    askedAtMs == null || nowMs - askedAtMs !in 0 until SyncPollingPolicy.answerPauseMs(nowMs - requestedAtMs)

/** A server that doesn't answer now hears of it later. Until then it may still take a request, but nobody would see that here. */
internal suspend fun AndroidHaydnBetaController.takeBackInviteLocked(token: String) {
    val next = bundle.withInviteTakenBack(token, PlatformCrypto.nowEpochMillis())
    if (next === bundle) throw NotDoneException("Somebody has already used this invite. Look under Requests.")
    commitBundle(next)
    finishDeletedChats()
}
