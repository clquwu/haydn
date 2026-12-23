package chat.haydn.shared

import android.os.SystemClock

/*
 * A chat stays on the server its invite came from. When that isn't one of the user's own servers, it is a chat server:
 * it only gets requests for its chats, and never usernames, backups, new invites or requests that need every own server.
 */

private const val CHAT_SERVER_RETRY_MS = 60_000L

private fun clean(url: String) = url.trim().trimEnd('/')

/** Servers of chats, requests and group invites that aren't in the user's own list. */
internal fun PersistedBetaBundle.chatServers(includeArchived: Boolean = true): Set<String> =
    if (includeArchived) allChatServers else findChatServers(includeArchived = false)

internal fun PersistedBetaBundle.findChatServers(includeArchived: Boolean): Set<String> {
    val own = appState.relayUrls.map(::clean).toSet()
    val archived = if (includeArchived) emptySet() else appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    val used = conversationMeta.filterKeys { it !in archived }.values.flatMap { listOf(it.originOperatorUrl, it.secondOperatorUrl) + it.mirrorsToStop } +
        pendingOutgoingInvites.values.map { it.originOperatorUrl } +
        heldInviteRequests.values.mapNotNull { it.strictOriginUrl } +
        pendingOutgoingHandles.values.map { it.originOperatorUrl } +
        publishedInviteOffers.values.map { it.originOperatorUrl } +
        verifiedIntroductions.values.map { it.originOperatorUrl } +
        pendingOwnerDecisions.values.map { it.originOperatorUrl } +
        pendingGroupRegistrations.values.map { it.originOperatorUrl }
    return used.map(::clean).filter { it.isNotEmpty() && it !in own }.toSet()
}

/** The saved and [learned] server identities. A server that is no longer used is forgotten when the app restarts. */
internal fun PersistedBetaBundle.identitiesInUse(learned: Map<String, String>): Map<String, String> {
    val used = (appState.relayUrls + chatServers()).map(OhttpRoutingPolicy::normalizeOrigin).toSet()
    return (learned + serverIdentities).filterKeys { it in used }
}

/** For everything about one chat or request on [server]. */
internal fun AndroidHaydnBetaController.relayClientForChat(server: String?): HttpRelayClient = relayClientOn(setOfNotNull(server))

/** For checking the user's own account. When none of their servers answers, the servers of their chats have its record too. */
internal fun AndroidHaydnBetaController.relayClientForOwnRecord(): HttpRelayClient {
    val own = relayClient()
    val others = bundle.chatServers(includeArchived = false)
    val allDown = others.isNotEmpty() && own.operatorUrls.all { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }
    return if (allDown) relayClientFor(others.toList(), through = own.operatorUrls) else own
}

/** For checking someone's account. Servers they don't use have no record of them, and shouldn't learn that we know them. */
internal fun AndroidHaydnBetaController.relayClientForPeer(accountIdHex: String): HttpRelayClient {
    val archived = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    val (old, active) = bundle.conversationMeta.entries.filter { it.value.peerAccountIdHex == accountIdHex }.partition { it.key in archived }
    val now = System.currentTimeMillis()
    val chats = active.ifEmpty { old }.map { (_, chat) ->
        chat.secondOperatorUrl.takeIf { it.isNotEmpty() && serverOutages.skip(OhttpRoutingPolicy.normalizeOrigin(chat.originOperatorUrl), now) }
            ?: chat.originOperatorUrl
    }
    return relayClientOn(
        chats.ifEmpty {
            bundle.pendingOutgoingInvites.values.filter { it.creatorAccount == accountIdHex }.map { it.originOperatorUrl } +
                bundle.verifiedIntroductions.values.filter { it.senderAccount == accountIdHex }.map { it.originOperatorUrl }
        },
    )
}

private fun AndroidHaydnBetaController.relayClientOn(servers: Collection<String>): HttpRelayClient {
    val own = bundle.appState.relayUrls
    val ownClean = own.map(::clean).toSet()
    val (mine, others) = servers.map(::clean).filter { it.isNotEmpty() }.distinct().partition { it in ownClean }
    if (others.isEmpty()) return relayClient()
    // Only the user's own servers pass requests on, so a chat server never sees traffic for another one.
    return relayClientFor(if (mine.isEmpty()) others else own + others, through = own)
}

/**
 * The servers each account in [conversationId] can fetch a file from. Two members of a group who are still being connected
 * will meet on the server of the chat with the group's owner.
 */
internal fun PersistedBetaBundle.mediaRecipients(conversationId: String): Map<String, Set<String>> {
    fun servers(chat: ConversationCryptoMeta) =
        listOf(chat.originOperatorUrl, chat.secondOperatorUrl).map(::clean).filter { it.isNotEmpty() }.toSet()
    val group = smallGroups[conversationId]
        ?: return conversationMeta[conversationId]?.let { mapOf(it.peerAccountIdHex to servers(it)) }.orEmpty()
    val people = (group.memberAccountIds - appState.meAccountIdHex).associateWith { account ->
        appState.conversations.filter { !it.isGroup && it.peerAccountIdHex == account }
    }
    val owner = people[group.ownerAccountIdHex].orEmpty().firstNotNullOfOrNull { conversationMeta[it.id] }?.let(::servers)
    return people.mapValues { (_, chats) ->
        if (chats.isEmpty()) owner
        // An archived or paused chat gets no messages, so there is no file to fetch either.
        else chats.filter { !it.isReadOnlyArchive }.mapNotNull { conversationMeta[it.id] }.firstOrNull { !it.egressFenced }?.let(::servers)
    }.mapNotNull { (account, servers) -> servers?.let { account to it } }.toMap()
}

internal fun PersistedBetaBundle.mediaServers(conversationId: String): List<String> = mediaRecipients(conversationId).values.flatten().distinct()

/** Puts the user's own account record on [server], which refuses requests from accounts it doesn't know. */
internal suspend fun AndroidHaydnBetaController.shareAccountWithChatServer(server: String) {
    val target = clean(server)
    val own = bundle.appState.relayUrls
    if (target.isEmpty() || own.any { clean(it) == target }) return
    val me = bundle.appState.meAccountIdHex
    val statement = requireNotNull(bundle.myLatestStatementJson) { "Missing own statement" }
    val current = "$me|${PlatformCrypto.sha256(statement.toByteArray(Charsets.UTF_8)).toHexLower()}"
    if (sharedAccountRecords[target] == current) return
    backfillAccountHistoryToOperators(
        accountIdHex = me,
        targetUrls = listOf(target),
        donorUrls = own,
        extraKnownStatements = listOf(statement),
        requireAllDestinations = true,
        through = own,
    )
    sharedAccountRecords[target] = current
}

/**
 * Tells every chat server about a changed account, for example after a browser was removed. True if all of them know.
 * A server that doesn't answer is left alone for a minute, unless [now] is set, so it can't hold up the other chats.
 */
internal suspend fun AndroidHaydnBetaController.updateChatServers(now: Boolean = false): Boolean =
    bundle.chatServers(includeArchived = false).map { server ->
        val retryAt = chatServerRetryAtMs[server]
        if (!now && retryAt != null && SystemClock.elapsedRealtime() < retryAt) return@map false
        runCatching { shareAccountWithChatServer(server) }
            .onSuccess { chatServerRetryAtMs.remove(server) }
            .onFailure { chatServerRetryAtMs[server] = SystemClock.elapsedRealtime() + CHAT_SERVER_RETRY_MS }
            .isSuccess
    }.all { it }

/** Every server that has a record of this account. */
internal fun PersistedBetaBundle.serversWithOwnRecord(): List<String> =
    (appState.relayUrls.map(::clean) + chatServers(includeArchived = false)).distinct()

/** Asks the servers that didn't answer when a device was removed. A sync gives them the new record. */
internal suspend fun AndroidHaydnBetaController.checkRemovalEverywhere() {
    val waiting = bundle.appState.removalNotConfirmedBy
    if (waiting.isEmpty()) return
    val me = bundle.appState.meAccountIdHex
    val latest = verifyStatementJsonAndMeta(me, bundle.myLatestStatementJson ?: return, previousJson = null)
    val used = bundle.serversWithOwnRecord()
    val left = waiting.filter { server ->
        val known = if (server !in used) return@filter false
        else relayClientFor(listOf(server), through = bundle.appState.relayUrls).fetchLatestAccountStatementChecked(me, statementVerifier())
        (known as? StatementFetchResult.Found)?.let { it.revision < latest.revision } ?: true
    }
    if (left != waiting) commitBundle(bundle.copy(appState = bundle.appState.copy(removalNotConfirmedBy = left)))
}

/**
 * A server that was restored from a backup can miss the user's last changes, or a new account altogether. It then
 * refuses the account until it has the newest record, which this phone still holds.
 */
internal suspend fun AndroidHaydnBetaController.sendOwnRecordAgain() {
    val me = bundle.appState.meAccountIdHex
    val latest = bundle.myLatestStatementJson ?: return
    val older = relayClient().fetchAccountStatementsFromChecked(me, 1L, statementVerifier(), requireAllOperators = false)
        .getOrElse { emptyList() }
    val records = (older + latest).associateBy { verifyStatementJsonAndMeta(me, it, previousJson = null).revision }.toSortedMap()
    val own = bundle.appState.relayUrls
    for (server in own) {
        val relay = relayClientFor(listOf(server), through = own)
        val known = runCatching { relay.fetchLatestAccountStatementChecked(me, statementVerifier(), requireAllOperators = false) }
            .getOrNull() as? StatementFetchResult.Found
        // It takes the ones that follow what it has, and refuses the others.
        records.tailMap((known?.revision ?: 0L) + 1L).values.forEach { record ->
            runCatching { relay.publishAccountStatement(me, record, requireAllOperators = true) }
        }
    }
}

/** Whoever took a name on one of the user's servers must not get what is meant for somebody else on another. */
internal fun oneAccount(handle: String, found: List<ExactHandleLookup>): ExactHandleLookup {
    val people = found.distinctBy { it.accountId.lowercase() }
    if (people.size == 1) return found.first()
    val choices = people.map { "@$handle@" + it.originOperatorUrl.substringAfter("://").trimEnd('/') }
    throw NotDoneException("Your servers know different people as @$handle. Ask which one is right, then enter ${choices.dropLast(1).joinToString(", ")} or ${choices.last()}.")
}

/** The address of the server in `@name@host`. The user has to agree to one they don't use yet. */
internal fun AndroidHaydnBetaController.otherServerOf(host: String, allowServer: String?): String {
    val server = clean(
        requireNotNull(
            testBuild.takeIf { it }?.let { canonicalizeOperatorOriginUrl("http://$host", allowLanHttp = true) }
                ?: canonicalizeOperatorOriginUrl("https://$host"),
        ) { "Invalid username format" },
    )
    val known = bundle.appState.relayUrls.map(::clean) + bundle.chatServers()
    // Contacting it shows it who is asking, so the user decides first.
    if (server !in known && server != allowServer) throw OtherServerException(server)
    return server
}
