package chat.haydn.shared

import android.os.SystemClock
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/*
 * What this phone does by itself in a Space after something the real account did: joining the Space chosen while setting up
 * the account, opening those from a backup again, and showing a new profile picture there. The real account only talks to
 * its servers through another one, but a Space's server sees the IP address. If both happened in the same moment, whoever
 * runs all of these servers could tell from the time alone whose IP address it is. So each Space turn has a random time of
 * its own, some hours later, unless the user is waiting for it and asks for it. Restored chats and own groups have their own
 * loop with a shorter pause, see [chatPauseMs].
 */
internal const val JOIN_CHOSEN = "join"

internal fun openAgain(spaceId: String) = "open $spaceId"

private const val PICTURE = "picture "

private const val KEYS = "keys "

/** New keys for an account whose secret is open since a restore, although the user isn't in the Space any more. Then the secret can go. */
internal fun newKeys(spaceId: String) = KEYS + spaceId

internal fun newPicture(spaceId: String) = PICTURE + spaceId

/** By name, when it is time. Something without a time is due. */
internal fun PersistedBetaBundle.spaceTurns(): Map<String, Long> =
    (listOfNotNull(JOIN_CHOSEN.takeIf { spaceToJoin.isNotEmpty() }) + pendingSpaceRestores.map { openAgain(it.spaceId) } + openWithoutUse().map(::newKeys) + chatsToOpen().map(::goOn)).associateWith { spaceTurnsAtMs[it] ?: 0L } +
        spaceTurnsAtMs.filterKeys { it.startsWith(PICTURE) }

/** Accounts of Spaces that nobody opens again, but whose secret is still open. */
internal fun PersistedBetaBundle.openWithoutUse(): Set<String> =
    spaceAccounts.filterValues { it.opened.isNotEmpty() }.keys - pendingSpaceRestores.mapTo(HashSet()) { it.spaceId }

/** Those that have a time already keep it. Times of what is over are forgotten. */
internal fun PersistedBetaBundle.withTurns(names: Collection<String>, nowMs: Long, laterMs: () -> Long): PersistedBetaBundle {
    val kept = spaceTurnsAtMs.filterKeys { it in spaceTurns() }
    return copy(spaceTurnsAtMs = kept + names.filterNot(kept::containsKey).associateWith { nowMs + laterMs() })
}

internal fun PersistedBetaBundle.withoutTurn(name: String): PersistedBetaBundle = copy(spaceTurnsAtMs = spaceTurnsAtMs - name)

/** One of those whose time has come, in no order. */
internal fun PersistedBetaBundle.dueTurn(nowMs: Long, isPaused: (name: String) -> Boolean, random: Random = Random.Default): String? =
    spaceTurns().filter { (name, atMs) -> SavedLater.isTime(atMs, nowMs) && !isPaused(name) }.keys.randomOrNull(random)

/** Its servers say that it isn't there, which can change. So they are asked again, but seldom. */
internal fun PersistedBetaBundle.askAgainSeldom(name: String, nowMs: Long, random: Random = Random.Default): PersistedBetaBundle = copy(
    pendingSpaceRestores = pendingSpaceRestores.map { if (openAgain(it.spaceId) == name) it.copy(isNowhere = true) else it },
    spaceTurnsAtMs = spaceTurnsAtMs + (name to nowMs + random.nextLong(DAY_MS / 2, 3 * DAY_MS / 2)),
)

/**
 * Syncs notice that a time has come, and in them the real account talks to its servers. So for Spaces there is another short
 * wait, and only one turn at a time. A phone that never leaves the app that long only waits for [quietMs] after a day, see
 * [SpaceNewsWait.quietMs].
 */
internal fun turnPauseMs(atMs: Long, nowMs: Long, quietMs: Long, random: Random = Random.Default): Long =
    if (atMs > 0L && nowMs - atMs > DAY_MS) quietMs else maxOf(quietMs, random.nextLong(MINUTE_MS, 5 * MINUTE_MS))

private const val MINUTE_MS = 60_000L
private const val DAY_MS = 24 * 60 * MINUTE_MS

/** Called with every sync, and doesn't hold it up. */
internal fun AndroidHaydnBetaController.takeSpaceTurn() {
    fun due() = System.currentTimeMillis().let { now -> bundle.dueSpaceTurn(now, { !spaceHubUpkeep.restorePauses.isOver(it, now) }) }
    val first = due() ?: return
    if (!state.value.isOnboarded || !spaceHubUpkeep.takingTurn.compareAndSet(false, true)) return
    controllerScope.launch {
        try {
            quietly {
                // In most tests on phones, nothing waits.
                if (laterMs() > 0) delay(turnPauseMs(bundle.spaceTurns()[first] ?: 0L, System.currentTimeMillis(), spaceNews.wait.quietMs(SystemClock.elapsedRealtime())))
                val name = due() ?: return@quietly
                val entry = bundle.pendingSpaceRestores.firstOrNull { openAgain(it.spaceId) == name }
                when {
                    // Signing in could bring back an account that is just being deleted.
                    state.value.accountDeletion != null -> Unit
                    name == JOIN_CHOSEN -> joinChosenSpace(byHand = false)
                    entry != null -> spaceHubUpkeep.restoring.withLock { openAgainNow(entry) }
                    name.startsWith(KEYS) -> tryTurn(name) { spaceKeys(name.removePrefix(KEYS)) }
                    else -> showNewPicture(name)
                }
            }
        } finally {
            spaceHubUpkeep.takingTurn.set(false)
        }
    }
}

internal fun PersistedBetaBundle.dueSpaceTurn(nowMs: Long, isPaused: (String) -> Boolean, random: Random = Random.Default): String? =
    dueTurn(nowMs, { chatOfTurn(it) != null || isPaused(it) }, random)

internal fun PersistedBetaBundle.dueChatTurn(nowMs: Long, isPaused: (String) -> Boolean, random: Random = Random.Default): String? =
    dueTurn(nowMs, { chatOfTurn(it) == null || isPaused(it) }, random)

/** Servers can link chats already, because the phone asks about all of them at each unlock. So this is shorter than for Spaces. */
internal fun chatPauseMs(random: Random = Random.Default): Long = random.nextLong(5_000L, 30_000L)

/** Each one is tried once. [one] gives its name, or null if nothing may go on now. */
internal suspend fun takeAllDue(isDue: (tried: Set<String>) -> Boolean, pause: suspend () -> Unit, one: suspend (tried: Set<String>) -> String?) {
    val tried = HashSet<String>()
    while (isDue(tried)) {
        pause()
        tried += one(tried) ?: return
    }
}

/** Called with every sync, and doesn't hold it up. */
internal fun AndroidHaydnBetaController.takeChatTurns() {
    if (dueChat() == null || !spaceHubUpkeep.takingChats.compareAndSet(false, true)) return
    controllerScope.launch {
        try {
            quietly { takeAllDue({ dueChat(it) != null }, { if (laterMs() > 0) delay(chatPauseMs()) }, ::oneChatGoesOn) }
        } finally {
            spaceHubUpkeep.takingChats.set(false)
        }
    }
}

/** Null if none is due, the phone is locked, or the account is being deleted. */
private fun AndroidHaydnBetaController.dueChat(tried: Set<String> = emptySet()): String? {
    if (!state.value.isOnboarded || state.value.accountDeletion != null || isPhoneLocked()) return null
    val now = System.currentTimeMillis()
    return bundle.dueChatTurn(now, { it in tried || !spaceHubUpkeep.restorePauses.isOver(it, now) })
}

internal suspend fun AndroidHaydnBetaController.oneChatGoesOn(tried: Set<String> = emptySet()): String? = spaceHubUpkeep.chatTurn.withLock {
    val name = dueChat(tried) ?: return@withLock null
    tryTurn(name) { goOnNow(chatOfTurn(name)!!) }
    name
}

/** If the phone was locked meanwhile, that says nothing about the server. */
private suspend fun AndroidHaydnBetaController.tryTurn(name: String, work: suspend () -> Unit) {
    val pauses = spaceHubUpkeep.restorePauses
    if (quietly { work() } != null) pauses.end(name)
    else pauses.failed(name, System.currentTimeMillis(), offline = !state.value.relayConnected || isPhoneLocked())
}

/** The Space that somebody chose while setting up the account. Its server may not answer yet. */
internal suspend fun AndroidHaydnBetaController.joinChosenSpace(byHand: Boolean) = spaceHubUpkeep.restoring.withLock {
    val link = bundle.spaceToJoin
    // Somebody may have left it again, or be deleting the account.
    if (link.isEmpty() || state.value.accountDeletion != null) return@withLock
    val invite = SpaceInviteLink.parse(link)
    val hub = invite?.hubUrl.orEmpty()
    if (byHand) spaceHubUpkeep.outages.forget(hub)
    var isGone = false
    val problem = if (invite == null || state.value.spaces.any { it.id == invite.spaceId }) null else try {
        joinSpaceNow(invite.spaceId, invite.inviteCode, invite.hubUrl, invite.backupHubs, byHand = byHand)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // One server may have lost it, or lie, so all of them have to say that it was deleted.
        val hubs = (invite.backupHubs + hub).distinct()
        isGone = isNotHere(e) && !spaceClientOf(accountToJoin(invite.spaceId)).isDeletedOnAll(hubs, invite.spaceId)
        e
    }
    if (isGone) {
        spaceHubUpkeep.restorePauses.end(JOIN_CHOSEN)
        serializedTx { if (bundle.spaceToJoin == link) commitBundle(bundle.askAgainSeldom(JOIN_CHOSEN, System.currentTimeMillis())) }
    } else if (problem == null || isFinalAnswer(problem)) {
        spaceHubUpkeep.restorePauses.end(JOIN_CHOSEN)
        serializedTx { if (bundle.spaceToJoin == link) commitBundle(bundle.copy(spaceToJoin = "").withoutTurn(JOIN_CHOSEN)) }
    } else spaceHubUpkeep.restorePauses.failed(JOIN_CHOSEN, System.currentTimeMillis(), offline = !state.value.relayConnected)
    if (byHand && problem != null) throw problem
}

private suspend fun AndroidHaydnBetaController.openAgainNow(entry: RecoverySpaceEntry) {
    val id = entry.spaceId
    val name = openAgain(id)
    val hubs = (listOf(entry.hubUrl) + bundle.spaceAccounts[id]?.hubs.orEmpty()).distinct()
    val found = quietly {
        spaceClientOf(spaceKeys(id)).findAgain(id, hubs) { hub, listed, evenIfMoved -> reopenSpace(entry, hub, listed, evenIfMoved) }
    }
    when (found) {
        FoundAgain.OPEN, FoundAgain.DELETED -> {
            spaceHubUpkeep.restorePauses.end(name)
            if (found == FoundAgain.DELETED) serializedTx { commitBundle(bundle.withReopened(id, null)) }
        }
        FoundAgain.NOWHERE -> {
            spaceHubUpkeep.restorePauses.end(name)
            serializedTx { commitBundle(bundle.askAgainSeldom(name, System.currentTimeMillis())) }
        }
        FoundAgain.UNCLEAR, null -> spaceHubUpkeep.restorePauses.failed(name, System.currentTimeMillis(), offline = !state.value.relayConnected)
    }
}

internal enum class FoundAgain { OPEN, DELETED, NOWHERE, UNCLEAR }

/**
 * Asks one of its [hubs] after the other for a Space from a backup, until this account could [open] it. One of them may have lost
 * the Space, be off its list by now, or lie. So it only ends if all of them say that its owner deleted it.
 */
internal suspend fun HttpSpaceClient.findAgain(
    spaceId: String, hubs: List<String>, open: suspend (hub: String, listed: SpaceManifestInfo, evenIfMoved: Boolean) -> Unit,
): FoundAgain {
    var isUnclear = false
    var moved: Pair<String, SpaceManifestInfo>? = null
    for (hub in hubs) {
        var listed: SpaceManifestInfo? = null
        try {
            // The hub's list also carries the current invite code, which may have changed since the backup.
            listed = findIn(listSpaces(listOf(hub)).second, hub, spaceId) ?: continue
            open(hub, listed, false)
            return FoundAgain.OPEN
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (listed != null && moved == null && (e as? NotDoneException)?.userMessage == HaydnErrorCopy.SPACE_MOVED) moved = hub to listed else isUnclear = true
        }
    }
    moved?.let { (hub, listed) -> if (quietly { open(hub, listed, true) } != null) return FoundAgain.OPEN }
    if (isUnclear || moved != null) return FoundAgain.UNCLEAR
    return if (isDeletedOnAll(hubs, spaceId)) FoundAgain.DELETED else FoundAgain.NOWHERE
}

internal const val SPACE_NOWHERE = "Its servers don’t know this Space right now, or say that you aren’t in it. Haydn asks them again now and then."

/** These have nothing to wait for any more. Also if the app closes before they are open. */
internal fun PersistedBetaBundle.withoutWaiting(spaceIds: Collection<String>): PersistedBetaBundle = copy(spaceTurnsAtMs = spaceTurnsAtMs - spaceIds.map(::openAgain).toSet())

/** The user asked for it, so neither their time nor the pause of a hub counts. All of them, or only the one with [spaceId]. */
internal suspend fun AndroidHaydnBetaController.openWaitingSpacesNow(spaceId: String? = null) = spaceHubUpkeep.restoring.withLock {
    val asked = state.value.waitingSpaces.filter { spaceId == null || it.spaceId == spaceId }
    if (asked.isEmpty() || state.value.accountDeletion != null) return@withLock
    serializedTx { commitBundle(bundle.withoutWaiting(asked.map { it.spaceId })) }
    asked.forEach { entry -> (bundle.spaceAccounts[entry.spaceId]?.hubs.orEmpty() + entry.hubUrl).forEach(spaceHubUpkeep.outages::forget) }
    // At the same time, so that a server that doesn't answer holds up nobody.
    val turns = Semaphore(6)
    coroutineScope { asked.forEach { launch { turns.withPermit { openAgainNow(it) } } } }
    val ids = asked.map { it.spaceId }
    val left = state.value.waitingSpaces.filter { it.spaceId in ids }
    if (left.isEmpty()) return@withLock
    throw NotDoneException(
        if (left.all { it.isNowhere }) if (left.size == 1) SPACE_NOWHERE else "${left.size} Spaces can’t be found right now. Haydn asks their servers again now and then."
        else if (left.size == 1) "The server of one Space doesn’t answer. Haydn tries again later." else "${left.size} Spaces aren’t open yet. Haydn tries again later.",
    )
}

/** After this account got another picture. Somebody who took theirs away wants it gone from everywhere at once. */
internal fun AndroidHaydnBetaController.updateFacesSoon() {
    val app = state.value
    val shown = app.spaces.filter { it.showsMyPicture }.map { it.id }
    if (shown.isEmpty()) return
    val isGone = app.meAccountIdHex !in app.pictures
    controllerScope.launch {
        quietly {
            if (isGone) shown.forEach { launch { quietly { sendMyPicture(it) } } }
            else serializedTx { commitBundle(bundle.withTurns(shown.map(::newPicture), System.currentTimeMillis(), ::laterMs)) }
        }
    }
}

private suspend fun AndroidHaydnBetaController.showNewPicture(name: String) {
    sendMyPicture(name.removePrefix(PICTURE))
    serializedTx { commitBundle(bundle.withoutTurn(name)) }
}
