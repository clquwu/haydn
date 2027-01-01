package chat.haydn.shared

import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * An account that is only for one Space, so that neither its servers nor the people there can connect it with the user's
 * real account, chats or other Spaces.
 *
 * Only with its secret can a restored phone get back in, and an owner who lost it would lose the Space. So it is in the
 * encrypted contact list, but locked: only the 24 words open it, see [AccountLock].
 */
@Serializable
data class SpaceAccount(
    /** Its secret, see [AccountLock]. */
    val locked: String,
    /** Every hub that knows it. After the user left, the name and the posts are still there. */
    val hubs: List<String> = emptyList(),
    /** Null after a restore, until a hub has let this phone in. */
    val keys: ChatAccount? = null,
    /** What this phone asks servers for calls with, for voice channels. They know neither the Space nor the real account. */
    val callsAs: ChatAccount? = null,
    /** The user deleted the Space, so its hubs can forget the account. */
    val isOver: Boolean = false,
    val accountIdHex: String = "",
    /** The secret in base64. Only after a restore, until there are [keys]. */
    val opened: String = "",
)

/** A Space in the making. An account makes exactly one, so a hub that has one of this account made it in an earlier try. */
@Serializable
data class NewSpace(
    val account: SpaceAccount,
    /** Hubs that may have made it although their answer got lost, see [makeOnce]. */
    val unsureHubs: Set<String> = emptySet(),
)

/** All of them, also for Spaces that aren't on this phone any more, and for one that no hub has confirmed yet. */
internal fun PersistedBetaBundle.allSpaceAccounts(): List<SpaceAccount> = spaceAccounts.values + newSpaces.values.map { it.account }

/** Whose keys this phone still needs. */
internal fun PersistedBetaBundle.accountsWithKeys(): List<ChatAccount> = chatAccounts() + allSpaceAccounts().mapNotNull { it.keys }

/**
 * Where each account is known: also on hubs that this phone hears of later, for example when the owner adds one. Leaving a
 * Space forgets where it was, but its hubs keep the name and the posts.
 */
internal fun PersistedBetaBundle.rememberingSpaceHubs(): PersistedBetaBundle = appState.spaces.fold(this) { bundle, space ->
    val hubs = listOf(space.activeHubUrl) + space.agreedHubs.orEmpty() + space.leavingHubs.keys
    bundle.withSpaceAccount(space.id) { hubs.filter(String::isNotBlank).fold(it, SpaceAccount::knownAt) }
}

internal fun PersistedBetaBundle.withSpaceAccount(spaceId: String, change: (SpaceAccount) -> SpaceAccount): PersistedBetaBundle {
    val account = spaceAccounts[spaceId] ?: return this
    val next = change(account)
    return if (next == account) this else copy(spaceAccounts = spaceAccounts + (spaceId to next))
}

/** Nothing about a Space may ever go out under another account, so there is no other one to fall back to. */
private fun PersistedBetaBundle.keysOf(spaceId: String): ChatAccount = spaceAccounts[spaceId]?.keys ?: throw IOException("The account of this Space is gone")

/** Asks servers as the user in [spaceId]. */
internal fun AndroidHaydnBetaController.spaceClient(spaceId: String, runningCalls: RunningCalls? = null): HttpSpaceClient =
    spaceClientOf(bundle.keysOf(spaceId), runningCalls)

internal fun AndroidHaydnBetaController.spaceClientOf(keys: ChatAccount, runningCalls: RunningCalls? = null): HttpSpaceClient = HttpSpaceClient(
    me = keys.accountIdHex,
    proxy = { WayOut.current().proxy },
    statementJsonProvider = { keys.statementJson },
    proofSigner = { method, originAuthority, routeTarget, body -> signHttpRequestProof(method, originScopedTarget(originAuthority, routeTarget), body, keys) },
    tokensByHub = spaceSessionTokens,
    outages = spaceHubUpkeep.outages,
    compute = { account, bits -> accountWorks.compute(account, bits) },
    runningCalls = runningCalls,
)

internal fun AndroidHaydnBetaController.newSpaceAccount(): SpaceAccount =
    newChatAccount().let { SpaceAccount(it.locked, keys = it.copy(locked = ""), accountIdHex = it.accountIdHex) }

/** Saves that [hub] knows the account before it hears of it, because deleting has to reach that hub even if its answer gets lost. */
internal fun SpaceAccount.knownAt(hub: String): SpaceAccount =
    (canonicalizeOperatorOriginUrl(hub) ?: hub.trim().trimEnd('/')).let { if (it in hubs) this else copy(hubs = hubs + it) }

/**
 * The account for [spaceId], saved before any server hears of it. Whoever joins again is the same as before, also for
 * those who banned them.
 */
internal suspend fun AndroidHaydnBetaController.accountToJoin(spaceId: String): ChatAccount {
    val isNew = serializedTx {
        (spaceId !in bundle.spaceAccounts).also { if (it) commitBundle(bundle.copy(spaceAccounts = bundle.spaceAccounts + (spaceId to newSpaceAccount()))) }
    }
    return if (isNew) bundle.keysOf(spaceId) else spaceKeys(spaceId)
}

/** Those of an account that exists. After a restore they are made when they are needed first. */
internal suspend fun AndroidHaydnBetaController.spaceKeys(spaceId: String): ChatAccount = spaceHubUpkeep.inTurn("keys $spaceId") {
    val account = serializedTx { bundle.spaceAccounts[spaceId] } ?: throw IOException("The account of this Space is gone")
    account.keys ?: keysAgain(spaceId, account)
}

/**
 * New keys after a restore. A hub that knows the account only lets this phone in with a device list that follows from the
 * one it has, so it shows that one. The phone before isn't in the new list any more.
 */
private suspend fun AndroidHaydnBetaController.keysAgain(spaceId: String, account: SpaceAccount): ChatAccount {
    if (account.opened.isEmpty()) throw NotDoneException(HaydnErrorCopy.WORDS_FOR_SPACE)
    val secret = Base64.decode(account.opened)
    val keys = try {
        val new = accountFrom(secret)
        if (new.accountIdHex != account.accountIdHex) {
            eraseChatAccount(new.namespace)
            throw IOException("This isn't the secret of the account")
        }
        val lists = spaceClientOf(new).deviceListsOn(account.hubs)
        if (lists.isEmpty()) new else {
            eraseChatAccount(new.namespace)
            // One that this account didn't sign can't be followed. A single bad hub must not lock the user out with that.
            lists.firstNotNullOfOrNull { runCatching { accountFrom(secret, before = it) }.getOrNull() } ?: throw IOException("No hub has a device list of this account that is right")
        }
    } finally {
        secret.fill(0)
    }
    serializedTx { commitBundle(bundle.withSpaceAccount(spaceId) { it.copy(keys = keys, opened = "") }) }
    return keys
}

/**
 * What [hubs] have as the devices of this account, the newest list first, or none if nobody knows it. All of them are asked,
 * because one can have an old list, and those with a newer one wouldn't let in a phone that goes on from there. A hub that
 * doesn't know the account isn't signed in to: it would take the new phone as the first one.
 */
internal suspend fun HttpSpaceClient.deviceListsOn(hubs: List<String>): List<String> {
    val lists = mutableSetOf<String>()
    var isTaken = false
    var silent: IOException? = null
    for (hub in hubs) try {
        when (val status = accountStatus(hub)) {
            404, 410 -> continue
            200 -> obtainSessionToken(hub)
            else -> throw SpaceHttpStatusException(status, "Space node HTTP $status")
        }
        // It took this phone's list, so it had none that says otherwise.
        isTaken = true
    } catch (e: SpaceHttpStatusException) {
        e.deviceList?.let(lists::add) ?: run { silent = e }
    } catch (e: IOException) {
        silent = e
    }
    // Nobody can go on without knowing what a hub has.
    if (lists.isEmpty() && !isTaken) silent?.let { throw it }
    return lists.sortedByDescending { list -> runCatching { Json.parseToJsonElement(list).jsonObject.getValue("revision").jsonPrimitive.long }.getOrDefault(-1) }
}

/** Servers forget an account for calls after 30 days, and it goes with the Space. */
internal suspend fun AndroidHaydnBetaController.accountForVoice(spaceId: String): ChatAccount {
    val before = bundle.spaceAccounts[spaceId]?.callsAs?.takeIf { PlatformCrypto.nowEpochMillis() - it.createdAtMs in 0 until SPARE_LIFE_MS }
    val servers = serversForCalls()
    if (before != null && servers.all { it in before.on }) return before
    val known = if (before == null) takeChatAccount(servers) else publishChatAccount(before, servers)
    commitBundle(bundle.withoutSpare(known).withSpaceAccount(spaceId) { it.copy(callsAs = known.copy(locked = "")) })
    return known
}

/** After the user deleted a Space. A hub that doesn't answer is asked again later. */
internal suspend fun AndroidHaydnBetaController.dropAccountsOfDeletedSpaces(calls: RunningCalls? = null) {
    for ((spaceId, account) in bundle.spaceAccounts.filterValues { it.isOver }) {
        val client = quietly { spaceClientOf(spaceKeys(spaceId), calls) } ?: continue
        val left = client.deleteOn(account.hubs, spaceId)
        serializedTx { commitBundle(bundle.withAccountLeftOn(spaceId, left)) }
    }
}

/** Returns those [hubs] that may still have the account. */
internal suspend fun HttpSpaceClient.deleteOn(hubs: List<String>, spaceId: String): List<String> = hubs.filter { hub ->
    quietly { if (accountStatus(hub) !in listOf(404, 410)) deleteAccount(hub, spaceId, agreed = setOf(spaceId)) } == null
}

/** Its secret is only forgotten once no hub has it any more. */
internal fun PersistedBetaBundle.withAccountLeftOn(spaceId: String, hubs: List<String>): PersistedBetaBundle =
    if (hubs.isEmpty()) copy(spaceAccounts = spaceAccounts - spaceId) else withSpaceAccount(spaceId) { it.copy(hubs = hubs) }
