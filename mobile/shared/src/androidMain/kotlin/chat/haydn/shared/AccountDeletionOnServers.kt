package chat.haydn.shared

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/** True once every chat with this person was closed because they deleted their account (or was already archived before). */
internal fun AndroidHaydnBetaController.isDeletedContact(accountIdHex: String): Boolean {
    val chats = bundle.conversationMeta.filterValues { it.peerAccountIdHex == accountIdHex }.keys
    val found = bundle.appState.conversations.filter { it.id in chats }
    return found.isNotEmpty() && found.all { it.isReadOnlyArchive } &&
        found.any { it.archiveDividerNote == HaydnErrorCopy.CONTACT_DELETED }
}

/**
 * One of the servers said that this person deleted their account. It counts once one server of the chats with them shows a
 * note that their phone signed, or once at least two of them say 410 and none says otherwise. Chats that were archived before
 * keep their own note. The user's other servers don't count: they may only have it because this phone copied it there.
 */
internal suspend fun AndroidHaydnBetaController.noteDeletedContact(accountIdHex: String): Boolean {
    if (isDeletedContact(accountIdHex)) return true
    val allChats = bundle.conversationMeta.filterValues { it.peerAccountIdHex == accountIdHex }
    val servers = allChats.values.flatMap { listOf(it.originOperatorUrl, it.secondOperatorUrl) }.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    val answers = servers.map { server ->
        val (status, body) = relayClientForChat(server).latestAnswer(server, accountIdHex) ?: return@map AccountAnswer(null)
        AccountAnswer(status, isSigned = status == 410 && isSignedDeletion(accountIdHex, server, body))
    }
    if (!saysAccountDeleted(answers)) return false
    val archivedIds = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    val chats = allChats.filterKeys { it !in archivedIds }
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

/** Their servers said that the account was deleted, and all of them have it after all. What wasn't sent stays unsent. */
internal fun PersistedBetaBundle.withContactBack(
    account: String,
    devicesOf: (String) -> Set<String>,
    takeBackDrafts: (String, List<PersistedOutboxDraft>) -> List<PersistedOutboxDraft> = { _, drafts -> drafts },
): PersistedBetaBundle {
    val reopened = appState.conversations.filter {
        !it.isGroup && it.peerAccountIdHex == account && it.archiveDividerNote == HaydnErrorCopy.CONTACT_DELETED
    }
    val keyChanged = reopened.filter { it.trustStatus == BetaTrustStatus.KEY_CHANGED }.map { it.id }.toSet()
    val reopenIds = reopened.map { it.id }.toSet()
    val unfenceIds = reopenIds - keyChanged
    val stoppedByChat = mutableMapOf<String, List<PersistedOutboxDraft>>()
    val failedIds = mutableSetOf<String>()
    for (id in unfenceIds) {
        val quarantined = outboxDrafts[id].orEmpty().filter { it.status == "quarantined" && it.quarantineReason == HaydnErrorCopy.CONTACT_DELETED }
        if (quarantined.isEmpty()) continue
        val stopped = takeBackDrafts(id, quarantined)
        stoppedByChat[id] = stopped
        if (stopped.size < quarantined.size) failedIds += id
    }
    val actualReopenIds = reopenIds - failedIds
    val actualUnfenceIds = unfenceIds - failedIds
    val devices = devicesOf(account)
    val reopenedGroups = smallGroups.values.filter {
        it.ownerAccountIdHex == account && it.ownerLostReadOnly && it.shared.isFromOneOf(account, devices)
    }.map { it.groupIdHex }.toSet()
    if (actualReopenIds.isEmpty() && reopenedGroups.isEmpty()) return this
    val updated = copy(
        conversationMeta = conversationMeta.mapValues { (id, meta) ->
            if (id in actualUnfenceIds) meta.copy(egressFenced = false) else meta
        },
        smallGroups = smallGroups.mapValues { (id, group) ->
            if (id !in reopenedGroups) group
            else group.copy(ownerLostReadOnly = false, shared = group.shared.copy(boxes = group.shared.boxes.map { it.copy(gone = false) }))
        },
        appState = appState.copy(
            conversations = appState.conversations.map { chat ->
                when (chat.id) {
                    in actualReopenIds, in reopenedGroups -> chat.copy(isReadOnlyArchive = false, archiveDividerNote = null)
                    else -> chat
                }
            },
        ),
    )
    return stoppedByChat.entries.fold(updated) { next, (id, stopped) ->
        if (stopped.isEmpty()) next else next.withoutSends(id, stopped)
    }
}

/** Once a day per contact, asks whether servers that said deleted actually have the account after all. */
internal suspend fun AndroidHaydnBetaController.lookAgainForDeletedContacts() {
    val now = android.os.SystemClock.elapsedRealtime()
    val deleted = bundle.appState.conversations
        .filter { !it.isGroup && it.archiveDividerNote == HaydnErrorCopy.CONTACT_DELETED && it.peerAccountIdHex.isNotEmpty() }
        .map { it.peerAccountIdHex }.distinct()
    for (account in deleted) {
        val last = deletedCheckedAtMs[account]
        if (last != null && now - last in 0 until 24 * 3_600_000L) continue
        deletedCheckedAtMs[account] = now
        val chats = bundle.conversationMeta.filterValues { it.peerAccountIdHex == account }
        val servers = chats.values.flatMap { listOf(it.originOperatorUrl, it.secondOperatorUrl) }
            .map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
        if (!saysAccountIsThere(servers.map { relayClientForChat(it).accountStatus(it, account) })) continue
        val updated = bundle.withContactBack(
            account,
            devicesOf = { id ->
                bundle.peerStatementsJson[id]
                    ?.let { runCatching { verifyStatementJsonAndMeta(id, it, previousJson = null).deviceIds }.getOrNull() }
                    .orEmpty()
            },
            takeBackDrafts = { id, drafts ->
                val meta = bundle.conversationMeta[id] ?: return@withContactBack emptyList()
                if (!meta.enrollmentComplete) drafts
                else runCatching { withEndpointOffline(meta) { ep -> drafts.filter { takeBack(ep, it.sequence) } } }.getOrDefault(emptyList())
            },
        )
        if (updated !== bundle) {
            commitBundle(updated)
            chats.keys.filter { updated.conversationMeta[it]?.egressFenced != true }.forEach { liveFencedConversations -= it }
        }
    }
}

/** Every relay that has something of this account, as far as this phone knows. The account's own ones come last: they still help the others. */
internal fun PersistedBetaBundle.relaysOfAccount(): List<String> =
    (chatServers() + chatAccounts().flatMap { it.on } + serversDownSinceMs.filterValues { it == REMOVED_BY_USER }.keys + leftOwnRecordOn + appState.relayUrls).map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }.asReversed().distinct().asReversed()

private fun PersistedBetaBundle.hubsOfAccount(): List<String> = allSpaceAccounts().flatMap { it.hubs }.distinct()

/** The user as one of their accounts in Spaces. [spaceId] is null for a Space that no hub has confirmed. */
private class InSpace(val spaceId: String?, val hubs: List<String>, val client: suspend () -> HttpSpaceClient)

/** In no order that says anything. */
private fun AndroidHaydnBetaController.inSpaces(): List<InSpace> =
    (bundle.spaceAccounts.map { (id, account) -> InSpace(id, account.hubs) { spaceClientOf(spaceKeys(id)) } } +
        bundle.newSpaces.values.map { (account) -> InSpace(null, account.hubs) { spaceClientOf(account.keys!!) } }).shuffled()

/** [agreed] are the Spaces that the user was asked about, or null when trying again. */
internal suspend fun AndroidHaydnBetaController.deleteAccountNow(agreed: Set<String>? = null) = syncMutex.withLock {
    reloadIfCutOff().getOrThrow()
    val me = state.value.meAccountIdHex
    check(state.value.isOnboarded && me.isNotBlank()) { "No account to delete" }
    val (hubs, relays) = serializedTx { bundle.hubsOfAccount() to bundle.relaysOfAccount() }
    val (owners, mine) = ownersElsewhere()
    state.value.spacesNotAgreedTo(agreed, mine)?.let { throw NotDoneException(it) }
    _deletingAccount.value = true
    try {
        // Nobody can be asked about a Space that this phone doesn't know.
        changeDeletion { it.orNew((hubs + relays).distinct(), agreed?.plus(mine - state.value.spaces.map { space -> space.id }.toSet())) }
        runCatching { leaveSpaceVoice() }
        runCatching { endActiveCall() }
        leaveGroups()
        // On each hub in turn, so that all of them agree. What doesn't answer here goes with the account below.
        val mayGo = state.value.accountDeletion?.agreed.orEmpty()
        for (space in state.value.spaces.filter { it.isMine && it.id in mayGo }) {
            changeDeletion { it?.copy(spaces = it.spaces + (space.id to space.name)) }
            val problem = runCatching { deleteSpaceNow(space.id) }.exceptionOrNull()
            // A server refused. A silent one may still have done it.
            if (problem is NotDoneException && problem !is SpaceHubSilentException) changeDeletion { it?.copy(spaces = it.spaces - space.id) }
        }
        for (server in state.value.accountDeletion?.waitingFor.orEmpty()) {
            val answers = inSpaces().filter { server in it.hubs }.map { answerOf { deleteOnHub(it, server, owners) } } +
                listOfNotNull(if (server in relays) answerOf { deleteOnRelay(server) } else null)
            changeDeletion { it?.after(server, answers) }
        }
        if (state.value.accountDeletion?.waitingFor?.isEmpty() == true) eraseThisPhoneNow()
    } finally {
        _deletingAccount.value = false
    }
}

/** The servers can't be told: without its keys, nobody can prove whose account it was. */
internal suspend fun AndroidHaydnBetaController.startOverNow() = syncMutex.withLock {
    serializedTx {
        check(state.value.accountLost && !stateStore.keysWait()) { "This account can be opened" }
        eraseEverythingLocked()
    }
    openAgain()
}

/** A server may have deleted the account although its answer got lost. Then there is no way back. */
internal suspend fun AndroidHaydnBetaController.keepAccountNow() = syncMutex.withLock {
    reloadIfCutOff().getOrThrow()
    val relays = serializedTx { bundle.relaysOfAccount() }
    for (server in state.value.accountDeletion?.unsure.orEmpty()) {
        val answers = inSpaces().filter { server in it.hubs }.map { answerOf { stateOnHub(it.client(), server) } } +
            listOfNotNull(if (server in relays) answerOf { stateOnRelay(serializedTx { relayFor(server) }, server) } else null)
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

private suspend fun stateOnHub(client: HttpSpaceClient, hub: String) = deletionAnswer(client.accountStatus(hub))

private suspend fun AndroidHaydnBetaController.deleteOnRelay(server: String): DeletionAnswer {
    val answer = deleteOwnOnRelay(server)
    // Only once there is no way back. The server doesn't know that these belong together.
    if (answer == DeletionAnswer.DELETED || answer == DeletionAnswer.NEVER_THERE) deleteChatAccounts(server)
    return answer
}

private suspend fun AndroidHaydnBetaController.deleteChatAccounts(server: String) {
    val relay = serializedTx { relayFor(server) }
    for (account in bundle.chatAccounts().filter { server in it.on }) {
        val id = account.accountIdHex
        val statementProof: (ByteArray) -> OperatorProofSigner = { body ->
            proofSigner("POST", "/v1/accounts/$id/statements?chat=1", body, account)
        }
        if (!relay.deletesAccount(server, account, proofSigner("POST", "/v1/accounts/$id/delete", me = account), statementProof)) throw IOException("An account of a chat is still there")
    }
}

private suspend fun AndroidHaydnBetaController.deleteOwnOnRelay(server: String): DeletionAnswer {
    val me = state.value.meAccountIdHex
    val relay = serializedTx { relayFor(server) }
    val route = "/v1/accounts/$me/delete"
    repeat(2) { attempt ->
        // Asked first, so that a server that is down leaves no doubt.
        stateOnRelay(relay, server).let { if (it != DeletionAnswer.STILL_THERE) return it }
        // It misses the newest record, and so doesn't believe it.
        if (attempt > 0) serializedTx {
            sharedAccountRecords.remove(server)
            runCatching { sendOwnRecordAgain() }
            shareAccountToDelete(server)
        }
        changeDeletion { it?.asking(server) }
        val note = serializedTx { signDeletionNote(server) }
        when (relay.deleteAccount(server, me, note, proofSigner("POST", route))) {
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
private suspend fun AndroidHaydnBetaController.ownersElsewhere(): Pair<Map<Pair<String, String>, String>, Set<String>> {
    val all = mutableSetOf<String>()
    // Several hubs name the same Space, but each has to show its settings only once.
    val manifests = mutableMapOf<Pair<String, String>, Result<SpaceManifestInfo>>()
    val newer = buildMap {
        for (account in inSpaces()) {
            val client = quietly { account.client() } ?: continue
            val known = account.hubs.filter { runCatching { client.accountStatus(it) }.getOrNull() == 200 }
            for (hub in known) {
                val claimed = runCatching { client.listSpaces(listOf(hub)).second }.getOrDefault(emptyList()).filter { it.founderAccountHex == client.me }
                for (space in claimed) {
                    val knownSpace = state.value.spaces.firstOrNull { it.id == space.spaceId }
                    val mainHub = knownSpace?.hubs?.firstOrNull() ?: BetaSpace(space).listedHubs.firstOrNull()
                    val answers = if (mainHub != null && mainHub != hub && mainHub in known) {
                        manifests.getOrPut(mainHub to space.spaceId) { runCatching { client.manifest(mainHub, space.spaceId) } }
                            .getOrNull()?.let { mapOf(mainHub to it) }.orEmpty()
                    } else {
                        emptyMap()
                    }
                    val others = ownerCheckSettings(space, knownSpace, answers)
                    all += space.spaceId
                    newerOwner(space, others)?.let { put(hub to space.spaceId, it) }
                }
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
    val owned = spaces.filter { it.isMine }.map { it.id }.toSet()
    val asked = agreed ?: (owned + accountDeletion?.spaces?.keys.orEmpty())
    val others = spaces.filter { it.id !in asked && (it.id in owned || it.id in mine) }
    if (others.isEmpty()) return null
    return "Nothing was deleted. You are now also the owner of ${others.joinToString { it.name }}. Open “Delete account” again to decide about it."
}

/**
 * What an account may name when it goes: only its own Space, or the hub would learn which others are the same person's.
 * [spaceId] is null for a Space that no hub has confirmed, so it isn't one of those [known].
 */
internal suspend fun HttpSpaceClient.ownOn(hub: String, spaceId: String?, known: Set<String>): String? =
    spaceId ?: listSpaces(listOf(hub)).second.firstOrNull { it.spaceId !in known }?.spaceId

private suspend fun AndroidHaydnBetaController.deleteOnHub(account: InSpace, hub: String, owners: Map<Pair<String, String>, String>): DeletionAnswer {
    val client = account.client()
    stateOnHub(client, hub).let { if (it != DeletionAnswer.STILL_THERE) return it }
    val own = client.ownOn(hub, account.spaceId, bundle.spaceAccounts.keys)
    if (own != null) owners[hub to own]?.let { client.transferOwner(listOf(hub), own, it, client.handoverStep(listOf(hub), own)) }
    changeDeletion { it?.asking(hub) }
    return try {
        client.deleteAccount(hub, own, agreed = state.value.accountDeletion?.agreed.orEmpty())
        DeletionAnswer.DELETED
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode == 409) {
            val owned = runCatching { client.listSpaces(listOf(hub)).second }.getOrDefault(emptyList())
                .filter { it.founderAccountHex == client.me }.associate { it.spaceId to it.name }
            changeDeletion { it?.copy(handedOver = it.handedOver + owned.filterKeys { id -> id !in it.agreed }) }
        }
        when (e.statusCode) {
            410 -> DeletionAnswer.DELETED
            in 400..499 -> DeletionAnswer.STILL_THERE
            else -> DeletionAnswer.NOT_CONFIRMED
        }
    }
}

internal suspend fun AndroidHaydnBetaController.eraseThisPhoneNow() {
    if (!erasure.unfinished) reloadIfCutOff().getOrThrow()
    if (state.value.accountDeletion == null) throw IOException("Nothing to erase")
    runCatching { leaveSpaceVoice() }
    runCatching { endActiveCall() }
    // They can't find out by themselves, because the servers don't have the account any more.
    val (relay, browsers) = serializedTx {
        browserSessions.values.forEach { it.stop() }
        relayClient() to bundle.browserLinks.map { (id, link) -> link to browserSessions[id] }
    }
    for ((link, session) in browsers) sayGoodbye(relay, link, session)
    serializedTx {
        // From here on the next start goes on with it. After a try that failed, there may be nothing left to save it in.
        if (!erasure.unfinished) commitBundle(bundle.copy(appState = bundle.appState.copy(accountDeletion = bundle.appState.accountDeletion?.copy(erasing = true))))
        eraseEverythingLocked()
    }
    openAgain()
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

/** Deletes what is [old] in a folder. False if some of it is still there, or if nobody can tell. */
internal fun File.deleteInside(old: (name: String) -> Boolean = { true }): Boolean {
    if (!exists()) return true
    val files = listFiles() ?: return false
    return files.filter { old(it.name) }.count { !it.deleteRecursively() } == 0
}

/** Keys first, so that whatever is left after an interruption can't be read any more. */
internal fun AndroidHaydnBetaController.eraseEverythingLocked() = erasure.run {
    closeCachedEndpoint()
    closeOpenAccounts()
    clearCachedKeyStores()
    val kept = stateStore.namespaces.map { PlatformCrypto.sha256(it.toByteArray(Charsets.UTF_8)).toHexLower() }.toSet()
    // All of the app's keys, also the passkey. The state's own go last, with the state.
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    keys.aliases().toList().filter { alias -> kept.none { it in alias } }.forEach(keys::deleteEntry)
    val root = appContext.noBackupFilesDir
    for (name in listOf(CHAT_ACCOUNT_NAMES, "$CHAT_ACCOUNT_NAMES.new")) File(root, name).delete()
    val gone = listOf("coppice-keystore-v2", "coppice-keystore", "coppice-state").map { File(root, it).deleteInside { name -> name !in kept } } +
        File(root, "haydn-voice-drafts").deleteInside() +
        quilibrium.erase() +
        // An update of the app may be there, which has nothing to do with the account.
        appContext.cacheDir.deleteInside { it != "update" } +
        stateStore.wipeAll()
    if (false in gone || stateStore.hasExistingEncryptedState()) throw IOException("The phone isn’t erased yet")
    appContext.getSystemService(android.app.NotificationManager::class.java)?.cancelAll()

    liveFencedConversations.clear()
    cachedOwnerSessions.clear()
    verifiedStatementCache.clear()
    forgetLoadedHistory()
    browserSessions.values.forEach { it.stop() }
    browserSessions.clear()
    browserChats.clear()
    callOver = null
    holdUps.clear()
    spaceSessionTokens.clear()
    spaceNews.names.clear()
    spaceHubUpkeep.askedAtMs.clear()
    sharedAccountRecords.clear()
    chatServerRetryAtMs.clear()
    secondServerRetryAtMs.clear()
    refusedSecondServers.clear()
    chatsLostByServer.clear()
    secondWakeServers = emptyMap()
    chatsOnNodes = emptyMap()
    groupsOnNodes.forget()
    cameWhileLocked.clear()
    refusedChats.clear()
    closeRetryAtMs.clear()
    handleAskedAtMs.clear()
    deletedCheckedAtMs.clear()
    openInviteAskedAtMs.clear()
    sentInviteAskedAtMs.clear()
    backupMemory = BackupMemory()
    lastFullHousekeepingAtMs = 0L
    forgetOwnAccount()
    foregroundThreadConversationId = null
    cachedRelayClient = null
    serverKeyring.clear()
    bundle = PersistedBetaBundle()
    _state.value = HaydnAppState()
}
