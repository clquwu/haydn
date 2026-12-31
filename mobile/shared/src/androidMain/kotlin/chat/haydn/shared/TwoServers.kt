package chat.haydn.shared

import android.util.Base64
import org.coppice.client.CoppiceOwner
import org.coppice.client.CoppiceStorage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/*
 * A chat is kept on two servers, so it goes on when one of them is down. The servers pass new messages on to each other
 * (`mirror.rs` in haydn-nodes). The chat's owner adds the second one once the chat is set up, and tells the other person
 * inside the chat. Everything still goes to the first server as long as it answers.
 */

private const val TRY_AGAIN_MS = 10 * 60_000L
/** For servers that may not contact each other. */
private const val TRY_AGAIN_LATER_MS = 24 * 3_600_000L

private fun clean(url: String) = url.trim().trimEnd('/')

/** Requests of the SDK for the name of a server's list of messages, and for what is new in it. */
private val INBOX_REQUESTS = setOf<Byte>(5, 6)

internal fun asksForInbox(request: ByteArray): Boolean = request.getOrNull(4) in INBOX_REQUESTS

/**
 * The servers whose lists of messages a chat reads, the one to ask first at the start. The SDK notes how far it read each
 * list, under the name of the server that its endpoint was opened for. So one server may never answer for the other:
 * it could say that the other's list was read to the end, and then nobody would see what comes in there.
 */
internal fun ConversationCryptoMeta.inboxServers(isDown: (String) -> Boolean): List<String> {
    val both = listOf(originOperatorUrl, secondOperatorUrl).filter { it.isNotEmpty() }
    return if (both.size == 2 && isDown(both[0])) both.reversed() else both
}

internal fun AndroidHaydnBetaController.inboxServers(meta: ConversationCryptoMeta): List<String> {
    val now = System.currentTimeMillis()
    return meta.inboxServers { serverOutages.skip(OhttpRoutingPolicy.normalizeOrigin(it), now) || isOffTheList(it) }
}

/** Returns the server that took it. */
internal suspend fun AndroidHaydnBetaController.publishInvite(token: String, body: ByteArray, me: ChatAccount): String {
    val proof = proofSigner("POST", "/v1/invites", body, me)
    var error: IOException? = null
    // Only those know the account that the invite is from.
    for (candidate in serverChoice.startsAt(me.on.filterNot(::isGone), token) { isDown(it) || !hasRoom(it) }) {
        try {
            return relayClient().createInvite(body, proof, strictOperatorUrl = candidate)
        } catch (e: IOException) {
            error = e
        }
    }
    throw error ?: IOException("No servers configured")
}

/** A server that didn't answer for this long is given up. Its chats go on without it. */
private const val GIVE_UP_AFTER_MS = 3 * 24 * 3_600_000L
internal const val REMOVED_BY_USER = 0L

/** Remembers since when a server is down, also after a restart of the app. Called once in a full sync. */
internal fun AndroidHaydnBetaController.noteServersThatAreDown() {
    val now = PlatformCrypto.nowEpochMillis()
    val down = (bundle.appState.relayUrls + bundle.chatServers() + bundle.boxesByServer().keys).map(::clean).distinct()
        .filter { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }
        .associateWith { bundle.serversDownSinceMs[it] ?: now } + bundle.serversDownSinceMs.filterValues { it == REMOVED_BY_USER }
    downTimes.note(down.filterValues { it != REMOVED_BY_USER }.keys, now)
    val (times, day) = delayWatch.take()
    val delays = if (times.isEmpty()) bundle.serverDelays else bundle.serverDelays.with(times, day)
    val cutOff = bundle.conversationMeta.filterValues(::isCutOff).keys
    if (down != bundle.serversDownSinceMs || delays != bundle.serverDelays || cutOff != bundle.appState.chatsCutOff) {
        commitBundle(bundle.copy(serversDownSinceMs = down, serverDelays = delays, appState = bundle.appState.copy(chatsCutOff = cutOff)))
    }
}

/** All servers of this chat are gone, and nothing else reaches the other person. */
private fun AndroidHaydnBetaController.isCutOff(meta: ConversationCryptoMeta): Boolean =
    meta.enrollmentComplete && !meta.isOnQuilibrium() && meta.originOperatorUrl.isNotBlank() &&
        listOf(clean(meta.originOperatorUrl), meta.secondOperatorUrl).filter { it.isNotEmpty() }.all { isGone(it) && isDown(it) }

internal val AndroidHaydnBetaController.serverChoice: ServerChoice get() = serverKeyring.choice

internal fun AndroidHaydnBetaController.isDown(server: String): Boolean = serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(server))

/** For something new: a chat, an account or a file. A full server still delivers messages and passes requests on. */
internal fun AndroidHaydnBetaController.hasRoom(server: String): Boolean = rooms[clean(server)].let { it != Room.FULL && it != Room.STOPPED }

/** Chats and groups go on without it. [key] spreads that over some minutes. A server that the user entered gets days. */
internal fun AndroidHaydnBetaController.isOut(server: String, key: String): Boolean =
    isGone(server) || rooms[clean(server)] == Room.STOPPED || serverChoice.isListed(server) && downTimes.isOut(clean(server), key, PlatformCrypto.nowEpochMillis())

internal fun AndroidHaydnBetaController.statesFor(key: String) = ServerStates(::isDown, { isOut(it, key) }, ::isGone)

/** Gone for good, or the user took it off the list. */
internal fun AndroidHaydnBetaController.isGivenUp(server: String): Boolean =
    bundle.serversDownSinceMs[server]?.let { PlatformCrypto.nowEpochMillis() - it > GIVE_UP_AFTER_MS } == true

/** Where this chat should be. The owner decides, and changes as little as possible. Null when nobody could be told. */
private fun AndroidHaydnBetaController.wantedPlace(meta: ConversationCryptoMeta): ChatPlace? {
    val (first, second) = clean(meta.originOperatorUrl) to meta.secondOperatorUrl
    val group = meta.groupIdHex
    val states = statesFor(group)
    val own = bundle.appState.relayUrls.map(::clean)
    val refused = refusedSecondServers[group].orEmpty()
    val bridge = meta.bridge.takeIf { PlatformCrypto.nowEpochMillis() - meta.bridgedAtMs < BRIDGE_MS }.orEmpty()
    val place = serverChoice.place(first, second, own.filter { it !in refused && hasRoom(it) }, group, states, own, bridge, reachesWithout = meta.isOnQuilibrium())
    if (place == null || bundle.appState.keepChatsOnTwoServers) return place
    val kept = listOf(first, second).firstOrNull { it.isNotEmpty() && !states.isOut(it) }
    // A new server and the old one beside it, until the other person knows.
    return if (kept == null && place.first != first || kept != null && bridge.isNotEmpty()) place else ChatPlace(kept ?: first, "")
}

/** For the other person's phone to look at the old server, and the servers to pass on where the chat went. */
private const val BRIDGE_MS = 10 * 60_000L

/** Whether this phone, as the chat's owner, still has to add, replace or remove a server. */
internal fun AndroidHaydnBetaController.serversNeedWork(meta: ConversationCryptoMeta): Boolean {
    if (!meta.isOwner || !meta.enrollmentComplete || !meta.joinerFinalizedAcked || meta.originOperatorUrl.isBlank()) return false
    if (bundle.appState.conversations.any { it.id == meta.groupIdHex && it.isReadOnlyArchive }) return false
    val now = PlatformCrypto.nowEpochMillis()
    if (now < (secondServerRetryAtMs[meta.groupIdHex] ?: 0L)) return false
    return canTellLeftServers(meta) || wantedPlace(meta)?.let { mustMove(meta, it) && (!it.canWait || meta.returnAtMs == 0L || now >= meta.returnAtMs) } == true
}

private fun AndroidHaydnBetaController.mustMove(meta: ConversationCryptoMeta, wanted: ChatPlace): Boolean =
    wanted.first != clean(meta.originOperatorUrl) || wanted.second != meta.secondOperatorUrl ||
        (wanted.second.isNotEmpty() && (!meta.secondServerReady || meta.groupIdHex in chatsLostByServer))

/** A better pair is possible. One that moved a short while ago waits a day, so that a server that comes and goes doesn't take it along. */
internal fun ConversationCryptoMeta.moveAt(nowMs: Long): Long =
    if (nowMs - bridgedAtMs in 0 until 3 * 24 * HOUR_MS) returnTime(20 * HOUR_MS, 8 * HOUR_MS) else returnTime(5 * 60_000L, 2 * HOUR_MS)

/** The chats don't all go there at the same moment. */
private fun returnTime(leastMs: Long, withinMs: Long): Long =
    PlatformCrypto.nowEpochMillis() + leastMs + PlatformCrypto.randomBytes(2).fold(0L) { sum, byte -> sum * 256 + (byte.toInt() and 0xff) } * withinMs / 65_536

private const val HOUR_MS = 3_600_000L

/** If that fails, the chat goes on as it is, and this is tried again later. */
internal suspend fun AndroidHaydnBetaController.settleServers(meta: ConversationCryptoMeta) {
    val group = meta.groupIdHex
    val wanted = wantedPlace(meta)
    try {
        if (wanted != null && mustMove(meta, wanted)) when {
            wanted.canWait && meta.returnAtMs == 0L -> {
                // The test for this can't wait for hours.
                val soon = testBuild && File(appContext.filesDir, "moves-soon").exists()
                saveServers(group) { PlatformCrypto.nowEpochMillis().let { now -> it.copy(returnAtMs = if (soon) now + 1 else it.moveAt(now)) } }
            }
            wanted.canWait && PlatformCrypto.nowEpochMillis() < meta.returnAtMs -> {}
            else -> {
                keepOn(meta, wanted)
                // One that refused may take it later.
                val refused = refusedSecondServers.remove(group)
                if (refused != null) saveServers(group) { it.copy(returnAtMs = if (refusedForLong.remove(group)) returnTime(20 * HOUR_MS, 8 * HOUR_MS) else returnTime(HOUR_MS, 2 * HOUR_MS)) }
            }
        }
        chatsLostByServer.remove(group)
        tellLeftServers(group)
        secondServerRetryAtMs.remove(group)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Debug builds only. Never an account ID.
        if (testBuild) android.util.Log.w("HaydnServers", "a chat stays on its servers for now: ${e.javaClass.simpleName}: ${e.message}")
        if (e is MirrorRefusedException) refusedForLong += group
        val next = wantedPlace(bundle.conversationMeta[group] ?: return)?.second.orEmpty()
        val pause = when {
            next.isNotEmpty() && next != wanted?.second -> 0L
            e is MirrorRefusedException -> TRY_AGAIN_LATER_MS
            else -> TRY_AGAIN_MS
        }
        // After that, all of them get another chance.
        if (pause > 0L) refusedSecondServers.remove(group)
        secondServerRetryAtMs[group] = PlatformCrypto.nowEpochMillis() + pause
    }
}

internal class MirrorRefusedException(code: Int) : IOException("This server doesn't keep chats together with others (HTTP $code)")

private suspend fun AndroidHaydnBetaController.keepOn(meta: ConversationCryptoMeta, wanted: ChatPlace) {
    val group = meta.groupIdHex
    val before = listOf(clean(meta.originOperatorUrl), meta.secondOperatorUrl)
    // Should the answer of a server get lost, this phone still knows that it has to be told to stop.
    if (wanted.second.isNotEmpty()) saveServers(group) { it.movingTo(wanted.first, wanted.second) }
    // A pair that stays together keeps its key.
    val key = meta.mirrorKeyHex.takeIf { listOf(wanted.first, wanted.second) == before && it.isNotEmpty() } ?: PlatformCrypto.randomBytes(32).toHexLower()
    val members = listOf(meta.peerSide)
    suspend fun prepare(server: String) {
        // The other phone looks it up there. Who is behind it follows later, see `RecordsLater.kt`.
        shareChatAccount(meta, server)
        registerOnServer(meta, server)
    }
    suspend fun orRefused(server: String, action: suspend () -> Unit) = try {
        action()
    } catch (e: IOException) {
        // Perhaps another one of the user's servers takes it.
        refusedSecondServers.compute(group) { _, others -> others.orEmpty() + server }
        throw e
    }
    if (wanted.first !in before) orRefused(wanted.first) { prepare(wanted.first) }
    if (wanted.second.isEmpty()) return tellAboutServers(group) { it.movedTo(wanted.first) }
    orRefused(wanted.second) {
        prepare(wanted.second)
        // This one first: the other then finds it ready.
        setMirror(wanted.second, group, peer = wanted.first, key = key, members = members)
    }
    // After a restore a server may have forgotten the chat.
    if (wanted.first in before && group in chatsLostByServer) {
        shareChatAccount(meta, wanted.first)
        registerOnServer(meta, wanted.first)
    }
    setMirror(wanted.first, group, peer = wanted.second, key = key, members = members)
    tellAboutServers(group) { it.movedTo(wanted.first, wanted.second, key) }
}

/** Before the servers hear about it. [movedTo] says that all is done. Until then it isn't, or all of them have to stop again. */
internal fun ConversationCryptoMeta.movingTo(first: String, second: String) = copy(
    secondServerReady = false,
    mirrorsToStop = (mirrorsToStop + first + second).distinct(),
)

/** The servers this chat leaves, and the one that no longer has a second beside it, still have to be told. */
internal fun ConversationCryptoMeta.movedTo(first: String, second: String = "", key: String = "", nowMs: Long = PlatformCrypto.nowEpochMillis()) = copy(
    originOperatorUrl = first,
    secondOperatorUrl = second,
    mirrorKeyHex = key,
    secondServerReady = second.isNotEmpty(),
    serversRevision = serversRevision + 1,
    returnAtMs = 0,
    leftServers = leavingFor(listOf(first, second), nowMs),
    // Only the old server can tell the other person that all of the chat's servers are others now.
    bridge = if (first != clean(originOperatorUrl) && first != secondOperatorUrl && second in listOf(clean(originOperatorUrl), secondOperatorUrl)) second else "",
    bridgedAtMs = nowMs,
    mirrorsToStop = (mirrorsToStop + clean(originOperatorUrl) + secondOperatorUrl)
        .filter { it.isNotEmpty() && (second.isEmpty() || (it != first && it != second)) }.distinct(),
)

internal fun AndroidHaydnBetaController.saveServers(group: String, change: (ConversationCryptoMeta) -> ConversationCryptoMeta) {
    val meta = bundle.conversationMeta[group] ?: return
    val next = change(meta)
    if (next != meta) commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (group to next)))
}

/** Saves the [move] in one step with the message about it, which goes out next, by way of the new servers. */
private suspend fun AndroidHaydnBetaController.tellAboutServers(group: String, move: (ConversationCryptoMeta) -> ConversationCryptoMeta) {
    val meta = bundle.conversationMeta.getValue(group)
    val moved = move(meta)
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.ChatServers(listOf(moved.originOperatorUrl, moved.secondOperatorUrl).filter { it.isNotEmpty() }, moved.serversRevision),
    )
    enqueueAndTransmitControlEvent(meta, event, now = false) {
        it.copy(conversationMeta = it.conversationMeta + (group to move(it.conversationMeta.getValue(group))))
    }
}

/**
 * What the chat's owner said about its servers. Anything else, and anything older, changes nothing.
 * The owner alone can't make this phone contact a server that [mayContact] doesn't allow, or two together that it [mayUse]
 * only one by one. The chat then stays on the others, and the user is asked.
 */
internal fun ConversationCryptoMeta.withServersFrom(
    event: EventKind.ChatServers,
    testBuild: Boolean,
    mayUse: (String, String) -> Boolean = { _, _ -> true },
    mayContact: (String) -> Boolean,
): ConversationCryptoMeta {
    if (isOwner || event.revision <= serversRevision) return this
    val servers = event.servers.map { canonicalizeOperatorOriginUrl(it, allowLanHttp = testBuild)?.let(::clean) ?: return this }
    if (servers.size !in 1..2 || servers.distinct().size != servers.size) return this
    val reachable = servers.filter(mayContact)
    // The first one is enough to go on.
    val allowed = if (reachable.size == 2 && !mayUse(reachable[0], reachable[1])) reachable.take(1) else reachable
    val next = if (allowed.isEmpty()) this else onServers(allowed)
    return next.copy(serversRevision = event.revision, offeredServers = if (allowed == servers) emptyList() else servers)
}

private fun ConversationCryptoMeta.onServers(servers: List<String>) =
    copy(originOperatorUrl = servers[0], secondOperatorUrl = servers.getOrElse(1) { "" }, leftServers = leavingFor(servers, PlatformCrypto.nowEpochMillis()))

internal fun ConversationCryptoMeta.withServersOf(other: ConversationCryptoMeta) = copy(
    originOperatorUrl = other.originOperatorUrl,
    secondOperatorUrl = other.secondOperatorUrl,
    serversRevision = other.serversRevision,
    offeredServers = other.offeredServers,
    leftServers = other.leftServers,
    quilibrium = other.quilibrium,
)

/** The server that the user is asked about, if there is one. */
internal fun AndroidHaydnBetaController.offeredServerIn(meta: ConversationCryptoMeta): String =
    meta.offeredServers.firstOrNull { !mayContact(it) } ?: meta.offeredServers.getOrNull(1).orEmpty()

internal fun AndroidHaydnBetaController.mayUseTogether(one: String, other: String): Boolean = serverChoice.keeping(one, other) != Pairing.NEVER

/** Whether [server] already knows this phone, or won't see its IP address. */
internal fun AndroidHaydnBetaController.mayContact(server: String): Boolean {
    val app = bundle.appState
    return clean(server) in app.relayUrls.map(::clean) + bundle.chatServers() + bundle.allowedBoxServers || app.socks5ProxyAddress.isNotBlank() ||
        OhttpRoutingPolicy.resolveGatewaysForTarget(server, app.relayUrls).isNotEmpty()
}

internal fun AndroidHaydnBetaController.useOfferedServerLocked(conversationId: String) {
    if (conversationId in bundle.smallGroups) {
        return commitBundle(bundle.copy(allowedBoxServers = bundle.allowedBoxServers + bundle.boxServers(conversationId)))
    }
    val meta = requireNotNull(bundle.conversationMeta[conversationId]) { "Chat not found" }
    if (meta.offeredServers.isEmpty()) return
    val moved = meta.onServers(meta.offeredServers).copy(offeredServers = emptyList())
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + (conversationId to moved),
            appState = bundle.appState.copy(
                conversations = bundle.appState.conversations.map { if (it.id == conversationId) it.copy(offeredServer = "") else it },
            ),
        ),
    )
}

internal suspend fun AndroidHaydnBetaController.setMirror(
    server: String, group: String, peer: String? = null, key: String = "", members: List<String> = emptyList(),
) {
    val body = JSONObject().apply { if (peer != null) put("peer", peer).put("key", key).put("members", JSONArray(members)) }
        .toString().toByteArray(Charsets.UTF_8)
    val target = "/v1/delivery/groups/$group/mirror"
    relayClientForChat(server).putMirror(server, target, body, proofSigner("PUT", target, body))
}

/** Opens the owner's keys of a chat that this phone started. */
internal suspend fun <T> AndroidHaydnBetaController.withChatOwner(meta: ConversationCryptoMeta, use: suspend (CoppiceOwner) -> T): T {
    val nameFile = File(CoppiceStorage.directory(appContext, "haydn.owner.${meta.groupIdHex}"), "owner.ns")
    check(nameFile.exists()) { "This phone doesn't have the owner's keys of this chat" }
    val namespace = nameFile.readText().trim()
    val config = JSONObject().put("version", 1)
        .put("path", File(CoppiceStorage.directory(appContext, namespace), "owner.sqlite").absolutePath)
        .put("namespace", namespace).put("approval_mode", "journal").put("mode", JSONObject().put("kind", "existing"))
        .toString().toByteArray(Charsets.UTF_8)
    // Only one at a time may use this store, and an open chat holds it.
    closeCachedEndpoint()
    return sdkRoom.use("owner", make = { CoppiceOwner.open(config, keyStoreFor(namespace), strictOwnerPolicy(meta.groupIdHex)) }) { use(it) }
}

/** Who can write in a chat, for anything that delivers it. */
internal fun AndroidHaydnBetaController.deliverySetup(owner: CoppiceOwner): ByteArray =
    decodeOk(owner.call("""{"op":"group_setup"}""".toByteArray())).getString("delivery").hexToBytes()

private suspend fun AndroidHaydnBetaController.registerOnServer(meta: ConversationCryptoMeta, server: String) {
    withChatOwner(meta) { owner ->
        val delivery = deliverySetup(owner)
        val digest = PlatformCrypto.sha256(delivery)
        val binding = bindOwnerAnchor(meta.groupIdHex, meta.ownerPublicKeyHex, digest, PlatformCrypto.nowEpochMillis() / 1000L + 300L)
        relayClientForChat(server).registerDeliveryGroup(
            delivery,
            Base64.encodeToString(binding.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
            ownerGroupSigForOrigin = { origin -> signOwnerGroupRegistrationDoc(owner, origin, bundle.mySide(meta), digest) },
            proofForOp = proofSigner("POST", "/v1/delivery/groups", delivery, meta.me),
            strictOperatorUrl = server,
        )
    }
}

/** Its messages are deleted there. */
internal suspend fun AndroidHaydnBetaController.closeChatOn(server: String, group: String) {
    val target = "/v1/delivery/groups/$group/close"
    relayClientForChat(server).closeChats(server, target, proofSigner("POST", target))
}
