package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/*
 * How the app gets away from a server without losing anything: one that was down for a while, one that the user removed, and one
 * that was taken off the signed list. What is still there is read to its end, and the server passes it on to the chat's new ones.
 * But it may also refuse, lie or be gone, so nothing waits for it for long.
 */

private fun clean(url: String) = url.trim().trimEnd('/')

/** A server that a chat was on. */
@Serializable
data class LeftServer(
    val atMs: Long,
    /** This phone has read everything there. */
    val read: Boolean = false,
    /** On the owner's phone: when it began to pass on what it had. */
    val handedOverAtMs: Long = 0,
    /** The other person may still have to find out there where the chat went. */
    val staysOpen: Boolean = false,
) {
    /** [forGood]: it was taken off the list, or the user removed it. */
    fun isOver(nowMs: Long, forGood: Boolean): Boolean = nowMs - atMs > if (forGood) FEW_DAYS_MS else LONG_MS

    fun nextStep(nowMs: Long): Step = when {
        handedOverAtMs == 0L -> Step.HAND_OVER
        nowMs - handedOverAtMs < (if (staysOpen) FEW_DAYS_MS else HAND_OVER_MS) || !read -> Step.WAIT
        else -> Step.CLOSE
    }

    enum class Step { HAND_OVER, WAIT, CLOSE }

    companion object {
        const val FEW_DAYS_MS = 3 * 24 * 3_600_000L
        /** Servers delete messages after this time anyway. */
        private const val LONG_MS = 30 * 24 * 3_600_000L
        /** Usually it takes seconds. What didn't make it is read right before the chat is closed there. */
        private const val HAND_OVER_MS = 2 * 60_000L
    }
}

/** The ones that this chat leaves with a move to [next]. */
internal fun ConversationCryptoMeta.leavingFor(next: List<String>, nowMs: Long): Map<String, LeftServer> {
    val now = listOf(originOperatorUrl, secondOperatorUrl).map(::clean).filter { it.isNotEmpty() && it !in next }
    return leftServers.filterKeys { it !in next } + now.associateWith { LeftServer(nowMs, staysOpen = it == bridge) }
}

/**
 * Notes what is on the signed [list], and leaves the user's servers that were taken off it. Others from the list take their place at
 * once, so nothing new goes there and it passes nothing on. Those that the user entered stay.
 *
 * The user's servers are the ones that keep something. One that only passes requests on leaves as well, but its chats have
 * time, see [ServerChoice]. If the list has too few servers of the right kind here, more are added, unless the user chose.
 */
internal fun PersistedBetaBundle.withServerList(list: ServerList?, nowMs: Long): PersistedBetaBundle {
    if (list == null) return this
    val listed = list.servers.mapTo(LinkedHashSet()) { it.address }
    val own = appState.relayUrls.map(::clean)
    // It was used before it came onto a list.
    val entered = if (wereListed.isEmpty()) enteredServers else enteredServers + own.filter { it in listed && it !in wereListed }
    val noted = copy(wereListed = wereListed + listed, enteredServers = entered)
    val left = own.filter { it in serversOffTheList(list, noted.wereListed, entered) }
    val choice = ServerChoice(list, serverDelays)
    val passOn = own.filter { choice.onlyPassesOn(it) && it !in entered }
    val stay = own - left.toSet() - passOn.toSet()
    var next = choice.fillUp(stay, if (left.isEmpty() && passOn.isEmpty()) stay.size else maxOf(2, own.size))
    val hasChosen = next.any { it in entered || !choice.isListed(it) } || serversDownSinceMs.any { (server, since) -> since == REMOVED_BY_USER && choice.isListed(server) }
    if (!hasChosen) {
        next = choice.fillUp(next, 2)
        // One of somebody else, as soon as there is one that keeps chats.
        if (next.all(choice::isKnown)) next = next + listOfNotNull(list.servers.map { it.address }.firstOrNull { !choice.isKnown(it) && !choice.onlyPassesOn(it) })
    }
    if (next == own) return noted
    if (!appState.isOnboarded) return noted.copy(appState = appState.copy(relayUrls = next))
    val names = publishedHandleBindings.filter { clean(it.originOperatorUrl) in left + passOn && !isGivenUp(it.handle) }.map { it.handle }.distinct()
    val moved = noted.withOwnServers(next, gone = left.toSet(), nowMs, passOn = passOn.toSet())
    val waiting = names.flatMap { onboardingPublications(it, appState.meName, next - own.toSet()) }
    return moved.copy(
        pendingHandlePublications = (moved.pendingHandlePublications + waiting).distinctBy { it.handle to it.originOperatorUrl },
        ownRecordMissingOn = (ownRecordMissingOn + (next - own.toSet())).intersect(next.toSet()),
    )
}

/**
 * The account uses the servers in [next] from now on. Those in [gone] can't do anything for it any more. Those in [passOn] still
 * answer, and chats leave them when there is time.
 */
internal fun PersistedBetaBundle.withOwnServers(next: List<String>, gone: Set<String>, nowMs: Long, passOn: Set<String> = emptySet()): PersistedBetaBundle {
    val removed = appState.relayUrls.map(::clean).filter { it !in next }
    val left = gone + passOn
    val reconciled = reconciledHandleDiscoveryOrigins.filter { it in next }
    return copy(
        reconciledHandleDiscoveryOrigins = reconciled,
        handleDiscoveryReconciled = next.isNotEmpty() && next.all { it in reconciled },
        askedOwnAccountAtMs = nowMs,
        publishedHandleBindings = publishedHandleBindings.filterNot { clean(it.originOperatorUrl) in left },
        pendingHandlePublications = pendingHandlePublications.filterNot { clean(it.originOperatorUrl) in left },
        pendingHandleRemovals = pendingHandleRemovals.filterNot { clean(it.originOperatorUrl) in left },
        usernamesLeftBehind = usernamesLeftBehindOn(left, next, nowMs),
        pendingOutgoingHandles = pendingOutgoingHandles.filterValues { clean(it.originOperatorUrl) !in gone },
        // The user's own chats leave them too.
        serversDownSinceMs = serversDownSinceMs - next.toSet() + (removed - passOn).associateWith { REMOVED_BY_USER },
        enteredServers = enteredServers - removed.toSet(),
        // It has the record of this account, for as long as that isn't deleted.
        leftOwnRecordOn = leftOwnRecordOn + passOn - next.toSet(),
        appState = appState.copy(relayUrls = next, lastError = null),
    ).withServersLeavingBackup(removed, gone, nowMs)
}

/** Taken off the signed list, and nobody entered it themselves. */
internal fun AndroidHaydnBetaController.isOffTheList(server: String): Boolean = clean(server).let {
    it in serversOffTheList(serverList, bundle.wereListed, bundle.enteredServers)
}

/** A chat or group has to leave it, whether it answers or not. */
internal fun AndroidHaydnBetaController.isGone(server: String): Boolean = isOffTheList(server) || isGivenUp(server)

private fun AndroidHaydnBetaController.leftForGood(server: String) = isOffTheList(server) || bundle.serversDownSinceMs[server] == REMOVED_BY_USER

/** What is missing in this chat may still be on a server that it left. */
internal fun AndroidHaydnBetaController.waitsForLeftServers(meta: ConversationCryptoMeta): Boolean =
    meta.leftServers.any { (server, left) -> !left.read && !isGivenUp(server) }

private fun AndroidHaydnBetaController.serversToRead(meta: ConversationCryptoMeta): List<String> {
    val now = PlatformCrypto.nowEpochMillis()
    return meta.leftServers.filter { (server, left) ->
        !left.read && now >= (leftServerRetryAtMs["$server|${meta.groupIdHex}"] ?: 0L) && !serverOutages.skip(OhttpRoutingPolicy.normalizeOrigin(server), now)
    }.keys.toList()
}

internal fun AndroidHaydnBetaController.canReadLeftServer(meta: ConversationCryptoMeta): Boolean = meta.enrollmentComplete && serversToRead(meta).isNotEmpty()

private const val READ_AGAIN_MS = 10 * 60_000L
private const val MOST_READS = 3
private const val MOST_PAGES = 20

/** Reads what other phones left there before they heard that the chat moved. */
internal suspend fun AndroidHaydnBetaController.readLeftServers(group: String) {
    for (server in bundle.conversationMeta[group]?.let(::serversToRead).orEmpty()) {
        val name = "$server|$group"
        val done = try {
            var pages = 0
            while (!readPage(group, server) && ++pages < MOST_PAGES) continue
            pages < MOST_PAGES
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // One that answers, but not this, probably doesn't have the chat any more.
            !serverOutages.isSilent(OhttpRoutingPolicy.normalizeOrigin(server)) && leftServerTries.merge(name, 1, Int::plus)!! >= MOST_READS
        }
        val left = bundle.conversationMeta[group]?.leftServers?.get(server) ?: continue
        if (done || left.isOver(PlatformCrypto.nowEpochMillis(), leftForGood(server))) {
            leftServerRetryAtMs.remove(name)
            leftServerTries.remove(name)
            saveServers(group) { it.withLeftServer(server, left.copy(read = true)) }
        } else if (!serverOutages.isSilent(OhttpRoutingPolicy.normalizeOrigin(server))) {
            // One that is down has a pause of its own, and is read as soon as it is back.
            leftServerRetryAtMs[name] = PlatformCrypto.nowEpochMillis() + READ_AGAIN_MS
        }
    }
}

/** Forgotten once it was read and doesn't have to hear anything more. */
private fun ConversationCryptoMeta.withLeftServer(server: String, left: LeftServer) =
    copy(leftServers = if (left.read && server !in mirrorsToStop) leftServers - server else leftServers + (server to left))

private fun AndroidHaydnBetaController.stepFor(meta: ConversationCryptoMeta, server: String): LeftServer.Step {
    val left = meta.leftServers[server] ?: return LeftServer.Step.CLOSE
    return if (meta.mirrorKeyHex.isEmpty()) LeftServer.Step.CLOSE else left.nextStep(PlatformCrypto.nowEpochMillis())
}

/** Whether there is something to tell a server that this chat left. */
internal fun AndroidHaydnBetaController.canTellLeftServers(meta: ConversationCryptoMeta): Boolean = meta.mirrorsToStop.any { server ->
    stepFor(meta, server) != LeftServer.Step.WAIT && (!isDown(server) || isOver(meta, server)) && mayTell(meta.groupIdHex, server)
}

/** Whether it answers or not, it isn't asked with every look at the chat. */
private fun AndroidHaydnBetaController.mayTell(group: String, server: String): Boolean =
    PlatformCrypto.nowEpochMillis() >= (leftServerRetryAtMs["$server|$group|tell"] ?: 0L)

private fun AndroidHaydnBetaController.isOver(meta: ConversationCryptoMeta, server: String): Boolean =
    meta.leftServers[server]?.isOver(PlatformCrypto.nowEpochMillis(), leftForGood(server)) ?: isGivenUp(server)

/**
 * Each server that this chat left first passes on what it has. Then it closes the chat: a phone that was off all the time would
 * otherwise go on reading and writing there, and never hear that the chat moved.
 */
internal suspend fun AndroidHaydnBetaController.tellLeftServers(group: String) {
    val servers = bundle.conversationMeta[group]?.mirrorsToStop.orEmpty()
    // The only one left may miss what came while it was down, and gets that from the other one once it is back.
    if (bundle.conversationMeta[group]?.let { it.mirrorKeyHex.isEmpty() && isDown(it.originOperatorUrl) } == true) {
        for (server in servers) leftServerRetryAtMs["$server|$group|tell"] = PlatformCrypto.nowEpochMillis() + READ_AGAIN_MS
    }
    for (server in servers) {
        if (!mayTell(group, server)) continue
        val meta = bundle.conversationMeta[group] ?: return
        val left = meta.leftServers[server]
        val step = stepFor(meta, server)
        if (step == LeftServer.Step.WAIT || left != null && step == LeftServer.Step.CLOSE && hasUnsent(group)) continue
        try {
            shareChatAccount(meta, server)
            val (first, second) = clean(meta.originOperatorUrl) to meta.secondOperatorUrl
            if (step == LeftServer.Step.HAND_OVER) {
                // One that won't may still have something for the other person, who gets some days to read it there.
                val refuses = try {
                    setMirror(server, group, peer = first, key = meta.mirrorKeyHex, members = listOf(meta.peerSide))
                    false
                } catch (_: MirrorRefusedException) { true }
                val handed = left!!.copy(handedOverAtMs = PlatformCrypto.nowEpochMillis(), staysOpen = left.staysOpen || refuses)
                saveServers(group) { it.copy(leftServers = it.leftServers + (server to handed)) }
                continue
            }
            // What came from there is only on the first one. This makes the two compare.
            if (left != null && second.isNotEmpty()) setMirror(first, group, peer = second, key = meta.mirrorKeyHex, members = listOf(meta.peerSide))
            // Something may have come since, and closing deletes it.
            if (left != null) readLastTime(group, server)
            if (left == null || left.staysOpen) setMirror(server, group) else closeChatOn(server, group)
        } catch (_: MirrorRefusedException) {
            // It doesn't have this chat.
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (!isOver(meta, server)) {
                leftServerRetryAtMs["$server|$group|tell"] = PlatformCrypto.nowEpochMillis() + READ_AGAIN_MS
                continue
            }
        }
        leftServerRetryAtMs.remove("$server|$group|tell")
        saveServers(group) { now ->
            val rest = now.copy(mirrorsToStop = now.mirrorsToStop - server)
            rest.leftServers[server]?.let { rest.withLeftServer(server, it) } ?: rest
        }
    }
}

/** Fails while the server doesn't answer. */
private suspend fun AndroidHaydnBetaController.readLastTime(group: String, server: String) {
    repeat(MOST_PAGES) {
        try {
            if (readPage(group, server)) return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // One that answers, but not this, doesn't have the chat any more.
            if (serverOutages.isSilent(OhttpRoutingPolicy.normalizeOrigin(server))) throw e else return
        }
    }
    throw IOException("There is more to read")
}

/** True at the end. Everything that is sent still goes to the chat's servers of today. Only the list of messages comes from there. */
private suspend fun AndroidHaydnBetaController.readPage(group: String, server: String): Boolean {
    val meta = bundle.conversationMeta[group] ?: return true
    // Whatever is found, this alone never means that a message is lost, see [waitsForLeftServers].
    val more = meta.leftServers + ("" to LeftServer(0))
    return pollConversationMessages(meta.copy(secondOperatorUrl = server, quilibrium = QuilibriumUse(), leftServers = more), listOf(server))
}
