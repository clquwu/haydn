package chat.haydn.shared

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.coppice.client.CoppiceKeyStore

/*
 * A server keeps a chat until its owner closes it there (`close_group` in haydn-nodes). This phone does that for chats
 * that were archived, and after a restore that removed the other devices for all the old ones: nobody has their keys.
 * Nothing waits for it. A server that doesn't answer, or is too old to know the request, is asked again later.
 */

private const val TRY_AGAIN_MS = 10 * 60_000L
private const val TRY_AGAIN_LATER_MS = 24 * 3_600_000L
private const val ALL_CHATS = ""
private const val MOST_ATTEMPTS = 8
private val GROUP_ID = Regex("[0-9a-f]{64}")

internal class UnknownRequestException : IOException("This server has an older version")

private fun clean(url: String) = url.trim().trimEnd('/')

private fun ConversationCryptoMeta.servers() = listOf(originOperatorUrl, secondOperatorUrl).map(::clean).filter { it.isNotEmpty() }.distinct()

/** By server, the archived chats of this account that it still keeps. */
internal fun PersistedBetaBundle.archivedChatsToClose(): Map<String, List<String>> =
    appState.conversations.filter { it.isReadOnlyArchive }.mapNotNull { conversationMeta[it.id] }.filter { it.isOwner }
        .flatMap { chat -> (chat.servers() - chat.closedOn.toSet()).map { it to chat.groupIdHex } }
        .groupBy({ it.first }, { it.second })

/** After a restore that removed the other devices. */
internal fun PersistedBetaBundle.withOtherDevicesRemoved() = copy(
    oldChatsToClose = appState.relayUrls.associate { clean(it) to listOf(ALL_CHATS) },
    othersRemovedByRestore = true,
    appState = appState.copy(removalNotConfirmedBy = serversWithOwnRecord()),
)

/** Adds the chats that the backup names. Other people's servers are only asked about those. */
internal fun PersistedBetaBundle.withOldChats(contacts: List<RecoveryContactEntry>): Map<String, List<String>> {
    // The user's own servers can be done before the contact list of another one arrives.
    val moreCanCome = othersRemovedByRestore && directoryUnchecked.isNotEmpty()
    if (oldChatsToClose.isEmpty() && !moreCanCome) return oldChatsToClose
    val old = oldOwnChatsIn(contacts)
    return (old.values + oldChatsToClose.keys).distinct().associateWith { server ->
        val before = oldChatsToClose[server].orEmpty()
        // The list doesn't say which other server a chat was on too. That was always one of the user's own.
        val named = if (ALL_CHATS in before) old.keys else old.filterValues { it == server }.keys
        (before + named).distinct()
    }
}

/** With their server. Read again later, the backup also names chats that were made since. */
internal fun PersistedBetaBundle.oldOwnChatsIn(contacts: List<RecoveryContactEntry>): Map<String, String> =
    contacts.filter { it.isOwner && it.conversationId !in conversationMeta && it.originOperatorUrl.isNotBlank() && GROUP_ID.matches(it.conversationId) }
        .associate { it.conversationId to clean(it.originOperatorUrl) }

internal fun PersistedBetaBundle.withOldChatsClosedOn(server: String): PersistedBetaBundle {
    val closed = oldChatsToClose[server].orEmpty().toSet()
    return copy(oldChatsToClose = oldChatsToClose - server, oldOwnChats = oldOwnChats.filterNot { (chat, first) -> first == server && chat in closed })
}

/** What to ask [server] to close. All at once only while it has no new chat of this account, which that would close too. */
internal fun PersistedBetaBundle.closeTargets(server: String, archived: List<String>): List<String> {
    val old = oldChatsToClose[server].orEmpty()
    val all = ALL_CHATS in old && !hasOwnChatOn(server)
    val named = if (all) archived else old.filter { it != ALL_CHATS } + archived
    return listOfNotNull("/v1/delivery/groups/close".takeIf { all }) + named.distinct().map { "/v1/delivery/groups/$it/close" }
}

private fun PersistedBetaBundle.hasOwnChatOn(server: String): Boolean =
    conversationMeta.values.any { it.isOwner && server in it.servers() } ||
        pendingGroupRegistrations.values.any { clean(it.originOperatorUrl) == server }

internal suspend fun AndroidHaydnBetaController.closeOldChats() {
    val archived = bundle.archivedChatsToClose()
    for (server in archived.keys + bundle.oldChatsToClose.keys) {
        val now = PlatformCrypto.nowEpochMillis()
        if (now < (closeRetryAtMs[server] ?: 0L) || serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(server)) || !mayContact(server)) continue
        try {
            closeOn(server, archived[server].orEmpty())
            closeRetryAtMs.remove(server)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            closeRetryAtMs[server] = now + if (e is UnknownRequestException) TRY_AGAIN_LATER_MS else TRY_AGAIN_MS
        }
    }
}

/** Erases what the old chats left on this phone: a restore can't open them, and they would stay for good. */
internal fun AndroidHaydnBetaController.eraseKeysOfOldChats(groups: Collection<String>) {
    val inUse = bundle.conversationMeta.keys + bundle.pendingGroupRegistrations.values.map { it.groupIdHex }
    val state = File(appContext.noBackupFilesDir.canonicalFile, "coppice-state")
    // Asking CoppiceStorage for a folder would make it.
    fun folder(name: String) = File(state, PlatformCrypto.sha256(name.toByteArray()).toHexLower()).takeIf { it.isDirectory }
    fun erase(name: String) {
        val folder = folder(name) ?: return
        // Android's keystore sometimes fails for a moment, and nothing comes back here later.
        repeat(3) {
            val erased = runCatching {
                invalidateCachedKeyStore(name)
                CoppiceKeyStore.eraseNamespace(appContext, name)
                folder.deleteRecursively()
            }
            if (erased.getOrDefault(false)) return
        }
    }
    for (group in groups.filter { GROUP_ID.matches(it) && it !in inUse }) {
        for (attempt in 0..MOST_ATTEMPTS) {
            erase(endpointNs(group, attempt))
            erase(bootstrapNs(group, attempt))
        }
        val owner = "haydn.owner.$group"
        folder(owner)?.let { File(it, "owner.ns") }?.takeIf { it.exists() }?.readText()?.trim()
            ?.takeIf { it.startsWith("haydn.owner.") }?.let(::erase)
        erase(owner)
    }
}

private suspend fun AndroidHaydnBetaController.closeOn(server: String, archived: List<String>) {
    val relay = relayClientFor(listOf(server), through = bundle.appState.relayUrls)
    shareAccountWithChatServer(server)
    for (target in bundle.closeTargets(server, archived)) relay.closeChats(server, target, proofSigner("POST", target))
    commitBundle(
        bundle.withOldChatsClosedOn(server).copy(
            conversationMeta = bundle.conversationMeta + archived.mapNotNull(bundle.conversationMeta::get)
                .associate { it.groupIdHex to it.copy(closedOn = it.closedOn + server) },
        ),
    )
}
