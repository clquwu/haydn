package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* Which chats go over Quilibrium, see `Quilibrium.kt`, and when their nodes are read. */

private const val MINUTE_MS = 60_000L
private const val DAY_MS = 86_400_000L
private const val WEEK_MS = 7 * DAY_MS

/**
 * How long an open app leaves a chat alone that nobody woke it for. Its servers usually do, and then this is only in case they
 * didn't. Each chat needs its own connection to each of its nodes, so reading all of them often would take a lot of data.
 */
internal fun readAgainAfterMs(serversTell: Boolean, quietForMs: Long): Long = when {
    serversTell -> if (quietForMs < DAY_MS) 10 * MINUTE_MS else 60 * MINUTE_MS
    // A call rings for a minute.
    else -> if (quietForMs < DAY_MS) 15_000L else if (quietForMs < WEEK_MS) 40_000L else 5 * MINUTE_MS
}

/** After all nodes of a chat were silent. */
private const val READ_SILENT_AGAIN_MS = 2 * MINUTE_MS
private const val OPEN_GROUP_AGAIN_MS = 15_000L
private const val TRY_LATE_AGAIN_MS = 10 * MINUTE_MS
private const val CLEAN_UP_AFTER_MS = 6 * 3_600_000L
private const val COPIES = 2
private const val SETUP_TAKES_MS = 45_000L
private const val TRY_ROUTE_AGAIN_MS = 10 * 60_000L

/** What is remembered between two rounds. Only touched inside `serializedTx`. */
internal class QuilibriumMemory {
    /** By chat, how much came in that it didn't read yet. The delivery store keeps it too, for when the app is closed. */
    val news = mutableMapOf<String, Long>()
    /** By wake channel, the chat that it is for. */
    var channels = emptyMap<String, String>()
    /** By chat, when its nodes were last read. */
    val readAtMs = mutableMapOf<String, Long>()
    /** Chats that no longer read, of which nothing waits here any more. */
    val handedOver = mutableSetOf<String>()
    var triedLateAtMs = 0L
    var cleanedUpAtMs = 0L
    /** Chats that may have something on this phone. */
    var reading = emptySet<String>()
    var networkReturns = 0
    /** Chats that just stopped. The next round brings what waits on the nodes to the servers, and doesn't wait for news. */
    val stopped = mutableSetOf<String>()
    val routeRetryAtMs = mutableMapOf<String, Long>()
    /** When a sync last asked the servers, by the clock that nobody can set. */
    var serversAskedAtMs = 0L
    /** By chat, the revision of its saved route that the delivery store has too. */
    val routes = mutableMapOf<String, Long>()
}

/** The chats that this phone accepted and that aren't in the list of chats yet. */
internal fun PersistedBetaBundle.chatsStartingOnNodes(): Map<String, QuilibriumRoute> =
    pendingGroupRegistrations.values.mapNotNull { new -> new.route?.let { new.groupIdHex to it } }.toMap()

/** From the signed list of servers. A test sets its own, `address id operator` in each line. */
internal fun AndroidHaydnBetaController.knownNodes(): List<KnownNode> {
    val listed = serverList?.nodes.orEmpty()
    if (!testBuild) return listed
    val lines = testLines("quilibrium-nodes") ?: return listed
    return lines.map { it.split(Regex("\\s+")) }.filter { it.size in 2..3 }.map { KnownNode(QuilibriumNode(it[0], it[1]), it.getOrElse(2) { "" }) }
}

internal fun AndroidHaydnBetaController.quilibriumNodes(): List<QuilibriumNode> = knownNodes().map { it.node }

internal fun AndroidHaydnBetaController.wantsQuilibrium() = bundle.appState.messagesOverQuilibrium && quilibriumNodes().isNotEmpty()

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
        val word = use.nextWord(meta.isOwner, wants) { it in known }?.let { if (it.on) it.copy(news = newsSecretFor(meta.peerAccountIdHex)) else it } ?: return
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
    return runCatching { if (meta.enrollmentComplete) quilibrium.setChat(meta.groupIdHex, route, meta.isOwner) else startOnNodes(meta.groupIdHex, route, meta.isOwner) }
        .onSuccess { quilibriumMemory.routes[meta.groupIdHex] = route.revision }.isSuccess
}

private fun nodeOrder(group: String): (KnownNode) -> String = { PlatformCrypto.sha256("$group|${it.node.address}".toByteArray()).toHexLower() }

private suspend fun AndroidHaydnBetaController.newRoute(meta: ConversationCryptoMeta): QuilibriumRoute {
    val nodes = nodesForChat(knownNodes(), nodeOrder(meta.groupIdHex))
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
    class Due(/** With how long each can be left alone after this. */ val chats: Map<String, Long>, val leaving: List<String>, val cleanUp: Boolean)

    val due = serializedTx {
        val app = bundle.appState
        if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || stateStore.needsReload) return@serializedTx null
        val archived = app.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
        val reading = bundle.conversationMeta.values.filter { it.readsQuilibrium() && it.groupIdHex !in archived }.map { it.groupIdHex }
        val now = PlatformCrypto.nowEpochMillis()
        // While a chat is set up, each step reads for itself. A long look would hold that up.
        val starting = bundle.conversationMeta.values.filter { !it.enrollmentComplete && now - it.quilibrium.fromStartMs in 0 until SETUP_TAKES_MS }.mapTo(HashSet()) { it.groupIdHex }
        val memory = quilibriumMemory
        memory.handedOver -= reading.toSet()
        // The phone may have been off for all of the days in which it would have handed over what waits, see below.
        val late = bundle.conversationMeta.values.filter { meta ->
            meta.quilibrium.stoppedAtMs != 0L && !meta.readsQuilibrium() && meta.groupIdHex !in archived && meta.groupIdHex !in memory.handedOver
        }.map { it.groupIdHex }
        val leaving = if (now - memory.triedLateAtMs in 0 until TRY_LATE_AGAIN_MS) emptyList() else late
        if (leaving.isNotEmpty()) memory.triedLateAtMs = now
        // Only once, because nodes that don't answer would keep the phone busy. After that it is tried when the chat is read.
        val stopped = memory.stopped.toSet()
        memory.stopped.clear()
        // Also when the last chat was deleted, so that nothing of it stays.
        val cleanUp = now - memory.cleanedUpAtMs !in 0 until CLEAN_UP_AFTER_MS || !reading.containsAll(memory.reading)
        if (cleanUp) {
            runCatching { quilibrium.forgetAllBut(reading.toSet() + late + newsBoxes() + bundle.chatsStartingOnNodes().keys) }.onSuccess {
                memory.cleanedUpAtMs = now
                memory.reading = reading.toSet()
            }
            memory.readAtMs.keys.retainAll(reading.toSet())
        } else memory.reading += reading
        // Also without a chat to read. Otherwise the first one would lose the connections that it just began with.
        val returned = NetworkWatch.returns.value != memory.networkReturns
        memory.networkReturns = NetworkWatch.returns.value
        if (returned && (reading.isNotEmpty() || newsBoxes().isNotEmpty())) quilibrium.networkChanged()
        if (reading.isEmpty() && leaving.isEmpty()) return@serializedTx null
        val serversTell = news != null && news.silent.isEmpty()
        val newest = app.conversations.associate { chat -> chat.id to (chat.messages.maxOfOrNull { it.createdAtMs } ?: 0L) }
        val inOpenGroup = chatsOfOpenGroup()
        fun wait(group: String) = readAgainAfterMs(serversTell, now - (newest[group] ?: 0L)).let { if (group in inOpenGroup) minOf(it, OPEN_GROUP_AGAIN_MS) else it }
        val cameEarlier = cameWhileLocked.toSet().also { cameWhileLocked -= it }
        val inCall = if (serversTell) emptySet() else chatsOfCall()
        fun isTime(group: String) = group in cameEarlier || group in inCall || now - (memory.readAtMs[group] ?: 0L) !in 0 until wait(group)
        // A server that tells what is new counts on while the phone has no network.
        val all = returned && !serversTell
        val chats = reading.filter { it !in starting && !isConversationFenced(it) && (all || isTime(it) || it == foregroundThreadConversationId || it in stopped || (news != null && quilibriumHasNews(it, news))) }
            .filter { usesSavedRoute(bundle.conversationMeta.getValue(it)) }
        // Not all at the same time in the next round either.
        for (group in chats) memory.readAtMs[group] = now - (0L..wait(group) / 4).random()
        Due(chats.associateWith(::wait), leaving, cleanUp).takeIf { chats.isNotEmpty() || leaving.isNotEmpty() }
    } ?: return
    val round = try {
        withContext(Dispatchers.IO) {
            if (due.cleanUp) quilibrium.cleanUp()
            if (due.chats.isEmpty()) QuilibriumRound() else quilibrium.receive(due.chats.keys)
        }
    } catch (e: IOException) {
        if (testBuild) android.util.Log.w("HaydnQuilibrium", "nothing was read: ${e.message}")
        serializedTx { for ((group, wait) in due.chats) readSoonAgain(group, wait) }
        return
    }
    serializedTx {
        quilibriumMemory.news += round.news
        if (testBuild && round != QuilibriumRound()) android.util.Log.i("HaydnQuilibrium", "new in ${round.news.size}, unread ${round.unread.size}, to send ${round.toSend.size}")
        for ((group, wait) in due.chats) {
            val channel = wakeChannel(group, bundle.appState.meAccountIdHex)
            news?.chats?.get(channel)?.let { changeMemory.watch.looked(channel, it, finished = group !in round.unread) }
            if (group in round.unread) readSoonAgain(group, wait)
        }
    }
    // It may have been written long ago, so a device that was removed since must not get it.
    for (group in round.toSend + round.unconfirmed + due.leaving) serializedTx {
        val meta = bundle.conversationMeta[group] ?: return@serializedTx
        val stops = !meta.isOnQuilibrium() && (group in round.unconfirmed || group in due.leaving)
        if (!stops && group !in round.toSend) return@serializedTx
        if (isConversationFenced(group) || !areAccountsChecked(meta) || isConversationFenced(group)) return@serializedTx
        val now = bundle.conversationMeta[group] ?: meta
        // Until a server took it, each round tries again. Then the other phone gets it however long it is away.
        if (stops) runCatching { withContext(Dispatchers.IO) { quilibrium.handOver(group, overServers(now)) } }
            .onSuccess {
                if (group in due.leaving) quilibriumMemory.handedOver += group
                if (testBuild) android.util.Log.i("HaydnQuilibrium", "handed over")
            }
        if (now.isOnQuilibrium() && group in round.toSend) runCatching { sendOverQuilibrium(now) }
    }
}

/** The chats that bring what the members of the group on the screen write. */
private fun AndroidHaydnBetaController.chatsOfOpenGroup(): Set<String> = chatsOfGroup(foregroundThreadConversationId)

/** Where the others in the current call answer or hang up, or somebody takes a file. */
private fun AndroidHaydnBetaController.chatsOfCall(): Set<String> {
    val call = activeCall.value
    if (call.phase == CallPhase.IDLE || call.phase == CallPhase.ENDED) return setOfNotNull(directFiles.chatOnNodes)
    return setOfNotNull(directFiles.chatOnNodes) + chatsOfGroup(call.conversationId) + call.conversationId
}

/** Whether this sync leaves the servers out, see [SyncPollingPolicy.onlyReadsCall]. */
internal fun AndroidHaydnBetaController.onlyReadsCall(): Boolean {
    val now = android.os.SystemClock.elapsedRealtime()
    val only = (directFiles.chatOnNodes != null || SyncPollingPolicy.onlyReadsCall(activeCall.value.phase, state.value.relayConnected, now - quilibriumMemory.serversAskedAtMs)) &&
        chatsOfCall().any { chat -> bundle.conversationMeta[chat]?.let { goesOnWithoutServers(it) } == true }
    if (!only) quilibriumMemory.serversAskedAtMs = now
    return only
}

private fun AndroidHaydnBetaController.chatsOfGroup(group: String?): Set<String> {
    val members = bundle.smallGroups[group]?.memberAccountIds ?: return emptySet()
    return bundle.conversationMeta.values.filter { it.peerAccountIdHex in members && it.readsQuilibrium() }.mapTo(HashSet()) { it.groupIdHex }
}

/**
 * Whether the chat on the screen has to look at its nodes by itself now. Servers only hear about messages, and not that
 * something about them changed, such as a reaction or that they were read.
 */
internal fun AndroidHaydnBetaController.readsOpenChatNow(): Boolean {
    if (bundle.conversationMeta[foregroundThreadConversationId]?.readsQuilibrium() == true) return true
    val now = PlatformCrypto.nowEpochMillis()
    return chatsOfOpenGroup().any { now - (quilibriumMemory.readAtMs[it] ?: 0L) !in 0 until OPEN_GROUP_AGAIN_MS }
}

/** The last look at [group] didn't work, and normally the next one is after [waitMs]. */
private fun AndroidHaydnBetaController.readSoonAgain(group: String, waitMs: Long) {
    if (waitMs > READ_SILENT_AGAIN_MS) quilibriumMemory.readAtMs[group] = PlatformCrypto.nowEpochMillis() - waitMs + READ_SILENT_AGAIN_MS
}

private fun AndroidHaydnBetaController.overServers(meta: ConversationCryptoMeta): (ByteArray) -> Unit {
    val relay = relayClient()
    return { request ->
        if (isConversationFenced(meta.groupIdHex)) throw IOException("This chat is paused")
        relay.exchangeDeliveryBlocking(request, meta.originOperatorUrl.ifEmpty { null }, meta.secondOperatorUrl.ifEmpty { null })
    }
}

/** Brings what the endpoint of [meta] just sent to the nodes, or to the chat's servers if no node takes it. */
internal suspend fun AndroidHaydnBetaController.sendOverQuilibrium(meta: ConversationCryptoMeta, oneIsEnough: Boolean = false): Boolean {
    if (!usesSavedRoute(meta)) return false
    val server = overServers(meta)
    return withContext(Dispatchers.IO) {
        var byServer = 0
        quilibrium.send(meta.groupIdHex, oneIsEnough) { request ->
            server(request)
            byServer++
        }.also { if (testBuild) android.util.Log.i("HaydnQuilibrium", if (!it) "not sent" else if (byServer == 0) "sent to nodes" else "sent by server") }
    }
}

/** For a request for a chat, so that the chat can be set up over nodes. */
internal fun AndroidHaydnBetaController.newSetup(): OfferedSetup? =
    if (wantsQuilibrium()) OfferedSetup(PlatformCrypto.randomBytes(32).toHexLower(), quilibriumNodes()) else null

/** Where the records of a new chat go that [offer] asked for, or null for the servers. [config] is what every server gets about the chat. */
internal fun AndroidHaydnBetaController.routeForNewChat(offer: SetupOffer?, group: String, config: ByteArray): QuilibriumRoute? =
    if (wantsQuilibrium()) routeFromStart(offer, knownNodes(), config.toHexLower(), COPIES, nodeOrder(group)) else null

internal fun AndroidHaydnBetaController.noteNewChat(route: QuilibriumRoute?) {
    if (testBuild) android.util.Log.i("HaydnQuilibrium", if (route != null) "a new chat begins on nodes" else "a new chat begins on servers")
}

/** Letters of a setup only say that its records are there, so these go first. */
internal suspend fun AndroidHaydnBetaController.bringSetupRecords(channel: String, step: String) {
    if (!channel.startsWith("enroll-")) return
    val meta = bundle.conversationMeta[channel.removePrefix("enroll-").substringBefore("-to-")] ?: return
    if (meta.quilibrium.fromStartMs == 0L || !meta.isOnQuilibrium()) return
    if (!sendOverQuilibrium(meta, oneIsEnough = true)) throw IOException("Nothing took the records of a new chat")
    // The server never heard who can write in the chat now, and has to once a message goes there.
    if (step == "era_finalized") withContext(Dispatchers.IO) { quilibrium.registration(meta.groupIdHex)?.let(overServers(meta)) }
}

/** The connections open while the first letters are under way. */
internal fun AndroidHaydnBetaController.startOnNodes(group: String, route: QuilibriumRoute, isOwner: Boolean) {
    quilibrium.setChat(group, route, isOwner)
    quilibriumMemory.routes[group] = route.revision
    // Also finds out early that no node answers.
    quilibrium.prepare(group)
}

/** Before a step of the setup. If it needs more than came in, it fails and is tried again. */
internal suspend fun AndroidHaydnBetaController.readSetupRecords(meta: ConversationCryptoMeta) {
    if (meta.enrollmentComplete || !meta.readsQuilibrium() || !usesSavedRoute(meta)) return
    try {
        withContext(Dispatchers.IO) { quilibrium.receiveNew(meta.groupIdHex) }
    } catch (e: IOException) {
        if (testBuild) android.util.Log.w("HaydnQuilibrium", "nothing was read for a setup: ${e.message}")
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
 * How long a chat over Quilibrium goes on while no server of Haydn answers. Somebody could have removed a device meanwhile,
 * and this phone must not write to it for long.
 *
 * For a day, what the servers last said is enough. After that, nodes have to say it: whoever removes a device leaves a
 * letter for each contact there, see [syncAccountNews]. Nodes forget letters after a week, so the looks must not be further
 * apart than that. If they are, or nothing can be read, the chat waits like any other.
 */
internal object WithoutServers {
    private const val HOUR_MS = 3_600_000L
    const val SERVERS_COUNT_MS = 24 * HOUR_MS
    const val NODES_COUNT_MS = 6 * HOUR_MS
    /** Nodes keep letters for 7 days. The rest is for clocks that are wrong and letters that were late. */
    const val MOST_BETWEEN_LOOKS_MS = 5 * 24 * HOUR_MS
    /** A phone tells its contacts for this long. It also ends what somebody could do who blocks the servers and runs the nodes. */
    const val LONGEST_MS = 30 * 24 * HOUR_MS

    fun goesOn(serversSaidAt: Long?, nodesSaidAt: Long?, now: Long): Boolean {
        if (serversSaidAt == null) return false
        if (now - serversSaidAt in 0 until SERVERS_COUNT_MS) return true
        return now - serversSaidAt in 0 until LONGEST_MS && nodesSaidAt != null && nodesSaidAt >= serversSaidAt && now - nodesSaidAt in 0 until NODES_COUNT_MS
    }

    /** Whether a look at the nodes now shows everything since the servers last answered. */
    fun showsAll(serversSaidAt: Long?, nodesSaidAt: Long?, now: Long): Boolean {
        if (serversSaidAt == null || now - serversSaidAt !in 0 until LONGEST_MS) return false
        return now - maxOf(serversSaidAt, nodesSaidAt ?: 0L) in 0 until MOST_BETWEEN_LOOKS_MS
    }
}
/** Saved this often, so it is still known after a restart. */
private const val SAVE_CHECKS_AFTER_MS = 30 * 60_000L

/** Whether both accounts of a chat were checked just now, or may count as checked. */
internal suspend fun AndroidHaydnBetaController.areAccountsChecked(meta: ConversationCryptoMeta): Boolean {
    val now = PlatformCrypto.nowEpochMillis()
    // Asking them again for each message would only make it wait.
    if (goesOnWithoutServers(meta) { serverOutages.isSilentNow(it, now) }) return true
    return runCatching {
        refreshStatementsStrict(meta.peerAccountIdHex)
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
    val newsReadAt = bundle.newsReadAtMs[meta.peerAccountIdHex].takeIf { isNewsSecret(meta.quilibrium.news) }
    return meta.enrollmentComplete && meta.isOnQuilibrium() && !isConversationFenced(meta.groupIdHex) &&
        WithoutServers.goesOn(checkedAt, newsReadAt, PlatformCrypto.nowEpochMillis()) &&
        // One that answers, whatever it says, has to be heard.
        (bundle.appState.relayUrls + meta.originOperatorUrl + meta.secondOperatorUrl).filter { it.isNotBlank() }
            .all { isSilent(OhttpRoutingPolicy.normalizeOrigin(it)) }
}

/** Nodes just showed no change of the account of [contact], and no server answers. */
internal fun AndroidHaydnBetaController.noteNewsRead(contact: String) {
    val now = PlatformCrypto.nowEpochMillis()
    val before = bundle.newsReadAtMs[contact]
    val checkedAt = bundle.conversationMeta.values.filter { it.peerAccountIdHex == contact }.mapNotNull { bundle.accountsCheckedAtMs[it.groupIdHex] }.maxOrNull()
    if (!WithoutServers.showsAll(checkedAt, before, now) || (before != null && now - before in 0 until SAVE_CHECKS_AFTER_MS)) return
    val contacts = bundle.conversationMeta.values.mapTo(HashSet()) { it.peerAccountIdHex }
    commitBundle(bundle.copy(newsReadAtMs = bundle.newsReadAtMs.filterKeys { it in contacts } + (contact to now)))
}

/** Something changed that only a server can explain, so nothing goes there before one did. */
internal fun AndroidHaydnBetaController.waitForServers(contact: String) {
    val chats = bundle.conversationMeta.values.filter { it.peerAccountIdHex == contact }.mapTo(HashSet()) { it.groupIdHex }
    if (contact !in bundle.newsReadAtMs && chats.none { it in bundle.accountsCheckedAtMs }) return
    commitBundle(bundle.copy(newsReadAtMs = bundle.newsReadAtMs - contact, accountsCheckedAtMs = bundle.accountsCheckedAtMs - chats))
}

/** The chats that go on while no server answers. */
internal fun AndroidHaydnBetaController.chatsWithoutServers(): List<String> =
    bundle.conversationMeta.values.filter { goesOnWithoutServers(it) }.map { it.groupIdHex }

/** Not needed for messages, so a chat over Quilibrium doesn't wait for it while its server doesn't answer. */
internal suspend fun AndroidHaydnBetaController.ownerSessionFor(meta: ConversationCryptoMeta): Pair<String, String>? {
    val silent = serverOutages.isSilentNow(OhttpRoutingPolicy.normalizeOrigin(meta.originOperatorUrl), PlatformCrypto.nowEpochMillis())
    return if (silent && meta.isOnQuilibrium()) null else preFetchOwnerSession(meta.groupIdHex, meta.originOperatorUrl)
}
