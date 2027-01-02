package chat.haydn.shared

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.coppice.client.CoppiceAccount
import org.coppice.client.CoppiceIdentity
import org.coppice.client.CoppiceKeyStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * An account that is only for one chat, so that no server can see which chats belong to the same person.
 *
 * The real account signs that this one is hers, but only inside of what the other phone can open, see `ChatIdentity.kt`.
 * Servers know this one like any other account. Only a restored phone needs its secret again, so that is [locked].
 */
@Serializable
data class ChatAccount(
    val accountIdHex: String,
    val deviceIdHex: String,
    val statementJson: String,
    val namespace: String,
    val createdAtMs: Long,
    /** The servers that know it. */
    val on: List<String> = emptyList(),
    /** Its secret, see [AccountLock]. Empty if this phone can't lock anything, and in accounts that never go on after a restore. */
    val locked: String = "",
    /** Earlier signed device-list revisions so a server that has not seen this account yet can replay from revision 1. */
    val earlierStatements: List<String> = emptyList(),
)

/** Made ahead, so that a new chat doesn't have to wait for the computation and that nobody sees when it began. */
internal const val SPARE_ACCOUNTS = 3

/** Servers forget an account that had no chat for 30 days. */
internal const val SPARE_LIFE_MS = 20L * 24 * 3_600_000

private const val NAMESPACE = "haydn.chat.account."

/** See [ChatAccountNames]. */
internal const val CHAT_ACCOUNT_NAMES = "haydn-chat-accounts"

/** Something else may just be about to save an account that nobody uses yet. */
private const val MAY_BE_NEW_MS = 3_600_000L

/** The user's account in the chat [group], also while it is being set up. */
internal fun PersistedBetaBundle.accountOf(group: String): ChatAccount? =
    conversationMeta[group]?.me ?: pendingGroupRegistrations.values.firstOrNull { it.groupIdHex == group }?.me

/** The account of the chat or invite that this address names. */
internal fun PersistedBetaBundle.accountNamedIn(target: String): ChatAccount? = IDS.findAll(target).firstNotNullOfOrNull { (id) ->
    accountOf(id) ?: publishedInviteOffers[id]?.me ?: pendingOutgoingInvites[id]?.me
}

private val IDS = Regex("(?<![0-9a-f])([0-9a-f]{64}|[0-9a-f]{32})(?![0-9a-f])")

private operator fun MatchResult.component1(): String = groupValues[1]

/** Who servers and the keys of this chat know the user as. */
internal fun PersistedBetaBundle.mySide(chat: ConversationCryptoMeta): String = chat.me.accountIdHex

internal fun PersistedBetaBundle.myStatement(chat: ConversationCryptoMeta): String = chat.me.statementJson

/** Of the other person's account in this chat. */
internal fun PersistedBetaBundle.peerStatement(chat: ConversationCryptoMeta): String? = peerStatementsJson[chat.peerSide]

/**
 * What an account is for. In a group each phone has one for each of these, never that of a chat and never the real one:
 * right after a file something is put into the group's box, so the server could connect the group with a chat. A server for
 * calls sees the IP address, which it must not connect with the files. So calls in a private chat have one of their own,
 * too, and its files are from the account of the chat.
 *
 * What stays: the files that one member sent to a group within some weeks are all from one account. Who that is nobody
 * learns from it, neither the server nor the others in the group.
 */
internal enum class AccountUse { FILES, CALLS }

/** Null if this phone still has to get one. Servers forget it 30 days after they heard of it, and with it its files, which stay for a week. */
internal fun PersistedBetaBundle.accountFor(use: AccountUse, conversation: String, now: Long): ChatAccount? {
    val chat = conversationMeta[conversation]
    if (chat != null && use == AccountUse.FILES) return chat.me
    val group = smallGroups[conversation]
    return (if (use == AccountUse.FILES) group?.sendsAs else if (chat != null) chat.callsAs else group?.callsAs)?.takeIf { now - it.createdAtMs in 0 until SPARE_LIFE_MS }
}

/**
 * A server that only passes requests on sees the IP address. It must never learn which accounts belong to that, except for one
 * that is only for calls. Or for a chat that is kept there after all, because somebody entered that server by hand.
 */
internal fun PersistedBetaBundle.mayLearnOf(account: ChatAccount, server: String, choice: ServerChoice): Boolean {
    if (!choice.onlyPassesOn(server)) return true
    val target = OhttpRoutingPolicy.normalizeOrigin(server)
    if (appState.relayUrls.any { OhttpRoutingPolicy.normalizeOrigin(it) == target }) return true
    val chats = conversationMeta.values.filter { it.me.namespace == account.namespace }
    if (chats.isNotEmpty()) return chats.any { chat -> listOf(chat.originOperatorUrl, chat.secondOperatorUrl).any { OhttpRoutingPolicy.normalizeOrigin(it) == target } }
    return smallGroups.values.none { it.sendsAs?.namespace == account.namespace } && allSpaceAccounts().none { it.keys?.namespace == account.namespace }
}

internal fun PersistedBetaBundle.withAccountFor(use: AccountUse, conversation: String, account: ChatAccount): PersistedBetaBundle {
    val next = withoutSpare(account)
    next.conversationMeta[conversation]?.let { return next.copy(conversationMeta = next.conversationMeta + (conversation to if (use == AccountUse.FILES) it.copy(me = account) else it.copy(callsAs = account.copy(locked = "")))) }
    val group = next.smallGroups.getValue(conversation)
    return next.copy(smallGroups = next.smallGroups + (conversation to if (use == AccountUse.FILES) group.copy(sendsAs = account.copy(locked = "")) else group.copy(callsAs = account.copy(locked = ""))))
}

/** Whoever archived a chat, left a group or was removed needs these no more. The maker's other one still closes the boxes. */
internal fun PersistedBetaBundle.withoutAccountsOfClosedChats(): PersistedBetaBundle {
    val over = appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    val chats = conversationMeta.filter { (id, chat) -> id in over && chat.callsAs != null }
    val open = openGroups().mapTo(HashSet()) { it.groupIdHex }
    val groups = smallGroups.filter { (id, group) -> id !in open && (group.sendsAs != null || group.callsAs != null) }
    return if (chats.isEmpty() && groups.isEmpty()) this else copy(
        conversationMeta = conversationMeta + chats.mapValues { (_, chat) -> chat.copy(callsAs = null) },
        smallGroups = smallGroups + groups.mapValues { (_, group) -> group.copy(sendsAs = null, callsAs = null) },
    )
}

/** What only an account that was made for a chat, a group or a Space may ask for. With the real one, a server would learn whose it is. */
internal fun isOnlyForChatAccounts(target: String): Boolean = CHAT_ROUTES.any { it in target }

private val CHAT_ROUTES = listOf("/v1/blobs/", "/v1/delivery/", "/v1/invites", "/v1/boxes", "/v1/mailbox/", "/v1/owner/", "/v1/spaces", "/v1/session", "/v1/news", "/v1/turn/")

/** Those that a new chat can still use. */
internal fun PersistedBetaBundle.goodSpares(now: Long): List<ChatAccount> = spareAccounts.filter { now - it.createdAtMs in 0 until SPARE_LIFE_MS }

internal fun PersistedBetaBundle.withoutSpare(account: ChatAccount?): PersistedBetaBundle =
    if (account == null) this else copy(spareAccounts = spareAccounts.filterNot { it.namespace == account.namespace })

/** Every account of a chat that this phone still needs. */
internal fun PersistedBetaBundle.chatAccounts(): List<ChatAccount> =
    spareAccounts + conversationMeta.values.flatMap { listOfNotNull(it.me, it.callsAs) } + pendingOutgoingInvites.values.map { it.me } +
        pendingOutgoingHandles.values.flatMap { listOf(it.me, it.askedBy) } + publishedInviteOffers.values.map { it.me } +
        pendingGroupRegistrations.values.map { it.me } + smallGroups.values.flatMap { listOfNotNull(it.me, it.sendsAs, it.callsAs) } +
        allSpaceAccounts().mapNotNull { it.callsAs } + accountsToDelete.map { it.account } + restoredChats.values.mapNotNull { it.keys }

/** Only on this phone so far. Servers get it with [publishChatAccount]. Its secret only leaves this function locked. */
internal fun AndroidHaydnBetaController.newChatAccount(): ChatAccount {
    val seed = PlatformCrypto.randomBytes(64)
    return try {
        val account = accountFrom(seed)
        val lock = bundle.accountLockHex
        if (lock.isEmpty()) account else account.copy(locked = AccountLock.lock(lock, account.accountIdHex, seed))
    } finally {
        seed.fill(0)
    }
}

/** Makes keys for this phone. [before] is the newest device list of an account that already exists, which this phone replaces all of. */
internal fun AndroidHaydnBetaController.accountFrom(seed: ByteArray, before: String? = null): ChatAccount {
    val namespace = NAMESPACE + PlatformCrypto.randomBytes(16).toHexLower()
    // Before there is anything, so that nothing is left behind.
    chatAccountNames.add(namespace)
    val seedHex = seed.toHexLower()
    val config = JSONObject()
        .put("version", 1)
        .put("path", accountLeasePath(namespace).absolutePath)
        .put("namespace", namespace)
        .put("application", HaydnConstants.IDENTITY_NAMESPACE)
        .put("deployment", deploymentHex)
        .put("mode", JSONObject().put("kind", "create").put("seed", seedHex))
        .toString().toByteArray()
    try {
        sdkRoom.use("new account", free = 2, make = { CoppiceAccount.open(config, accountKeyStore(namespace)) }) { account ->
            val status = decodeOk(account.call("""{"op":"status"}""".toByteArray()))
            val device = status.getString("device_id")
            fun observe(statement: String) = decodeOk(account.call(JSONObject().put("op", "observe").put("statement", JSONObject(statement)).toString().toByteArray()))
            before?.let(::observe)
            val enroll = (if (before == null) JSONObject().put("op", "enrollment")
                else JSONObject().put("op", "change_devices").put("devices", JSONArray().put(status.getJSONObject("device"))).put("previous", JSONObject(before)))
                .put("seed", seedHex).toString().toByteArray()
            val statement = try {
                decodeOk(account.call(enroll)).getJSONObject("statement").toString()
            } finally {
                enroll.fill(0)
            }
            // The statement only has the public key.
            val derive = JSONObject().put("op", "derive").put("application", HaydnConstants.IDENTITY_NAMESPACE).put("seed", seedHex).toString().toByteArray()
            val id = try {
                decodeOk(CoppiceIdentity.call(derive)).getString("account")
            } finally {
                derive.fill(0)
            }
            verifyStatementJsonAndMeta(id, statement, previousJson = before)
            // It only makes invites and joins chats once it knows its own statement.
            observe(statement)
            return ChatAccount(id, device, statement, namespace, PlatformCrypto.nowEpochMillis())
        }
    } catch (e: Throwable) {
        eraseChatAccount(namespace)
        throw e
    } finally {
        config.fill(0)
    }
}

/** Tells [servers] about it, except for those that know it. One of them has to answer. */
internal suspend fun AndroidHaydnBetaController.publishChatAccount(account: ChatAccount, servers: List<String>, holdsUpNobody: Boolean = false): ChatAccount {
    val asked = (servers.map { it.trim().trimEnd('/') }.distinct() - account.on.toSet()).filter { bundle.mayLearnOf(account, it, serverChoice) }
    // All at once: somebody may wait for a call, and one that hangs shouldn't hold up the others.
    val answers = coroutineScope {
        asked.map { server ->
            val relay = relayClientFor(listOf(server), through = bundle.appState.relayUrls, holdsUpNobody = holdsUpNobody)
            async {
                try {
                    relay.publishAccountStatement(
                        account.accountIdHex,
                        account.statementJson,
                        requireAllOperators = true,
                        allowOutage = false,
                        forChat = true,
                        earlierStatements = account.earlierStatements,
                        proofForOp = { body ->
                            proofSigner("POST", "/v1/accounts/${account.accountIdHex}/statements?chat=1", body, account)
                        },
                    )
                    toldAtMs[account.namespace + server] = PlatformCrypto.nowEpochMillis()
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e
                }
            }
        }.awaitAll()
    }
    val known = account.copy(on = account.on + asked.filterIndexed { i, _ -> answers[i] == null })
    if (known.on.isEmpty()) throw answers.lastOrNull() ?: IOException("No server for this chat")
    return known
}

/**
 * An account for a new chat on [servers]. Whoever stores it has to take it out of the spare ones in the same commit, see
 * [withoutSpare]. One that never gets stored is erased with [eraseUnusedChatAccounts].
 */
internal suspend fun AndroidHaydnBetaController.takeChatAccount(servers: List<String>): ChatAccount {
    val now = PlatformCrypto.nowEpochMillis()
    val wanted = servers.map { it.trim().trimEnd('/') }.toSet()
    val spare = bundle.goodSpares(now).maxByOrNull { spare -> spare.on.count { it in wanted } }
    return publishChatAccount(spare ?: newChatAccount(), servers)
}

/** The same one again if answering request [key] was cut off. */
internal suspend fun AndroidHaydnBetaController.accountForAnswer(key: String, server: String): ChatAccount =
    bundle.pendingGroupRegistrations[key]?.me ?: takeChatAccount(listOf(server))

/** Who may help with calls. They take the shortest way, which may be over a server that keeps nothing. One of those is enough. */
internal fun AndroidHaydnBetaController.serversForCalls(): List<String> {
    val passer = serverChoice.run { nearestFirst(passers.filterNot { isDown(it) }, bundle.appState.meAccountIdHex, bundle.serverDelays::to).take(1) }
    return (passer + bundle.appState.relayUrls).map { it.trim().trimEnd('/') }.distinct().filter { !serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }
}

/** Asked for with [me], an account only for calls: these servers see the IP address and who talks to whom. */
internal suspend fun AndroidHaydnBetaController.askForCallServers(me: ChatAccount): List<TurnCredentials> =
    relayClient().fetchAllTurnCredentials(me.accountIdHex, proofSigner("GET", "/v1/turn/credentials", me = me), alsoAt = serverChoice.passers.filter { it in me.on })

/** Which account sends a file to [conversation] or calls there. The servers for that know it afterwards. It waits for a new one if there is none. */
internal suspend fun AndroidHaydnBetaController.accountFor(use: AccountUse, conversation: String): ChatAccount {
    requireOpenGroup(conversation)
    val chat = bundle.conversationMeta[conversation]
    val group = bundle.smallGroups[conversation]
    // Never the real one in its place.
    if (chat == null && group == null) throw IOException("There is no account for this chat")
    val before = bundle.accountFor(use, conversation, PlatformCrypto.nowEpochMillis())
    val servers = if (use == AccountUse.CALLS) serversForCalls() else (bundle.mediaServers(conversation) + bundle.appState.relayUrls)
        .map { it.trim().trimEnd('/') }.distinct().filter { !serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }
    val known = before?.let { tellAgain(it, servers, ofChat = chat?.takeIf { use == AccountUse.FILES }?.let { listOf(it.originOperatorUrl, it.secondOperatorUrl) }.orEmpty()) } ?: takeChatAccount(servers)
    if (known != before) commitBundle(bundle.withAccountFor(use, conversation, known))
    return known
}

/** A server that isn't one of the chat's forgets its account after 30 days, however often it was used. So it hears of it again. */
private suspend fun AndroidHaydnBetaController.tellAgain(account: ChatAccount, servers: List<String>, ofChat: List<String>): ChatAccount {
    val now = PlatformCrypto.nowEpochMillis()
    val own = ofChat.mapTo(HashSet()) { it.trim().trimEnd('/') }
    val missing = servers.filter { it !in account.on || it !in own && now - (toldAtMs[account.namespace + it] ?: 0L) !in 0 until TOLD_FOR_MS }
    if (missing.isEmpty()) return account
    val told = try {
        publishChatAccount(account.copy(on = emptyList()), missing).on
    } catch (e: IOException) {
        if (account.on.isEmpty()) throw e
        return account
    }
    return account.copy(on = (account.on + told).distinct())
}

private const val TOLD_FOR_MS = 24 * 3_600_000L

/**
 * Keeps a few ready. One at a time, because each needs some computing. That can take many seconds, so it has no turn
 * meanwhile, or nobody could read or send messages until it is done.
 */
internal fun AndroidHaydnBetaController.fillSpareAccounts() {
    val me = bundle.appState.meAccountIdHex
    if (me.isEmpty() || spareInMaking?.isActive == true) return
    val now = PlatformCrypto.nowEpochMillis()
    val good = bundle.goodSpares(now)
    if (good.size < bundle.spareAccounts.size) commitBundle(bundle.copy(spareAccounts = good))
    if (good.size >= SPARE_ACCOUNTS || now < spareAgainAtMs) return
    // Not all at the same moment, or a server could see that they belong together.
    spareAgainAtMs = now + SPARE_PAUSE_MS / 2 + PlatformCrypto.randomBytes(2).fold(0L) { sum, byte -> sum * 256 + (byte.toInt() and 0xff) } * SPARE_PAUSE_MS / 65_536
    val account = newChatAccount()
    val servers = bundle.appState.relayUrls.take(1)
    spareInMaking = controllerScope.launch {
        // If no server takes it, the next one is made later, and [eraseUnusedChatAccounts] erases this one.
        runCatching {
            val made = publishChatAccount(account, servers, holdsUpNobody = true)
            serializedTx {
                // The user's account can have been erased or replaced meanwhile, and the keys of this one with it.
                if (bundle.appState.meAccountIdHex == me && made.namespace in chatAccountNames.all()) {
                    commitBundle(bundle.copy(spareAccounts = bundle.spareAccounts + made))
                }
            }
        }
    }
}

private const val SPARE_PAUSE_MS = 120_000L

/** Tells the servers of each chat about its account. A server that was added later doesn't know it. */
internal suspend fun AndroidHaydnBetaController.shareChatAccounts(isLeft: (String) -> Boolean) {
    val archived = bundle.appState.conversations.filter { it.isReadOnlyArchive }.mapTo(HashSet()) { it.id }
    for ((group, chat) in bundle.conversationMeta) {
        val me = chat.me
        if (group in archived) continue
        val missing = listOf(chat.originOperatorUrl, chat.secondOperatorUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() && (it !in me.on || group in chatsLostByServer) && !isLeft(it) }
        // Its owner still has work to do there, see [settleServers].
        if (!chat.isOwner) chatsLostByServer.remove(group)
        if (missing.isEmpty()) continue
        val known = try {
            publishChatAccount(me.copy(on = me.on - missing.toSet()), missing)
        } catch (e: IOException) {
            continue
        }
        if (known != me) bundle.conversationMeta[group]?.let { commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (group to it.copy(me = known)))) }
    }
}

/** Before something is sent for [chat] to a server that may not know its account yet. */
internal suspend fun AndroidHaydnBetaController.shareChatAccount(chat: ConversationCryptoMeta, server: String) {
    val me = chat.me
    val target = server.trim().trimEnd('/')
    if (target in me.on && chat.groupIdHex !in chatsLostByServer) return
    val known = publishChatAccount(me.copy(on = me.on - target), listOf(target))
    if (target !in known.on) throw IOException("This server doesn’t know the account of the chat")
    bundle.conversationMeta[chat.groupIdHex]?.let { commitBundle(bundle.copy(conversationMeta = bundle.conversationMeta + (chat.groupIdHex to it.copy(me = known)))) }
}

/** The keys of chats that ended, and of accounts that no chat got. */
internal fun AndroidHaydnBetaController.eraseUnusedChatAccounts() {
    bundle.withoutAccountsOfClosedChats().let { if (it !== bundle) commitBundle(it) }
    val used = bundle.accountsWithKeys().mapTo(HashSet()) { it.namespace }
    val old = PlatformCrypto.nowEpochMillis() - MAY_BE_NEW_MS
    for ((namespace, madeAtMs) in chatAccountNames.all()) if (namespace !in used && madeAtMs < old) eraseChatAccount(namespace)
}

internal fun AndroidHaydnBetaController.eraseChatAccount(namespace: String) {
    if (!namespace.startsWith(NAMESPACE)) return
    val erased = runCatching {
        withAccountClosed(namespace) {
            invalidateCachedKeyStore(namespace)
            CoppiceKeyStore.eraseNamespace(appContext, namespace)
            stateFolder(namespace)?.deleteRecursively() ?: true
        }
    }
    if (erased.getOrDefault(false)) chatAccountNames.remove(namespace)
}

/** Every account that was ever made here and not erased yet. Written down apart from the state, which only knows those in use. */
internal class ChatAccountNames(private val file: File) {
    @Synchronized
    fun all(): Map<String, Long> = if (!file.exists()) emptyMap() else file.readLines().mapNotNull { line ->
        line.split(' ').takeIf { it.size == 2 }?.let { (name, at) -> at.toLongOrNull()?.let { name to it } }
    }.toMap()

    fun add(name: String) = change { it + (name to PlatformCrypto.nowEpochMillis()) }

    fun remove(name: String) = change { it - name }

    @Synchronized
    private fun change(to: (Map<String, Long>) -> Map<String, Long>) {
        val next = File(file.path + ".new")
        next.writeText(to(all()).entries.joinToString("") { (name, at) -> "$name $at\n" })
        if (!next.renameTo(file)) throw IOException("Could not note the accounts of chats")
    }
}
