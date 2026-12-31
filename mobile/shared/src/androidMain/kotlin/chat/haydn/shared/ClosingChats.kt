package chat.haydn.shared

import java.io.File
import kotlinx.coroutines.CancellationException
import org.coppice.client.CoppiceKeyStore

/*
 * A server keeps a chat until its owner closes it there (`close_group` in haydn-nodes). This phone does that for chats
 * that were archived. Nothing waits for it. A server that doesn't answer is asked again later.
 */

private const val TRY_AGAIN_MS = 10 * 60_000L
private const val MOST_ATTEMPTS = 8
private val GROUP_ID = Regex("[0-9a-f]{64}")

private fun clean(url: String) = url.trim().trimEnd('/')

private fun ConversationCryptoMeta.servers() = listOf(originOperatorUrl, secondOperatorUrl).map(::clean).filter { it.isNotEmpty() }.distinct()

/** By server, the archived chats of this account that it still keeps. */
internal fun PersistedBetaBundle.archivedChatsToClose(): Map<String, List<String>> =
    appState.conversations.filter { it.isReadOnlyArchive }.mapNotNull { conversationMeta[it.id] }.filter { it.isOwner }
        .flatMap { chat -> (chat.servers() - chat.closedOn.toSet()).map { it to chat.groupIdHex } }
        .groupBy({ it.first }, { it.second })

/** After a restore that removed the other devices. */
internal fun PersistedBetaBundle.withOtherDevicesRemoved() = copy(
    appState = appState.copy(removalNotConfirmedBy = serversWithOwnRecord()),
)

internal suspend fun AndroidHaydnBetaController.closeArchivedChats() {
    val archived = bundle.archivedChatsToClose()
    for ((server, chats) in archived) {
        val now = PlatformCrypto.nowEpochMillis()
        if (now < (closeRetryAtMs[server] ?: 0L) || serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(server)) || !mayContact(server)) continue
        try {
            closeOn(server, chats)
            closeRetryAtMs.remove(server)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            closeRetryAtMs[server] = now + TRY_AGAIN_MS
        }
    }
}

/** Where [name] keeps its things, if it has any. Asking CoppiceStorage for a folder would make it. */
internal fun AndroidHaydnBetaController.stateFolder(name: String): File? =
    File(File(appContext.noBackupFilesDir.canonicalFile, "coppice-state"), PlatformCrypto.sha256(name.toByteArray()).toHexLower()).takeIf { it.isDirectory }

/**
 * Erases what the old chats left on this phone: a restore can't open them, and they would stay for good. Returns those of which
 * something is still there.
 */
internal fun AndroidHaydnBetaController.eraseKeysOfOldChats(groups: Collection<String>): Set<String> {
    val inUse = bundle.conversationMeta.keys + bundle.pendingGroupRegistrations.values.map { it.groupIdHex }
    val left = LinkedHashSet<String>()
    fun erase(group: String, name: String) {
        val folder = stateFolder(name) ?: return
        // Android's keystore sometimes fails for a moment, and nothing comes back here later.
        repeat(3) {
            val erased = runCatching {
                invalidateCachedKeyStore(name)
                CoppiceKeyStore.eraseNamespace(appContext, name)
                folder.deleteRecursively()
            }
            if (erased.getOrDefault(false)) return
        }
        left += group
    }
    for (group in groups.filter { GROUP_ID.matches(it) && it !in inUse }) {
        for (attempt in 0..MOST_ATTEMPTS) {
            erase(group, endpointNs(group, attempt))
            erase(group, bootstrapNs(group, attempt))
        }
        val owner = "haydn.owner.$group"
        stateFolder(owner)?.let { File(it, "owner.ns") }?.takeIf { it.exists() }?.readText()?.trim()
            ?.takeIf { it.startsWith("haydn.owner.") }?.let { erase(group, it) }
        // It says where the rest is, so it goes last.
        if (group !in left) erase(group, owner)
    }
    return left
}

private suspend fun AndroidHaydnBetaController.closeOn(server: String, archived: List<String>) {
    val relay = relayClientFor(listOf(server), through = bundle.appState.relayUrls)
    for (chat in archived) "/v1/delivery/groups/$chat/close".let { relay.closeChats(server, it, proofSigner("POST", it)) }
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta + archived.mapNotNull(bundle.conversationMeta::get)
                .associate { it.groupIdHex to it.copy(closedOn = it.closedOn + server) },
        ),
    )
}
