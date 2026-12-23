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

/** Whether this phone still has to add or remove the second server of a chat. */
internal fun AndroidHaydnBetaController.secondServerIsOff(meta: ConversationCryptoMeta): Boolean {
    if (!meta.isOwner || !meta.enrollmentComplete || !meta.joinerFinalizedAcked || meta.originOperatorUrl.isBlank()) return false
    if (bundle.appState.conversations.any { it.id == meta.groupIdHex && it.isReadOnlyArchive }) return false
    if (PlatformCrypto.nowEpochMillis() < (secondServerRetryAtMs[meta.groupIdHex] ?: 0L)) return false
    if (!bundle.appState.keepChatsOnTwoServers) return meta.secondOperatorUrl.isNotEmpty()
    return !meta.secondServerReady && (meta.secondOperatorUrl.isNotEmpty() ||
        secondServerFor(meta) != null)
}

private fun AndroidHaydnBetaController.secondServerFor(meta: ConversationCryptoMeta): String? {
    val refused = refusedSecondServers[meta.groupIdHex].orEmpty()
    return chooseSecondServer(meta.groupIdHex, meta.originOperatorUrl, bundle.appState.relayUrls.filter { clean(it) !in refused }, serverList)
}

/** Adds or removes the second server. If that fails, the chat goes on with one, and this is tried again later. */
internal suspend fun AndroidHaydnBetaController.settleSecondServer(meta: ConversationCryptoMeta) {
    try {
        if (bundle.appState.keepChatsOnTwoServers) addSecondServer(meta) else removeSecondServer(meta)
        secondServerRetryAtMs.remove(meta.groupIdHex)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val pause = when {
            bundle.appState.keepChatsOnTwoServers && bundle.conversationMeta[meta.groupIdHex]?.secondOperatorUrl == "" && secondServerFor(meta) != null -> 0L
            e is MirrorRefusedException -> TRY_AGAIN_LATER_MS
            else -> TRY_AGAIN_MS
        }
        // After that, all of them get another chance.
        if (pause > 0L) refusedSecondServers.remove(meta.groupIdHex)
        secondServerRetryAtMs[meta.groupIdHex] = PlatformCrypto.nowEpochMillis() + pause
    }
}

internal class MirrorRefusedException(code: Int) : IOException("This server doesn't keep chats together with others (HTTP $code)")

private suspend fun AndroidHaydnBetaController.addSecondServer(meta: ConversationCryptoMeta) {
    val group = meta.groupIdHex
    val first = clean(meta.originOperatorUrl)
    // Saved first, so a second try uses the same server and key.
    val second = meta.secondOperatorUrl.ifEmpty { secondServerFor(meta) ?: return }
    val key = meta.mirrorKeyHex.ifEmpty { PlatformCrypto.randomBytes(32).toHexLower() }
    saveSecondServer(group) { it.copy(secondOperatorUrl = second, mirrorKeyHex = key) }
    val members = listOf(meta.peerAccountIdHex)
    try {
        shareAccountWithChatServer(second)
        registerOnServer(meta, second)
        // This one first: the other then finds it ready.
        setMirror(second, group, peer = first, key = key, members = members)
    } catch (e: IOException) {
        // Perhaps another one of the user's servers takes it.
        refusedSecondServers.compute(group) { _, before -> before.orEmpty() + second }
        saveSecondServer(group) { it.copy(secondOperatorUrl = "", mirrorKeyHex = "") }
        throw e
    }
    setMirror(first, group, peer = second, key = key, members = members)
    tellAboutServers(group, listOf(first, second))
    saveSecondServer(group) { it.copy(secondServerReady = true) }
}

private suspend fun AndroidHaydnBetaController.removeSecondServer(meta: ConversationCryptoMeta) {
    tellAboutServers(meta.groupIdHex, listOf(clean(meta.originOperatorUrl)))
    // Both are asked, also when one of them doesn't answer.
    listOf(meta.originOperatorUrl, meta.secondOperatorUrl).map { server -> runCatching { setMirror(clean(server), meta.groupIdHex) } }
        .forEach { it.getOrThrow() }
    saveSecondServer(meta.groupIdHex) { it.copy(secondOperatorUrl = "", mirrorKeyHex = "", secondServerReady = false) }
}

private fun AndroidHaydnBetaController.saveSecondServer(group: String, change: (ConversationCryptoMeta) -> ConversationCryptoMeta) {
    val meta = bundle.conversationMeta[group] ?: return
    commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (group to change(meta))))
}

private suspend fun AndroidHaydnBetaController.tellAboutServers(group: String, servers: List<String>) {
    ensureConversationAuthorizedForSend(group)
    val event = HaydnEvent(
        eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(),
        createdAtMs = PlatformCrypto.nowEpochMillis(),
        kind = EventKind.ChatServers(servers),
    )
    enqueueAndTransmitControlEvent(bundle.conversationMeta.getValue(group), event)
}

/** What the chat's owner said about its servers. Anything else is ignored. */
internal fun AndroidHaydnBetaController.secondServerFrom(event: EventKind.ChatServers, meta: ConversationCryptoMeta): String? {
    if (meta.isOwner) return null
    val servers = event.servers.map { canonicalizeOperatorOriginUrl(it, allowLanHttp = testBuild)?.let(::clean) ?: return null }
    if (servers.firstOrNull() != clean(meta.originOperatorUrl) || servers.size > 2) return null
    return servers.getOrNull(1).orEmpty().takeIf { it != servers.first() }
}

private suspend fun AndroidHaydnBetaController.setMirror(
    server: String, group: String, peer: String? = null, key: String = "", members: List<String> = emptyList(),
) {
    val body = JSONObject().apply { if (peer != null) put("peer", peer).put("key", key).put("members", JSONArray(members)) }
        .toString().toByteArray(Charsets.UTF_8)
    val target = "/v1/delivery/groups/$group/mirror"
    relayClientForChat(server).putMirror(server, target, body, proofSigner("PUT", target, body))
}

private suspend fun AndroidHaydnBetaController.registerOnServer(meta: ConversationCryptoMeta, server: String) {
    val nameFile = File(CoppiceStorage.directory(appContext, "haydn.owner.${meta.groupIdHex}"), "owner.ns")
    check(nameFile.exists()) { "This phone doesn't have the owner's keys of this chat" }
    val namespace = nameFile.readText().trim()
    val config = JSONObject().put("version", 1)
        .put("path", File(CoppiceStorage.directory(appContext, namespace), "owner.sqlite").absolutePath)
        .put("namespace", namespace).put("approval_mode", "journal").put("mode", JSONObject().put("kind", "existing"))
        .toString().toByteArray(Charsets.UTF_8)
    // Only one at a time may use this store, and an open chat holds it.
    closeCachedEndpoint()
    CoppiceOwner.open(config, keyStoreFor(namespace), strictOwnerPolicy(meta.groupIdHex)).use { owner ->
        val delivery = decodeOk(owner.call("""{"op":"group_setup"}""".toByteArray())).getString("delivery").hexToBytes()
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
