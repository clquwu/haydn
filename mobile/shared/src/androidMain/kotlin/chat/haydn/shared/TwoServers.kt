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
/** For servers that are too old, or may not contact each other. */
private const val TRY_AGAIN_LATER_MS = 24 * 3_600_000L

private fun clean(url: String) = url.trim().trimEnd('/')

/** One of [own], best from another operator. Chats are spread over the ones that are equally good. */
internal fun chooseSecondServer(groupIdHex: String, first: String, own: List<String>, list: ServerList?): String? {
    val others = own.map(::clean).filter { it.isNotEmpty() && it != clean(first) }.distinct()
        .sortedBy { PlatformCrypto.sha256("$groupIdHex|$it".toByteArray()).toHexLower() }
    return (list?.othersFirst(clean(first), others) ?: others).firstOrNull()
}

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
    return meta.inboxServers { serverOutages.skip(OhttpRoutingPolicy.normalizeOrigin(it), now) }
}

/** Where a new invite can go, and with it the chat. The order differs from invite to invite, with servers that are down last. */
internal fun serversForInvite(token: String, own: List<String>, isDown: (String) -> Boolean): List<String> =
    own.map(::clean).filter { it.isNotEmpty() }.distinct()
        .sortedBy { PlatformCrypto.sha256("$token|$it".toByteArray()).toHexLower() }.sortedBy(isDown)

/** Returns the server that took it. With [server], only that one is asked. */
internal suspend fun AndroidHaydnBetaController.publishInvite(token: String, body: ByteArray, server: String?): String {
    val proof = proofSigner("POST", "/v1/invites", body)
    if (server != null) return relayClient().createInvite(body, proof, strictOperatorUrl = server)
    var error: IOException? = null
    for (candidate in serversForInvite(token, bundle.appState.relayUrls) { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }) {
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

private class ChatPair(val first: String, val second: String)

/** Remembers since when a server is down, also after a restart of the app. Called once in a full sync. */
internal fun AndroidHaydnBetaController.noteServersThatAreDown() {
    val now = PlatformCrypto.nowEpochMillis()
    val down = (bundle.appState.relayUrls + bundle.chatServers()).map(::clean).distinct()
        .filter { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }
        .associateWith { bundle.serversDownSinceMs[it] ?: now } + bundle.serversDownSinceMs.filterValues { it == REMOVED_BY_USER }
    if (down != bundle.serversDownSinceMs) commitBundle(bundle.copy(serversDownSinceMs = down))
}

/** Gone for good, or the user took it off the list. */
internal fun AndroidHaydnBetaController.isGivenUp(server: String): Boolean =
    bundle.serversDownSinceMs[server]?.let { PlatformCrypto.nowEpochMillis() - it > GIVE_UP_AFTER_MS } == true

/** Where this chat should be. The owner decides, and changes as little as possible. */
private fun AndroidHaydnBetaController.wantedServers(meta: ConversationCryptoMeta): ChatPair {
    val (first, second) = clean(meta.originOperatorUrl) to meta.secondOperatorUrl
    val kept = when {
        !isGivenUp(first) -> first
        second.isNotEmpty() && !isGivenUp(second) -> second
        // Nobody could be told about a new place.
        else -> first
    }
    if (!bundle.appState.keepChatsOnTwoServers) return ChatPair(kept, "")
    val other = listOf(first, second).firstOrNull { it.isNotEmpty() && it != kept && !isGivenUp(it) }
    return ChatPair(kept, other ?: secondServerFor(meta, kept).orEmpty())
}

private fun AndroidHaydnBetaController.secondServerFor(meta: ConversationCryptoMeta, first: String): String? {
    val refused = refusedSecondServers[meta.groupIdHex].orEmpty()
    return chooseSecondServer(meta.groupIdHex, first, bundle.appState.relayUrls.filter { clean(it) !in refused && !isGivenUp(clean(it)) }, serverList)
}

/** Whether this phone, as the chat's owner, still has to add, replace or remove a server. */
internal fun AndroidHaydnBetaController.serversNeedWork(meta: ConversationCryptoMeta): Boolean {
    if (!meta.isOwner || !meta.enrollmentComplete || !meta.joinerFinalizedAcked || meta.originOperatorUrl.isBlank()) return false
    if (bundle.appState.conversations.any { it.id == meta.groupIdHex && it.isReadOnlyArchive }) return false
    if (PlatformCrypto.nowEpochMillis() < (secondServerRetryAtMs[meta.groupIdHex] ?: 0L)) return false
    return meta.mirrorsToStop.isNotEmpty() || mustMove(meta, wantedServers(meta))
}

private fun AndroidHaydnBetaController.mustMove(meta: ConversationCryptoMeta, wanted: ChatPair): Boolean =
    wanted.first != clean(meta.originOperatorUrl) || wanted.second != meta.secondOperatorUrl ||
        (wanted.second.isNotEmpty() && (!meta.secondServerReady || meta.groupIdHex in chatsLostByServer))

/** If that fails, the chat goes on as it is, and this is tried again later. */
internal suspend fun AndroidHaydnBetaController.settleServers(meta: ConversationCryptoMeta) {
    val group = meta.groupIdHex
    val wanted = wantedServers(meta)
    try {
        if (mustMove(meta, wanted)) {
            if (wanted.second.isEmpty()) tellAboutServers(group) { it.movedTo(wanted.first) } else keepOnTwo(meta, wanted)
        }
        chatsLostByServer.remove(group)
        stopMirrors(group)
        secondServerRetryAtMs.remove(group)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Debug builds only. Never an account ID.
        if (isDebuggableBuild()) android.util.Log.w("HaydnServers", "a chat stays on its servers for now: ${e.javaClass.simpleName}: ${e.message}")
        val next = wantedServers(bundle.conversationMeta[group] ?: return).second
        val pause = when {
            next.isNotEmpty() && next != wanted.second -> 0L
            e is MirrorRefusedException -> TRY_AGAIN_LATER_MS
            else -> TRY_AGAIN_MS
        }
        // After that, all of them get another chance.
        if (pause > 0L) refusedSecondServers.remove(group)
        secondServerRetryAtMs[group] = PlatformCrypto.nowEpochMillis() + pause
    }
}

internal class MirrorRefusedException(code: Int) : IOException("This server doesn't keep chats together with others (HTTP $code)")

private suspend fun AndroidHaydnBetaController.keepOnTwo(meta: ConversationCryptoMeta, wanted: ChatPair) {
    val group = meta.groupIdHex
    val same = wanted.first == clean(meta.originOperatorUrl) && wanted.second == meta.secondOperatorUrl
    // Should the answer of a server get lost, this phone still knows that it has to be told to stop.
    saveServers(group) { it.movingTo(wanted.first, wanted.second) }
    // A pair that stays together keeps its key.
    val key = meta.mirrorKeyHex.takeIf { same && it.isNotEmpty() } ?: PlatformCrypto.randomBytes(32).toHexLower()
    val members = listOf(meta.peerAccountIdHex)
    try {
        shareAccountWithChatServer(wanted.second)
        registerOnServer(meta, wanted.second)
        // This one first: the other then finds it ready.
        setMirror(wanted.second, group, peer = wanted.first, key = key, members = members)
    } catch (e: IOException) {
        // Perhaps another one of the user's servers takes it.
        refusedSecondServers.compute(group) { _, before -> before.orEmpty() + wanted.second }
        throw e
    }
    // After a restore a server may have forgotten the chat.
    if (group in chatsLostByServer) registerOnServer(meta, wanted.first)
    setMirror(wanted.first, group, peer = wanted.second, key = key, members = members)
    tellAboutServers(group) { it.movedTo(wanted.first, wanted.second, key) }
}

/** Before the servers hear about it. [movedTo] says that all is done. Until then it isn't, or all of them have to stop again. */
internal fun ConversationCryptoMeta.movingTo(first: String, second: String) = copy(
    secondServerReady = false,
    mirrorsToStop = (mirrorsToStop + first + second).distinct(),
)

/** The servers this chat leaves, and the one that no longer has a second beside it, still have to be told. */
internal fun ConversationCryptoMeta.movedTo(first: String, second: String = "", key: String = "") = copy(
    originOperatorUrl = first,
    secondOperatorUrl = second,
    mirrorKeyHex = key,
    secondServerReady = second.isNotEmpty(),
    serversRevision = serversRevision + 1,
    mirrorsToStop = (mirrorsToStop + clean(originOperatorUrl) + secondOperatorUrl)
        .filter { it.isNotEmpty() && (second.isEmpty() || (it != first && it != second)) }.distinct(),
)

/** One that doesn't answer is asked again later, until it is given up. */
private suspend fun AndroidHaydnBetaController.stopMirrors(group: String) {
    var error: Exception? = null
    for (server in bundle.conversationMeta[group]?.mirrorsToStop.orEmpty()) {
        try {
            shareAccountWithChatServer(server)
            setMirror(server, group)
        } catch (_: MirrorRefusedException) {
            // It doesn't have this chat, or never kept chats together with others.
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isGivenUp(server)) {
                error = e
                continue
            }
        }
        saveServers(group) { it.copy(mirrorsToStop = it.mirrorsToStop - server) }
    }
    error?.let { throw it }
}

private fun AndroidHaydnBetaController.saveServers(group: String, change: (ConversationCryptoMeta) -> ConversationCryptoMeta) {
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
 * The owner alone can't make this phone contact a server that [mayContact] doesn't allow. The chat then stays on the
 * others, and the user is asked.
 */
internal fun ConversationCryptoMeta.withServersFrom(
    event: EventKind.ChatServers,
    testBuild: Boolean,
    mayContact: (String) -> Boolean,
): ConversationCryptoMeta {
    if (isOwner || event.revision <= serversRevision) return this
    val servers = event.servers.map { canonicalizeOperatorOriginUrl(it, allowLanHttp = testBuild)?.let(::clean) ?: return this }
    if (servers.size !in 1..2 || servers.distinct().size != servers.size) return this
    val allowed = servers.filter(mayContact)
    val next = if (allowed.isEmpty()) this else onServers(allowed)
    return next.copy(serversRevision = event.revision, offeredServers = if (allowed == servers) emptyList() else servers)
}

private fun ConversationCryptoMeta.onServers(servers: List<String>) =
    copy(originOperatorUrl = servers[0], secondOperatorUrl = servers.getOrElse(1) { "" })

internal fun ConversationCryptoMeta.withServersOf(other: ConversationCryptoMeta) = copy(
    originOperatorUrl = other.originOperatorUrl,
    secondOperatorUrl = other.secondOperatorUrl,
    serversRevision = other.serversRevision,
    offeredServers = other.offeredServers,
    quilibrium = other.quilibrium,
)

/** Whether [server] already knows this phone, or won't see its IP address. */
internal fun AndroidHaydnBetaController.mayContact(server: String): Boolean {
    val app = bundle.appState
    return clean(server) in app.relayUrls.map(::clean) + bundle.chatServers() || app.socks5ProxyAddress.isNotBlank() ||
        OhttpRoutingPolicy.resolveGatewaysForTarget(server, app.relayUrls, app.ohttpGatewayUrl).isNotEmpty()
}

internal fun AndroidHaydnBetaController.useOfferedServerLocked(conversationId: String) {
    if (conversationId in bundle.smallGroups) {
        val server = bundle.serverOfMember(conversationId)
        val agreed = bundle.groupIntroductions.mapValues { (_, it) -> if (it.otherServer == server) it.copy(agreed = true) else it }
        return commitBundle(bundle.copy(groupIntroductions = agreed))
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

private suspend fun AndroidHaydnBetaController.setMirror(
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
    return CoppiceOwner.open(config, keyStoreFor(namespace), strictOwnerPolicy(meta.groupIdHex)).use { use(it) }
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
            ownerGroupSigForOrigin = { origin -> signOwnerGroupRegistrationDoc(owner, origin, bundle.appState.meAccountIdHex, digest) },
            proofForOp = proofSigner("POST", "/v1/delivery/groups", delivery),
            strictOperatorUrl = server,
        )
    }
}

/** The server of a group's member that this phone would have to use to reach them, if the user didn't agree to it yet. */
internal fun PersistedBetaBundle.serverOfMember(groupIdHex: String): String =
    groupIntroductions.values.firstOrNull { it.waitsForYes && it.groupIdHex == groupIdHex }?.otherServer.orEmpty()
