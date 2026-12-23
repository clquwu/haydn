package chat.haydn.shared

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/** True once every chat with this person was closed because they deleted their account. */
internal fun AndroidHaydnBetaController.isDeletedContact(accountIdHex: String): Boolean {
    val chats = bundle.conversationMeta.filterValues { it.peerAccountIdHex == accountIdHex }.keys
    val closed = bundle.appState.conversations.filter { it.archiveDividerNote == HaydnErrorCopy.CONTACT_DELETED }.map { it.id }.toSet()
    return chats.isNotEmpty() && closed.containsAll(chats)
}

/**
 * One of the servers said that this person deleted their account. It counts once every server of the chats with them says
 * so or never had it, because a closed chat never opens again. One that has been gone for days isn't waited for. The
 * user's other servers don't count: they may only have it because this phone copied it there.
 */
internal suspend fun AndroidHaydnBetaController.noteDeletedContact(accountIdHex: String): Boolean {
    if (isDeletedContact(accountIdHex)) return true
    val chats = bundle.conversationMeta.filterValues { it.peerAccountIdHex == accountIdHex }
    val servers = chats.values.flatMap { listOf(it.originOperatorUrl, it.secondOperatorUrl) }.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    if (!saysAccountDeleted(servers.filterNot(::isGivenUp).map { relayClientForChat(it).accountStatus(it, accountIdHex) })) return false
    liveFencedConversations += chats.keys
    if (cachedEndpointKey?.groupIdHex in chats) closeCachedEndpoint()
    val app = bundle.appState
    commitBundle(
        bundle.copy(
            conversationMeta = bundle.conversationMeta.mapValues { (id, meta) -> if (id in chats) meta.copy(egressFenced = true) else meta },
            outboxDrafts = bundle.outboxDrafts.mapValues { (id, drafts) ->
                if (id !in chats) drafts
                else drafts.map { if (it.status == "queued" || it.status == "prepared") it.copy(status = "quarantined", quarantineReason = HaydnErrorCopy.CONTACT_DELETED) else it }
            },
            appState = app.copy(conversations = app.conversations.map { if (it.id in chats) it.withDeletedContact() else it }),
        ),
    )
    // Nobody can change who is in their groups any more.
    bundle.smallGroups.values.filter { it.ownerAccountIdHex == accountIdHex }.forEach { markSmallGroupOwnerLostReadOnly(it.groupIdHex) }
    return true
}

/** Every relay that has something of this account, as far as this phone knows. The account's own ones come last: they still help the others. */
internal fun PersistedBetaBundle.relaysOfAccount(): List<String> =
    (chatServers() + oldChatsToClose.keys + serversDownSinceMs.filterValues { it == REMOVED_BY_USER }.keys + appState.relayUrls).map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }.asReversed().distinct().asReversed()

/** Leaving a Space forgets where it was, but its hub keeps the name and the posts. */
internal fun PersistedBetaBundle.rememberingSpaceHubs(): PersistedBetaBundle {
    val new = appState.spaces.flatMap { listOf(it.activeHubUrl) + it.agreedHubs.orEmpty() }.filter { it.isNotBlank() && it !in knownSpaceHubs }
    return if (new.isEmpty()) this else copy(knownSpaceHubs = knownSpaceHubs + new.distinct())
}

private fun PersistedBetaBundle.hubsOfAccount(): List<String> = SpaceHubFailoverPolicy.orderedCandidateHubs(
    appState.spaces.flatMap { listOf(it.activeHubUrl) + it.hubs + it.leavingHubs.keys } + appState.deletedSpaces.flatMap { it.waitingFor } +
        // The address that is filled in before there is any hub isn't one that has the account.
        pendingSpaceRestores.map { it.hubUrl } + knownSpaceHubs + (appState.spaceHubUrls - HaydnAppState().spaceHubUrls.toSet()),
    emptyList(),
)

/** [agreed] are the Spaces that the user was asked about, or null when trying again. */
internal suspend fun AndroidHaydnBetaController.deleteAccountNow(agreed: Set<String>? = null) = syncMutex.withLock {
    val me = state.value.meAccountIdHex
    check(state.value.isOnboarded && me.isNotBlank()) { "No account to delete" }
    val (hubs, relays) = serializedTx { bundle.hubsOfAccount() to bundle.relaysOfAccount() }
    val (owners, mine) = ownersElsewhere(hubs)
    state.value.spacesNotAgreedTo(agreed, mine)?.let { throw NotDoneException(it) }
    _deletingAccount.value = true
    try {
        changeDeletion { it.orNew((hubs + relays).distinct()) }
        runCatching { leaveSpaceVoice() }
        runCatching { endActiveCall() }
        // On each hub in turn, so that all of them agree. What doesn't answer here goes with the account below.
        for (space in state.value.spaces.filter { it.manifest.founderAccountHex == me }) {
            changeDeletion { it?.copy(spaces = it.spaces + (space.id to space.name)) }
            val problem = runCatching { deleteSpaceNow(space.id) }.exceptionOrNull()
            // A server refused. A silent one may still have done it.
            if (problem is NotDoneException && problem !is SpaceHubSilentException) changeDeletion { it?.copy(spaces = it.spaces - space.id) }
        }
        for (server in state.value.accountDeletion?.waitingFor.orEmpty()) {
            val answers = listOfNotNull(
                // A Space that is deleted by now may have been the only trace of its hub.
                if (server in hubs || server !in relays) answerOf { deleteOnHub(server, owners) } else null,
                if (server in relays) answerOf { deleteOnRelay(server) } else null,
            )
            changeDeletion { it?.after(server, answers) }
        }
        if (state.value.accountDeletion?.waitingFor?.isEmpty() == true) eraseThisPhoneNow()
    } finally {
        _deletingAccount.value = false
    }
}

/** A server may have deleted the account although its answer got lost. Then there is no way back. */
internal suspend fun AndroidHaydnBetaController.keepAccountNow() = syncMutex.withLock {
    val (hubs, relays) = serializedTx { bundle.hubsOfAccount() to bundle.relaysOfAccount() }
    for (server in state.value.accountDeletion?.unsure.orEmpty()) {
        val answers = listOfNotNull(
            if (server in hubs || server !in relays) answerOf { stateOnHub(server) } else null,
            if (server in relays) answerOf { stateOnRelay(serializedTx { relayFor(server) }, server) } else null,
        )
        changeDeletion { it?.after(server, answers) }
    }
    val deletion = state.value.accountDeletion ?: return@withLock
    if (deletion.begun) throw NotDoneException("A server has already deleted your account, so you can’t keep it.")
    if (deletion.unsure.isNotEmpty()) {
        throw NotDoneException("Haydn first has to ask ${deletion.unsure.joinToString(" and ")} whether your account is still there. Try again later.")
    }
    changeDeletion { null }
}

private suspend fun AndroidHaydnBetaController.changeDeletion(change: (AccountDeletion?) -> AccountDeletion?) = serializedTx {
    commitBundle(bundle.copy(appState = bundle.appState.copy(accountDeletion = change(bundle.appState.accountDeletion))))
}

private suspend fun answerOf(ask: suspend () -> DeletionAnswer): DeletionAnswer = try {
    ask()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    DeletionAnswer.NOT_CONFIRMED
}

private fun AndroidHaydnBetaController.relayFor(server: String): HttpRelayClient {
    serverOutages.forget(OhttpRoutingPolicy.normalizeOrigin(server))
    return relayClientFor(listOf(server), through = bundle.appState.relayUrls)
}

private fun deletionAnswer(status: Int?): DeletionAnswer = when (status) {
    200, 409 -> DeletionAnswer.STILL_THERE
    404 -> DeletionAnswer.NEVER_THERE
    410 -> DeletionAnswer.DELETED
    else -> DeletionAnswer.NOT_CONFIRMED
}

private suspend fun AndroidHaydnBetaController.stateOnRelay(relay: HttpRelayClient, server: String) =
    deletionAnswer(relay.accountStatus(server, state.value.meAccountIdHex))

private suspend fun AndroidHaydnBetaController.stateOnHub(hub: String) =
    deletionAnswer(spaceClient().accountStatus(hub, state.value.meAccountIdHex))

private suspend fun AndroidHaydnBetaController.deleteOnRelay(server: String): DeletionAnswer {
    val me = state.value.meAccountIdHex
    val relay = serializedTx { relayFor(server) }
    val route = "/v1/accounts/$me/delete"
    repeat(2) { attempt ->
        // Asked first, so that a server that is down leaves no doubt.
        stateOnRelay(relay, server).let { if (it != DeletionAnswer.STILL_THERE) return it }
        // It is too old for this request, or misses the newest record and so doesn't believe it.
        if (attempt > 0) serializedTx {
            sharedAccountRecords.remove(server)
            sendOwnRecordAgain()
            shareAccountWithChatServer(server)
        }
        changeDeletion { it?.asking(server) }
        when (relay.deleteAccount(server, me, proofSigner("POST", route))) {
            204, 410 -> return DeletionAnswer.DELETED
            401, 404, 409 -> Unit
            else -> return DeletionAnswer.NOT_CONFIRMED
        }
    }
    return DeletionAnswer.STILL_THERE
}

/**
 * A hub that was away when a Space changed hands would delete it together with its former owner. By hub and Space, who
 * the owner is by now. With the Spaces that no hub knows another owner of.
 */
private suspend fun AndroidHaydnBetaController.ownersElsewhere(hubs: List<String>): Pair<Map<Pair<String, String>, String>, Set<String>> {
    val client = spaceClient()
    val me = state.value.meAccountIdHex
    val known = hubs.filter { runCatching { client.accountStatus(it, me) }.getOrNull() == 200 }
    val all = mutableSetOf<String>()
    val newer = buildMap {
        for (hub in known) {
            val claimed = runCatching { client.listSpaces(listOf(hub), me).second }.getOrDefault(emptyList()).filter { it.founderAccountHex == me }
            for (space in claimed) {
                val others = (known - hub).mapNotNull { runCatching { client.manifest(it, me, space.spaceId) }.getOrNull() } +
                    state.value.spaces.filter { it.id == space.spaceId }.map { it.manifest }
                all += space.spaceId
                newerOwner(space, others)?.let { put(hub to space.spaceId, it) }
            }
        }
    }
    return newer to all - newer.keys.map { it.second }.toSet()
}

/**
 * Somebody may have handed a Space to this account after the user was asked which ones may go. [mine] are those that the
 * hubs say are this account's. Null if nothing is in the way.
 */
internal fun HaydnAppState.spacesNotAgreedTo(agreed: Set<String>?, mine: Set<String>): String? {
    // Some of it is deleted already, so there is no way back.
    if (agreed == null && accountDeletion?.begun == true) return null
    val owned = spaces.filter { it.manifest.founderAccountHex == meAccountIdHex }.map { it.id }.toSet()
    val asked = agreed ?: (owned + accountDeletion?.spaces?.keys.orEmpty())
    val others = spaces.filter { it.id !in asked && (it.id in owned || it.id in mine) }
    if (others.isEmpty()) return null
    return "Nothing was deleted. You are now also the owner of ${others.joinToString { it.name }}. Open “Delete account” again to decide about it."
}

private suspend fun AndroidHaydnBetaController.deleteOnHub(hub: String, owners: Map<Pair<String, String>, String>): DeletionAnswer {
    val client = spaceClient()
    val me = state.value.meAccountIdHex
    stateOnHub(hub).let { if (it != DeletionAnswer.STILL_THERE) return it }
    for ((place, owner) in owners.filterKeys { it.first == hub }) client.transferOwner(listOf(hub), me, place.second, owner)
    changeDeletion { it?.asking(hub) }
    return try {
        client.deleteAccount(hub, me)
        DeletionAnswer.DELETED
    } catch (e: SpaceHttpStatusException) {
        when (e.statusCode) {
            410 -> DeletionAnswer.DELETED
            in 400..499 -> DeletionAnswer.STILL_THERE
            else -> DeletionAnswer.NOT_CONFIRMED
        }
    }
}

internal suspend fun AndroidHaydnBetaController.eraseThisPhoneNow() {
    if (state.value.accountDeletion == null) throw IOException("Nothing to erase")
    runCatching { leaveSpaceVoice() }
    runCatching { endActiveCall() }
    serializedTx {
        // From here on the next start goes on with it. After a try that failed, there may be nothing left to save it in.
        if (!erasure.unfinished) commitBundle(bundle.copy(appState = bundle.appState.copy(accountDeletion = bundle.appState.accountDeletion?.copy(erasing = true))))
        eraseEverythingLocked()
    }
    initialize()
}

/**
 * Erasing goes on with the next start until all of it worked. The saved state can't say so, because it is erased too, so an
 * empty file does. It exists before anything is erased, and is deleted last.
 */
internal class Erasure(private val marker: File) {
    val unfinished: Boolean get() = marker.exists()

    fun run(erase: () -> Unit) {
        FileOutputStream(marker).use { it.fd.sync() }
        // A new file is only safe once its folder is saved too.
        FileChannel.open(marker.absoluteFile.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
        erase()
        if (!marker.delete()) throw IOException("The phone isn’t erased yet")
    }
}

internal val AndroidHaydnBetaController.erasure get() = Erasure(File(appContext.noBackupFilesDir, "haydn-erasing"))

/** Keys first, so that whatever is left after an interruption can't be read any more. */
internal fun AndroidHaydnBetaController.eraseEverythingLocked() = erasure.run {
    closeCachedEndpoint()
    closeCachedAccount()
    clearCachedKeyStores()
    val kept = stateStore.namespaces.map { PlatformCrypto.sha256(it.toByteArray(Charsets.UTF_8)).toHexLower() }.toSet()
    // All of the app's keys, also the passkey. The state's own go last, with the state.
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    keys.aliases().toList().filter { alias -> kept.none { it in alias } }.forEach(keys::deleteEntry)
    val root = appContext.noBackupFilesDir
    for (folder in listOf("coppice-keystore-v2", "coppice-keystore", "coppice-state")) {
        File(root, folder).listFiles().orEmpty().filter { it.name !in kept }.forEach { it.deleteRecursively() }
    }
    File(root, "haydn-voice-drafts").listFiles().orEmpty().forEach { it.delete() }
    // An update of the app may be there, which has nothing to do with the account.
    appContext.cacheDir.listFiles().orEmpty().filter { it.name != "update" }.forEach { it.deleteRecursively() }
    stateStore.wipeAll()
    check(!stateStore.hasExistingEncryptedState()) { "The saved state is still there" }
    appContext.getSystemService(android.app.NotificationManager::class.java)?.cancelAll()

    liveFencedConversations.clear()
    cachedOwnerSessions.clear()
    verifiedStatementCache.clear()
    forgetLoadedHistory()
    browserSessions.values.forEach { it.stop() }
    browserSessions.clear()
    browserChats.clear()
    unsavedMissedCalls.clear()
    holdUps.clear()
    spaceSessionTokens.clear()
    sharedAccountRecords.clear()
    chatServerRetryAtMs.clear()
    secondServerRetryAtMs.clear()
    refusedSecondServers.clear()
    chatsLostByServer.clear()
    secondWakeServers = emptyMap()
    refusedChats.clear()
    closeRetryAtMs.clear()
    handleAskedAtMs.clear()
    backupMemory = BackupMemory()
    lastFullHousekeepingAtMs = 0L
    foregroundThreadConversationId = null
    cachedRelayClient = null
    serverKeyring.clear()
    bundle = PersistedBetaBundle()
    _state.value = HaydnAppState()
}
