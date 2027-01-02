package chat.haydn.shared

import java.io.IOException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/*
 * Deleting a chat. On this phone everything goes at once, in one save. What servers have is only noted in that save and goes
 * later, each server at a random time of its own: with everything in one moment, somebody could tell which account of a chat
 * belongs to which backup. The other person keeps their copy and isn't told.
 *
 * What was sent still arrives: a server deletes messages and files with the account that they came from, and this phone never
 * hears whether the other one fetched them, only which messages were read. So that account stays there for as long as a server keeps them anyway.
 */

private const val DAY_MS = 24 * 3_600_000L
/** The group's boxes go with the account that made them. Until then, members who were away can read that it was closed. */
private const val BOXES_STAY_MS = 15 * DAY_MS
/** Servers keep no message in a box for longer. */
private const val MESSAGE_WAITS_MS = 14 * DAY_MS
private const val FILE_WAITS_MS = 7 * DAY_MS
/** By then, a server has forgotten an account without a chat by itself. */
private const val GIVEN_UP_MS = 40 * DAY_MS
private const val LEAVING_MS = 30_000L
private const val TRY_AGAIN_MS = 10 * 60_000L

/** For [PersistedBetaBundle.deletedChats]: nobody can add this phone to the group again, because it doesn't know the last key. */
private const val STAYS_AWAY = Long.MAX_VALUE

/** An account that is on its way out, and when each server hears of it. Its keys stay until all of them did. */
@Serializable
data class AccountToDelete(val account: ChatAccount, val dueAtMs: Map<String, Long>)

/** A restored chat that was deleted before it went on. Its servers only listen to keys that this phone still has to make. */
@Serializable
data class RestoredToDelete(val on: GoesOn, val opened: String, val atMs: Long)

/** That this phone left a group, for a server that didn't answer then. */
@Serializable
data class LastLetter(val box: GroupBox, val message: String, val untilMs: Long)

private fun clean(url: String) = url.trim().trimEnd('/')

private fun ConversationCryptoMeta.allServers() =
    (listOf(originOperatorUrl, secondOperatorUrl) + mirrorsToStop + leftServers.keys).map(::clean).filter { it.isNotEmpty() }.distinct()

/** Servers that still have to delete something of a chat that is gone here. */
internal fun PersistedBetaBundle.serversToTell(): Set<String> =
    (accountsToDelete.flatMap { it.dueAtMs.keys } + restoredToDelete.flatMap { it.on.servers.map(::clean) } + lastLetters.map { clean(it.box.server) }).toSet()

/** Whether the user deleted this chat here. A group that they were added to again is there. */
internal fun PersistedBetaBundle.isDeleted(chat: String): Boolean = deletedChats.isNotEmpty() && backupChat(chat) in deletedChats && chat !in smallGroups

/** Late keys don't bring a group back, only being added again. */
internal fun PersistedBetaBundle.staysDeleted(group: String, keyNumber: Long): Boolean = deletedChats[backupChat(group)]?.let { keyNumber <= it } == true

/** For how long a server may still have something for the others that this phone sent. In a group, only files are from an account of its own. */
internal fun BetaConversation.sentStaysMs(nowMs: Long): Long = messages.filter { it.fromMe && !it.isNotice && it.delivery in LEFT_THE_PHONE }.maxOfOrNull {
    val message = if (isGroup || it.createdAtMs <= readByPeerUpToMs) 0L else it.createdAtMs + MESSAGE_WAITS_MS
    val file = if (it.file == null && it.largeFileIdHex == null) 0L else it.createdAtMs + FILE_WAITS_MS
    minOf(maxOf(message, file), it.expiresAtMs ?: Long.MAX_VALUE) - nowMs
}?.coerceIn(0L, MESSAGE_WAITS_MS) ?: 0L

/** One that is being sent may be there already. */
private val LEFT_THE_PHONE = setOf(null, BetaDeliveryStatus.SENDING, BetaDeliveryStatus.SENT_TO_RELAY, BetaDeliveryStatus.DELIVERED_TO_DEVICE)

/**
 * Without anything of the chat [id]. [later] is asked once for each server that has to delete an account, and says how long that waits.
 */
internal fun PersistedBetaBundle.withoutChat(id: String, nowMs: Long, files: List<ChatFile> = emptyList(), later: () -> Long): PersistedBetaBundle {
    val chat = appState.conversations.firstOrNull { it.id == id } ?: return this
    val meta = conversationMeta[id]
    val group = smallGroups[id]
    val person = chat.peerAccountIdHex.ifEmpty { meta?.peerAccountIdHex.orEmpty() }
    val tag = backupChat(nameOf(id))
    val registrations = pendingGroupRegistrations.filterValues { it.groupIdHex == id }
    val decisions = pendingOwnerDecisions.filterValues { it.groupIdHex == id }
    val tokens = decisions.values.map { it.inviteToken }.filter { it.isNotEmpty() }.toSet()

    fun leaving(account: ChatAccount?, servers: List<String> = emptyList(), stays: Long = 0) = account?.let {
        AccountToDelete(it, (it.on + servers).map(::clean).filter(String::isNotEmpty).distinct().associateWith { nowMs + stays + later() })
    }
    val sentStays = chat.sentStaysMs(nowMs)
    val toOpen = restoredChats[id]?.takeIf { meta == null && it.keys == null && it.opened.isNotEmpty() }
        ?.let { r -> r.goesOn?.takeIf { it.side.isNotEmpty() }?.let { RestoredToDelete(it, r.opened, nowMs + later()) } }
    val accounts = listOfNotNull(
        leaving(meta?.me ?: registrations.values.firstOrNull()?.me ?: restoredChats[id]?.keys, meta?.allServers() ?: restoredChats[id]?.goesOn?.servers.orEmpty(), sentStays), leaving(meta?.callsAs),
        leaving(group?.sendsAs, stays = sentStays), leaving(group?.callsAs), leaving(group?.me, group?.shared?.boxes.orEmpty().map { it.box.server }, stays = BOXES_STAY_MS),
    ).filter { it.dueAtMs.isNotEmpty() }

    val chats = appState.conversations.filter { it.id != id }
    val metas = conversationMeta - id
    val groups = smallGroups - id
    // Somebody can be in several chats and in groups.
    val isKnown = person.isEmpty() || metas.values.any { it.peerAccountIdHex == person } || chats.any { it.peerAccountIdHex == person } || groups.values.any { person in it.memberAccountIds }
    val hasChat = person.isEmpty() || metas.values.any { it.peerAccountIdHex == person }
    val statements = peerStatementsJson.filterKeys { it != meta?.peerSide && (isKnown || it != person) }
    val own = appState.relayUrls.mapTo(HashSet(), ::clean)

    val next = copy(
        conversationMeta = metas,
        smallGroups = groups,
        heldGroups = heldGroups.filter { it.groupIdHex != id },
        outboxDrafts = outboxDrafts - id,
        largeFiles = largeFiles.filterValues { it.chat != id },
        givenAgain = givenAgain.filterValues { it.chat != id },
        cameToday = cameToday - id,
        chatsWithOldName = chatsWithOldName - id,
        tellLaterAtMs = tellLaterAtMs - id,
        pictureSentTo = pictureSentTo - id,
        chatsToTellRead = chatsToTellRead - id,
        chatsWithGap = chatsWithGap - id,
        messageCounts = messageCounts - id,
        accountsCheckedAtMs = accountsCheckedAtMs - id,
        reactionIndex = reactionIndex - id,
        restoredChats = restoredChats - id,
        firstIds = firstIds - id,
        waitingSends = waitingSends - id,
        pendingOutgoingInvites = pendingOutgoingInvites.filterValues { it.again != id },
        localHistory = localHistory - id,
        waitingChanges = waitingChanges - id,
        rowsToDelete = rowsToDelete - id,
        expiringRows = expiringRows - id,
        historyInBackup = historyInBackup - id,
        backupKeepsSince = backupKeepsSince - nameOf(id),
        pendingGroupRegistrations = pendingGroupRegistrations - registrations.keys,
        pendingOwnerDecisions = pendingOwnerDecisions - decisions.keys,
        verifiedIntroductions = verifiedIntroductions - tokens,
        publishedInviteOffers = publishedInviteOffers.filterValues { it.again != id } - tokens,
        ringing = ringing?.takeIf { it.conversationId != id },
        unnotifiedIncomingKeys = unnotifiedIncomingKeys.filterNot { it.startsWith("msg|$id|") },
        waitingGroupEvents = waitingGroupEvents.mapValues { (_, events) -> events.filter { it.groupIdHex != id } }.filterValues { it.isNotEmpty() },
        peerStatementsJson = statements,
        verifiedContacts = if (isKnown) verifiedContacts else verifiedContacts - person,
        accountNews = if (hasChat) accountNews else accountNews - person,
        newsReadAtMs = if (hasChat) newsReadAtMs else newsReadAtMs - person,
        // They stay blocked, and the list of blocked people still has a name for them.
        blockedNames = if (person in blockedAccounts) mapOf(person to chat.title) + blockedNames else blockedNames,
        leftOwnRecordOn = leftOwnRecordOn + (meta?.allServers().orEmpty() - own),
        deletedChats = deletedChats + (tag to (group?.shared?.key?.number ?: if (chat.isGroup) STAYS_AWAY else 0L)),
        accountsToDelete = accountsToDelete + accounts,
        restoredToDelete = restoredToDelete + listOfNotNull(toOpen),
        chatsToErase = chatsToErase + (id to files),
        appState = appState.copy(
            conversations = chats,
            lostFiles = appState.lostFiles.filterValues { it.chat != id },
            chatsCutOff = appState.chatsCutOff - id,
            activeConversationId = appState.activeConversationId?.takeIf { it != id },
            pendingRequests = appState.pendingRequests.filter { it.token !in tokens },
            lastSyncLabel = "Chat deleted",
        ),
    )
    return (if (hasChat) next else next.withoutWaitingFor(listOf(person))).withoutChatInBackup(chat, nameOf(id), meta, nowMs).withPicturesInUse()
}

/** Notes that everything of this chat has to leave the backup. */
private fun PersistedBetaBundle.withoutChatInBackup(chat: BetaConversation, name: String, meta: ConversationCryptoMeta?, nowMs: Long): PersistedBetaBundle {
    val tag = backupChat(name)
    val oldest = chat.messages.minOfOrNull { it.createdAtMs } ?: Long.MAX_VALUE
    // Nothing older has to be looked through for a chat that began on this phone.
    val fromMs = if (meta != null && meta.startedAtMs > 0) hiddenFrom(minOf(meta.startedAtMs, oldest)).coerceAtLeast(0L) else 0L
    val mark = wholeChat(name, maxOf(nowMs, chat.messages.maxOfOrNull { it.createdAtMs } ?: 0L))
    fun isOfChat(id: String) = id.startsWith("$tag:")
    val inBackup = hiddenInBackup.filterKeys { !isOfChat(it) }
    val fromBackup = hiddenFromBackup.filterNotTo(LinkedHashSet(), ::isOfChat)
    return copy(
        archivedMessageEventIds = archivedMessageEventIds.filterNot(::isOfChat),
        partlySentInBackup = partlySentInBackup.filterNotTo(HashSet(), ::isOfChat),
        hiddenInBackup = if (appState.messageBackupEnabled) inBackup + (mark to fromMs) else inBackup,
        hiddenFromBackup = if (appState.messageBackupEnabled) fromBackup else fromBackup + mark,
    )
}

/** [server] deleted this [account], or never had it. */
internal fun PersistedBetaBundle.withAccountGone(account: ChatAccount, server: String): PersistedBetaBundle = copy(
    accountsToDelete = accountsToDelete.mapNotNull {
        if (it.account.namespace != account.namespace) it else it.copy(dueAtMs = it.dueAtMs - server).takeIf { left -> left.dueAtMs.isNotEmpty() }
    },
)

/** [one] now has keys of this phone, so its secret goes and every server of it is told like any other account. */
internal fun PersistedBetaBundle.withKeysToDelete(one: RestoredToDelete, account: ChatAccount, nowMs: Long, later: () -> Long): PersistedBetaBundle {
    if (one !in restoredToDelete) return this
    val servers = (account.on + one.on.servers).map(::clean).filter(String::isNotEmpty).distinct()
    return copy(
        restoredToDelete = restoredToDelete - one,
        accountsToDelete = accountsToDelete + AccountToDelete(account, servers.associateWith { nowMs + later() }),
    )
}

/** A server that is gone for good must not be asked forever. */
internal fun PersistedBetaBundle.withoutHopelessDeletions(nowMs: Long): PersistedBetaBundle {
    val accounts = accountsToDelete.mapNotNull { one ->
        one.copy(dueAtMs = one.dueAtMs.filterValues { nowMs - it < GIVEN_UP_MS }).takeIf { it.dueAtMs.isNotEmpty() }
    }
    val toOpen = restoredToDelete.filter { nowMs - it.atMs < GIVEN_UP_MS }
    val letters = lastLetters.filter { nowMs < it.untilMs }
    return if (accounts == accountsToDelete && toOpen == restoredToDelete && letters == lastLetters) this
    else copy(accountsToDelete = accounts, restoredToDelete = toOpen, lastLetters = letters)
}

/** What each box of a group still has to get, so that the others hear that this phone left. */
private fun GroupSecrets.lastLetters(nowMs: Long): List<LastLetter> =
    boxes.mapNotNull { known -> nextFor(known.box.id)?.let { LastLetter(known.box, it.message, nowMs + MESSAGE_WAITS_MS) } }

/** True if the server has it or the box is gone. */
@OptIn(ExperimentalEncodingApi::class)
private suspend fun AndroidHaydnBetaController.post(letter: LastLetter): Boolean {
    if (!mayContact(letter.box.server)) return false
    return try {
        relayClientForChat(letter.box.server).postToBox(letter.box, Base64.decode(letter.message), keepSeconds = 0)
        true
    } catch (_: IOException) {
        false
    }
}

/**
 * First the group is left, if this phone is still in one, and without that nothing is deleted. Then the chat goes in one save, so
 * it is never half there.
 */
internal suspend fun AndroidHaydnBetaController.deleteChatNow(id: String) {
    if (synchronized(callSm) { callSm.state }.let { it.conversationId == id && it.phase != CallPhase.IDLE }) endActiveCall("chat deleted")
    if (state.value.conversations.firstOrNull { it.id == id }?.isGroup != true) return serializedTx { eraseChatLocked(id, emptyList()) }
    // Nothing else goes into the boxes in between.
    groupWork.posting(id).withLock {
        val letters = urgentTx {
            val now = PlatformCrypto.nowEpochMillis()
            val open = bundle.openGroups().firstOrNull { it.groupIdHex == id }
            if (open == null) return@urgentTx bundle.smallGroups[id]?.takeIf { !it.ownerLostReadOnly }?.shared?.lastLetters(now).orEmpty()
            val before = open.shared.copy(posts = emptyList())
            val told = before.withLetter(id, bundle.appState.meAccountIdHex, GroupLetter.Leave, now, introFor(id))
            // Its key is just being changed.
            if (before.current.isNotEmpty() && told.lastLetters(now).isEmpty()) throw NotDoneException(HaydnErrorCopy.GROUP_NOT_LEFT)
            told.lastLetters(now)
        }
        val isOpen = serializedTx { bundle.openGroups().any { it.groupIdHex == id } }
        val told = withTimeoutOrNull(LEAVING_MS) {
            coroutineScope { letters.map { async { it.takeIf { letter -> post(letter) } } }.awaitAll() }.filterNotNull()
        }.orEmpty()
        if (isOpen && letters.isNotEmpty() && told.isEmpty()) throw NotDoneException(HaydnErrorCopy.GROUP_NOT_LEFT)
        serializedTx { eraseChatLocked(id, letters - told.toSet()) }
    }
}

private fun AndroidHaydnBetaController.eraseChatLocked(id: String, letters: List<LastLetter>) {
    val chat = bundle.appState.conversations.firstOrNull { it.id == id } ?: return
    val files = filesOf(chat)
    // Here nothing goes out from now on, also if the save doesn't work.
    val wasFenced = id in liveFencedConversations
    liveFencedConversations += id
    try {
        saveOrReload(
            save = { commitBundle(bundle.withoutChat(id, PlatformCrypto.nowEpochMillis(), files, ::laterMs).let { it.copy(lastLetters = it.lastLetters + letters) }) },
            reload = ::reloadState,
            isSaved = { bundle.appState.conversations.none { it.id == id } },
        )
    } finally {
        if (!wasFenced) liveFencedConversations -= id
    }
    hydratedOlderMessages.remove(id)
    chatsLostByServer -= id
    refusedChats -= id
    shortUses.signsSaveAgain(hasDeleted = true)
    // It is deleted. What doesn't work now is done with the next sync.
    runCatching {
        stateStore.pictures.keepOnly(bundle.appState.pictures.values.toSet())
        eraseDeletedChats()
    }
}

/** In the state or in a page. */
private fun AndroidHaydnBetaController.filesOf(chat: BetaConversation): List<ChatFile> =
    (chat.messages + bundle.localHistory[chat.id]?.pages.orEmpty().flatMap { runCatching { stateStore.readHistoryPage(chat.id, it.file) }.getOrNull().orEmpty() })
        .mapNotNull { it.file }.distinctBy { it.id }

/** Copies of files, and the keys and messages in the SDK's folders. What can't be erased now is tried again, also after the app was closed. */
private fun AndroidHaydnBetaController.eraseDeletedChats() {
    val gone = bundle.chatsToErase
    if (gone.isEmpty()) return
    if (cachedEndpointKey?.groupIdHex in gone) closeCachedEndpoint()
    for ((chat, files) in gone) for (file in files) stateStore.forgetFile(chat, file)
    val left = eraseKeysOfOldChats(gone.keys)
    if (left != gone.keys || gone.values.any { it.isNotEmpty() }) commitBundle(bundle.copy(chatsToErase = left.associateWith { emptyList() }))
}

/** What is left to do for deleted chats, also after the app was closed. A server that doesn't answer is asked again later. */
internal suspend fun AndroidHaydnBetaController.finishDeletedChats() {
    val now = PlatformCrypto.nowEpochMillis()
    bundle.withoutHopelessDeletions(now).let { if (it !== bundle) commitBundle(it) }
    eraseDeletedChats()
    fun maySend(server: String) = now >= (closeRetryAtMs[server] ?: 0L) && !serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(server)) && mayContact(server)
    for (letter in bundle.lastLetters) {
        val server = clean(letter.box.server)
        if (!maySend(server)) continue
        if (post(letter)) commitBundle(bundle.copy(lastLetters = bundle.lastLetters - letter)) else closeRetryAtMs[server] = now + TRY_AGAIN_MS
    }
    for (one in bundle.accountsToDelete) for ((server, dueAtMs) in one.dueAtMs) {
        if (now < dueAtMs || !maySend(server)) continue
        val isGone = try {
            deleteChatAccount(server, one.account)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (isGone) commitBundle(bundle.withAccountGone(one.account, server)) else closeRetryAtMs[server] = now + TRY_AGAIN_MS
    }
    controllerScope.launch { runCatching { openRestoredToDelete() } }
}

/** Makes keys for them. From then on they are deleted like any other account, each server at a time of its own. */
private suspend fun AndroidHaydnBetaController.openRestoredToDelete() = goingOn.withLock {
    val now = PlatformCrypto.nowEpochMillis()
    val one = serializedTx { bundle.restoredToDelete.firstOrNull { now >= it.atMs && now >= (closeRetryAtMs[it.on.account] ?: 0L) } } ?: return@withLock
    try {
        val made = publishChatAccount(accountAgain(one.on, one.opened), one.on.servers)
        serializedTx { if (one in bundle.restoredToDelete) commitBundle(bundle.withKeysToDelete(one, made, now, ::laterMs)) }
    } catch (e: IOException) {
        closeRetryAtMs[one.on.account] = now + TRY_AGAIN_MS
    }
}

private suspend fun AndroidHaydnBetaController.deleteChatAccount(server: String, account: ChatAccount): Boolean {
    val id = account.accountIdHex
    val relay = relayClientFor(listOf(server), through = bundle.appState.relayUrls)
    val statementProof: (ByteArray) -> OperatorProofSigner = { body ->
        proofSigner("POST", "/v1/accounts/$id/statements?chat=1", body, account)
    }
    return relay.deletesAccount(server, account, proofSigner("POST", "/v1/accounts/$id/delete", me = account), statementProof)
}

internal val ACCOUNT_IS_GONE = setOf(204, 404, 410)

/** Whether [server] no longer has this [account]. A 401 can also mean that it has an older list of phones, or that a clock is wrong. */
internal suspend fun HttpRelayClient.deletesAccount(
    server: String,
    account: ChatAccount,
    proof: OperatorProofSigner,
    statementProof: ((ByteArray) -> OperatorProofSigner)? = null,
): Boolean {
    val id = account.accountIdHex
    val code = deleteAccount(server, id, proofForOp = proof)
    if (code != 401) return code in ACCOUNT_IS_GONE
    when (accountStatus(server, id)) {
        404, 410 -> return true
        200 -> publishAccountStatement(id, account.statementJson, requireAllOperators = true, allowOutage = false, forChat = true, proofForOp = statementProof)
        else -> return false
    }
    return deleteAccount(server, id, proofForOp = proof) in ACCOUNT_IS_GONE
}
