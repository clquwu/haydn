package chat.haydn.shared

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* Which chats go over Quilibrium, see `Quilibrium.kt`, and when their nodes are read. */

/** How long an open app leaves a chat alone that nobody woke it for. */
private const val READ_ALL_AFTER_MS = 120_000L
/** The same while a server can't say what came in. */
private const val READ_ALL_WITHOUT_NEWS_MS = 15_000L
private const val CLEAN_UP_AFTER_MS = 6 * 3_600_000L
private const val COPIES = 2
private const val TRY_ROUTE_AGAIN_MS = 10 * 60_000L

/** What is remembered between two rounds. Only touched inside `serializedTx`. */
internal class QuilibriumMemory {
    /** By chat, how much came in that it didn't read yet. The delivery store keeps it too, for when the app is closed. */
    val news = mutableMapOf<String, Long>()
    /** By wake channel, the chat that it is for. */
    var channels = emptyMap<String, String>()
    var readAllAtMs = 0L
    var cleanedUpAtMs = 0L
    /** Chats that may have something on this phone. */
    var reading = emptySet<String>()
    var networkReturns = 0
    /** Chats that just stopped. The next round brings what waits on the nodes to the servers, and doesn't wait for news. */
    val stopped = mutableSetOf<String>()
    val routeRetryAtMs = mutableMapOf<String, Long>()
    /** By chat, the revision of its saved route that the delivery store has too. */
    val routes = mutableMapOf<String, Long>()
}

/** Set by a test, `address id operator` in each line. The signed list of servers will name nodes once Haydn may use the public network. */
private fun AndroidHaydnBetaController.knownNodes(): List<KnownNode> {
    if (!testBuild) return emptyList()
    val lines = runCatching { File(appContext.filesDir, "quilibrium-nodes").readLines() }.getOrDefault(emptyList())
    return lines.map { it.trim().split(Regex("\\s+")) }.filter { it.size in 2..3 }.map { KnownNode(QuilibriumNode(it[0], it[1]), it.getOrElse(2) { "" }) }
}

internal fun AndroidHaydnBetaController.quilibriumNodes(): List<QuilibriumNode> = knownNodes().map { it.node }

private fun AndroidHaydnBetaController.wantsQuilibrium() = bundle.appState.messagesOverQuilibrium && quilibriumNodes().isNotEmpty()

internal fun ConversationCryptoMeta.isOnQuilibrium() = quilibrium.sends(isOwner)

internal fun ConversationCryptoMeta.readsQuilibrium() = quilibrium.reads(PlatformCrypto.nowEpochMillis())

/** This phone still has to say something about it. */
internal fun AndroidHaydnBetaController.quilibriumNeedsWork(meta: ConversationCryptoMeta): Boolean {
    if (!meta.enrollmentComplete || (meta.isOwner && !meta.joinerFinalizedAcked)) return false
    if (!meta.quilibrium.said && !bundle.appState.messagesOverQuilibrium) return false
    if (PlatformCrypto.nowEpochMillis() < (quilibriumMemory.routeRetryAtMs[meta.groupIdHex] ?: 0L)) return false
    val known = quilibriumNodes().toSet()
    val wants = bundle.appState.messagesOverQuilibrium && known.isNotEmpty()
    return meta.quilibrium.needsRoute(meta.isOwner, wants, knownNodes()) || meta.quilibrium.nextWord(meta.isOwner, wants) { it in known } != null
}

/** Says what the other phone has to know. If that fails, the chat stays as it is. */
internal suspend fun AndroidHaydnBetaController.settleQuilibrium(group: String) {
    try {
        val meta = bundle.conversationMeta[group] ?: return
        val wants = wantsQuilibrium()
        val use = if (meta.quilibrium.needsRoute(meta.isOwner, wants, knownNodes())) meta.quilibrium.copy(route = newRoute(meta)) else meta.quilibrium
        val known = quilibriumNodes().toSet()
        val word = use.nextWord(meta.isOwner, wants) { it in known } ?: return
        // Before the other phone hears that this one can read there.
        if (word.has > 0) {
            quilibriumMemory.routes.remove(group)
            quilibrium.setChat(group, use.route!!, meta.isOwner)
        }
        val now = PlatformCrypto.nowEpochMillis()
        val servers = listOf(meta.originOperatorUrl, meta.secondOperatorUrl).filter { it.isNotEmpty() }
        // Older apps only read the servers in this, which are the ones they know.
        val revision = maxOf(meta.serversRevision, 1L)
        val event = HaydnEvent(
            eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = now,
            kind = EventKind.ChatServers(servers, revision, word),
        )
        enqueueAndTransmitControlEvent(meta, event, now = false) {
            val latest = it.conversationMeta.getValue(group)
            val told = latest.copy(quilibrium = use.afterSaying(word, now), serversRevision = if (latest.isOwner) revision else latest.serversRevision)
            it.copy(conversationMeta = it.conversationMeta + (group to told))
        }
        quilibriumMemory.routeRetryAtMs.remove(group)
        if (!word.on) quilibriumMemory.stopped += group
        if (testBuild) android.util.Log.i("HaydnQuilibrium", if (word.on) "told: on" else "told: off")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (testBuild) android.util.Log.w("HaydnQuilibrium", "a chat stays on its servers for now: ${e.javaClass.simpleName}: ${e.message}")
        quilibriumMemory.routeRetryAtMs[group] = PlatformCrypto.nowEpochMillis() + TRY_ROUTE_AGAIN_MS
    }
}

/**
 * Makes the delivery store use the route that is saved here. It can be ahead, when a new one could not be saved, and would
 * then send where the other phone doesn't look. False if that doesn't work now.
 */
private fun AndroidHaydnBetaController.usesSavedRoute(meta: ConversationCryptoMeta): Boolean {
    val route = meta.quilibrium.route ?: return false
    // This phone hasn't said yet that it can use the new one, so it goes on with the one before.
    if (meta.quilibrium.saidHas != route.revision || quilibriumMemory.routes[meta.groupIdHex] == route.revision) return true
    return runCatching { quilibrium.setChat(meta.groupIdHex, route, meta.isOwner) }
        .onSuccess { quilibriumMemory.routes[meta.groupIdHex] = route.revision }.isSuccess
}

private suspend fun AndroidHaydnBetaController.newRoute(meta: ConversationCryptoMeta): QuilibriumRoute {
    val nodes = nodesForChat(knownNodes()) { PlatformCrypto.sha256("${meta.groupIdHex}|${it.node.address}".toByteArray()).toHexLower() }
    return QuilibriumRoute(
        revision = (meta.quilibrium.route?.revision ?: 0L) + 1,
        config = withChatOwner(meta) { deliverySetup(it) }.toHexLower(),
        // The same inboxes on other nodes, so whatever is sent again there is still known.
        secret = meta.quilibrium.route?.secret ?: PlatformCrypto.randomBytes(32).toHexLower(),
        nodes = nodes,
        copies = minOf(COPIES, nodes.size),
    ).also { require(it.isValid) { "This chat can't go over Quilibrium" } }
}

/** What a chat's owner said, or what the other phone answered. */
internal fun ConversationCryptoMeta.withQuilibriumFrom(event: EventKind.ChatServers, nowMs: Long): ConversationCryptoMeta =
    event.quilibrium?.let { copy(quilibrium = quilibrium.afterHearing(it, isOwner, nowMs)) } ?: this

/** After what was said in [now] is saved. */
internal fun AndroidHaydnBetaController.noteQuilibriumWord(before: ConversationCryptoMeta, now: ConversationCryptoMeta) {
    if (before.quilibrium.otherSaid == now.quilibrium.otherSaid) return
    if (!now.quilibrium.otherSaid) quilibriumMemory.stopped += now.groupIdHex
    if (testBuild) android.util.Log.i("HaydnQuilibrium", if (now.quilibrium.otherSaid) "heard: on" else "heard: off")
}

/** The names that an open phone asks its server about, by chat. A chat over Quilibrium only leaves a wake-up there. */
internal fun AndroidHaydnBetaController.quilibriumChannels(chats: List<ConversationCryptoMeta>): Map<String, String> =
    chats.filter { it.readsQuilibrium() }.associate { wakeChannel(it.groupIdHex, bundle.appState.meAccountIdHex) to it.groupIdHex }

/** Something is on the nodes, or came in and wasn't read yet. */
internal fun AndroidHaydnBetaController.quilibriumHasNews(group: String, news: News): Boolean {
    if (bundle.conversationMeta[group]?.readsQuilibrium() != true) return false
    if (group in quilibriumMemory.news) return true
    val channel = wakeChannel(group, bundle.appState.meAccountIdHex)
    return news.chats[channel]?.let { changeMemory.watch.hasNews(channel, it) } == true
}

/** Reads for the chats that are due, and sends what waits. Reading isn't in a turn of the account, so nothing waits for the nodes. */
internal suspend fun AndroidHaydnBetaController.syncQuilibrium(news: News?) {
    class Due(val chats: List<String>, val cleanUp: Boolean)

    val due = serializedTx {
        val app = bundle.appState
        if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || stateStore.needsReload) return@serializedTx null
        val archived = app.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
        val reading = bundle.conversationMeta.values.filter { it.readsQuilibrium() && it.groupIdHex !in archived }.map { it.groupIdHex }
        val now = PlatformCrypto.nowEpochMillis()
        val memory = quilibriumMemory
        // Only once, because nodes that don't answer would keep the phone busy. After that it is tried when the chat is read.
        val stopped = memory.stopped.toSet()
        memory.stopped.clear()
        // Also when the last chat was deleted, so that nothing of it stays.
        val cleanUp = now - memory.cleanedUpAtMs !in 0 until CLEAN_UP_AFTER_MS || !reading.containsAll(memory.reading)
        if (cleanUp) {
            runCatching { quilibrium.forgetAllBut(reading.toSet()) }.onSuccess {
                memory.cleanedUpAtMs = now
                memory.reading = reading.toSet()
            }
        } else memory.reading += reading
        if (reading.isEmpty()) return@serializedTx null
        val returned = NetworkWatch.returns.value != memory.networkReturns
        memory.networkReturns = NetworkWatch.returns.value
        if (returned) quilibrium.networkChanged()
        val readAllAfterMs = if (news != null && news.silent.isEmpty()) READ_ALL_AFTER_MS else READ_ALL_WITHOUT_NEWS_MS
        val all = returned || now - memory.readAllAtMs !in 0 until readAllAfterMs
        if (all) memory.readAllAtMs = now
        val chats = reading.filter { !isConversationFenced(it) && (all || it == foregroundThreadConversationId || it in stopped || (news != null && quilibriumHasNews(it, news))) }
            .filter { usesSavedRoute(bundle.conversationMeta.getValue(it)) }
        Due(chats, cleanUp).takeIf { chats.isNotEmpty() }
    } ?: return
    val round = try {
        withContext(Dispatchers.IO) {
            if (due.cleanUp) quilibrium.cleanUp()
            quilibrium.receive(due.chats)
        }
    } catch (e: IOException) {
        if (testBuild) android.util.Log.w("HaydnQuilibrium", "nothing was read: ${e.message}")
        return
    }
    serializedTx {
        quilibriumMemory.news += round.news
        if (testBuild && round != QuilibriumRound()) android.util.Log.i("HaydnQuilibrium", "new in ${round.news.size}, unread ${round.unread.size}, to send ${round.toSend.size}")
        for (group in due.chats) {
            val channel = wakeChannel(group, bundle.appState.meAccountIdHex)
            news?.chats?.get(channel)?.let { changeMemory.watch.looked(channel, it, finished = group !in round.unread) }
        }
    }
    // It may have been written long ago, so a device that was removed since must not get it.
    for (group in round.toSend + round.unconfirmed) serializedTx {
        val meta = bundle.conversationMeta[group] ?: return@serializedTx
        val stops = !meta.isOnQuilibrium() && group in round.unconfirmed
        if (!stops && group !in round.toSend) return@serializedTx
        if (isConversationFenced(group) || !areAccountsChecked(meta) || isConversationFenced(group)) return@serializedTx
        val now = bundle.conversationMeta[group] ?: meta
        // Until a server took it, each round tries again. Then the other phone gets it however long it is away.
        if (stops) runCatching { withContext(Dispatchers.IO) { quilibrium.handOver(group, overServers(now)) } }
            .onSuccess { if (testBuild) android.util.Log.i("HaydnQuilibrium", "handed over") }
        if (now.isOnQuilibrium() && group in round.toSend) runCatching { sendOverQuilibrium(now) }
    }
}

private fun AndroidHaydnBetaController.overServers(meta: ConversationCryptoMeta): (ByteArray) -> Unit {
    val relay = relayClient()
    return { request ->
        if (isConversationFenced(meta.groupIdHex)) throw IOException("This chat is paused")
        relay.exchangeDeliveryBlocking(request, meta.originOperatorUrl.ifEmpty { null }, meta.secondOperatorUrl.ifEmpty { null })
    }
}

/** Brings what the endpoint of [meta] just sent to the nodes, or to the chat's servers if no node takes it. */
internal suspend fun AndroidHaydnBetaController.sendOverQuilibrium(meta: ConversationCryptoMeta): Boolean {
    if (!usesSavedRoute(meta)) return false
    val server = overServers(meta)
    return withContext(Dispatchers.IO) {
        var byServer = 0
        quilibrium.send(meta.groupIdHex) { request ->
            server(request)
            byServer++
        }.also { if (testBuild) android.util.Log.i("HaydnQuilibrium", if (!it) "not sent" else if (byServer == 0) "sent to nodes" else "sent by server") }
    }
}

/** Only the owner's servers have what was sent before the chat moved, or while no node took it. */
internal fun AndroidHaydnBetaController.serverMayHaveMore(meta: ConversationCryptoMeta): Boolean =
    changeMemory.last?.chats?.get(meta.groupIdHex)?.let { changeMemory.watch.hasNews(meta.groupIdHex, it) } ?: true

private const val PUT: Byte = 1
private const val REGISTER: Byte = 0

/** What this phone writes only goes there once both phones read it. */
internal fun ConversationCryptoMeta.usesQuilibriumFor(request: ByteArray): Boolean =
    if (request.getOrNull(4) == PUT || request.isRegistration()) isOnQuilibrium() else readsQuilibrium()

/** Who may write in the chat. The server has to know it for every message that it takes. */
internal fun ByteArray.isRegistration(): Boolean = getOrNull(4) == REGISTER

/**
 * Only Haydn's servers can say that somebody removed a device. While all of them are down, a chat over Quilibrium goes on
 * for this long after they last said that nobody did. After that it waits, like any other chat.
 */
private const val GO_ON_WITHOUT_SERVERS_MS = 24L * 3_600_000L
/** Saved this often, so it is still known after a restart. */
private const val SAVE_CHECKS_AFTER_MS = 30 * 60_000L

/** Whether both accounts of a chat were checked just now, or may count as checked. */
internal suspend fun AndroidHaydnBetaController.areAccountsChecked(meta: ConversationCryptoMeta): Boolean {
    val now = PlatformCrypto.nowEpochMillis()
    // Asking them again for each message would only make it wait.
    if (goesOnWithoutServers(meta) { serverOutages.isSilentNow(it, now) }) return true
    return runCatching {
        refreshOwnStatementsStrict()
        refreshPeerStatementsStrict(meta.peerAccountIdHex)
    }.onSuccess { noteAccountsChecked(meta) }.isSuccess || goesOnWithoutServers(meta)
}

/** Both answers have to be from just now. */
internal fun AndroidHaydnBetaController.noteAccountsChecked(meta: ConversationCryptoMeta) {
    if (!meta.isOnQuilibrium()) return
    val now = PlatformCrypto.nowEpochMillis()
    if (now - (bundle.accountsCheckedAtMs[meta.groupIdHex] ?: 0L) in 0 until SAVE_CHECKS_AFTER_MS) return
    val chats = bundle.accountsCheckedAtMs.filterKeys { it in bundle.conversationMeta }
    commitBundle(bundle.copy(accountsCheckedAtMs = chats + (meta.groupIdHex to now)))
}

internal fun AndroidHaydnBetaController.goesOnWithoutServers(
    meta: ConversationCryptoMeta, isSilent: (String) -> Boolean = serverOutages::isSilent,
): Boolean {
    val checkedAt = bundle.accountsCheckedAtMs[meta.groupIdHex] ?: return false
    return meta.enrollmentComplete && meta.isOnQuilibrium() && !isConversationFenced(meta.groupIdHex) &&
        PlatformCrypto.nowEpochMillis() - checkedAt in 0 until GO_ON_WITHOUT_SERVERS_MS &&
        // One that answers, whatever it says, has to be heard.
        (bundle.appState.relayUrls + meta.originOperatorUrl + meta.secondOperatorUrl).filter { it.isNotBlank() }
            .all { isSilent(OhttpRoutingPolicy.normalizeOrigin(it)) }
}

/** The chats that go on while no server answers. */
internal fun AndroidHaydnBetaController.chatsWithoutServers(): List<String> =
    bundle.conversationMeta.values.filter { goesOnWithoutServers(it) }.map { it.groupIdHex }

/** Not needed for messages, so a chat over Quilibrium doesn't wait for it while its server doesn't answer. */
internal suspend fun AndroidHaydnBetaController.ownerSessionFor(meta: ConversationCryptoMeta): Pair<String, String>? {
    val silent = serverOutages.isSilentNow(OhttpRoutingPolicy.normalizeOrigin(meta.originOperatorUrl), PlatformCrypto.nowEpochMillis())
    return if (silent && meta.isOnQuilibrium()) null else preFetchOwnerSession(meta.groupIdHex, meta.originOperatorUrl)
}
