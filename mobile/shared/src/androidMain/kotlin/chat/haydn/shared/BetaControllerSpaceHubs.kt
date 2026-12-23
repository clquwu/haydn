package chat.haydn.shared

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** What this session knows about keeping Spaces on several hubs in step. */
internal class SpaceHubUpkeep {
    val running = AtomicBoolean()
    val nextAtMs = AtomicLong()
    val copies = mutableMapOf<String, SpaceCopy>()
    /** Hubs that still have to delete something are only asked now and then. */
    val nextCleanUpAtMs = AtomicLong()
    /** The regular copies must not work with a list of hubs that is just changing. */
    val lock = Mutex()
}

private const val CLEAN_UP_EVERY_MS = 30 * 60_000L

/**
 * Copies this account's own Spaces between their hubs, and moves back to a Space's first hub once it answers again.
 * Runs next to message sync and never holds it up.
 */
internal fun AndroidHaydnBetaController.keepSpaceHubsInStep() {
    val now = System.currentTimeMillis()
    val app = state.value
    val cleanUp = now >= spaceHubUpkeep.nextCleanUpAtMs.get() &&
        (app.spaces.any { it.leavingHubs.isNotEmpty() } || app.deletedSpaces.any { it.waitingFor.isNotEmpty() })
    if ((app.spaces.none { it.hubs.size > 1 } && !cleanUp) || now < spaceHubUpkeep.nextAtMs.get()) return
    if (!spaceHubUpkeep.running.compareAndSet(false, true)) return
    spaceHubUpkeep.nextAtMs.set(now + SpaceCopy.CHECK_EVERY_MS)
    controllerScope.launch {
        try {
            spaceHubUpkeep.lock.withLock {
                for (space in state.value.spaces.filter { it.hubs.size > 1 }) runCatching { keepInStep(space) }
                if (cleanUp) {
                    spaceHubUpkeep.nextCleanUpAtMs.set(now + CLEAN_UP_EVERY_MS)
                    state.value.spaces.filter { it.leavingHubs.isNotEmpty() }.forEach { runCatching { finishLeaving(it.id) } }
                    finishDeletingSpaces()
                }
            }
        } finally {
            spaceHubUpkeep.running.set(false)
        }
    }
}

private suspend fun AndroidHaydnBetaController.keepInStep(space: BetaSpace) {
    val me = state.value.meAccountIdHex
    val first = space.hubs.first()
    val away = space.activeHubUrl.isNotBlank() && space.activeHubUrl != first
    if (away) {
        val back = runCatching { spaceClient().listSpaces(listOf(first), me).second }.getOrNull()
        if (back?.any { it.spaceId == space.id } != true) {
            val deleted = back != null && runCatching { spaceClient().hasSpace(first, me, space.id) }.saysDeleted()
            if (deleted) serializedTx { commitBundle(bundle.copy(appState = bundle.appState.withoutDeletedSpace(space.id))) }
            return
        }
        // What was sent meanwhile goes first, so nobody comes back to a gap.
        if (space.isAdmin(me)) copyBetweenHubs(space, first)
        serializedTx {
            val app = bundle.appState
            commitBundle(bundle.copy(appState = app.copy(spaces = app.spaces.map { if (it.id == space.id) it.onHub(first) else it })))
        }
        return
    }
    if (!space.isAdmin(me)) return
    val now = System.currentTimeMillis()
    val version = space.copyVersion
    if (spaceHubUpkeep.copies[space.id]?.isDue(version, now) == false) return
    val complete = copyBetweenHubs(space, first) == space.hubs.size - 1
    spaceHubUpkeep.copies[space.id] = SpaceCopy(version, now, complete)
}

/**
 * Brings every hub of a Space up to date with the others through [main], and returns how many of them answered.
 * Only hubs in the Space's own settings take part, so its members and messages never reach another one.
 */
internal suspend fun AndroidHaydnBetaController.copyBetweenHubs(space: BetaSpace, main: String): Int {
    val me = state.value.meAccountIdHex
    val client = spaceClient()
    val startedAtMs = System.currentTimeMillis()
    val since = (space.hubsCopiedAtMs - SpaceCopy.OVERLAP_MS).coerceAtLeast(0L)
    val others = space.hubs.filterNot { it == main }
    val empty = mutableSetOf<String>()
    // Read from the main hub itself: this phone may have taken its copy from another one meanwhile.
    val trusted = runCatching { client.listSpaces(listOf(main), me).second.firstOrNull { it.spaceId == space.id } }
        .onFailure { if (it is CancellationException) throw it }.getOrNull() ?: space.manifest
    val answered = others.filter { hub ->
        try {
            // First collect what the others took while the main hub was away. Another hub may bring messages,
            // but not a new owner or admins.
            client.copy(hub, main, me, space.id, since) { trusted.sameOwnerAndAdmins(it) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            // It has no copy yet, or doesn't know the new owner yet. It gets everything.
            val behind = e.statusCode == 404 || e.statusCode == 403
            if (behind) empty += hub
            behind
        } catch (_: Exception) {
            false
        }
    }
    val copied = answered.count { hub ->
        runCatching {
            val from = if (hub in empty) 0L else since
            client.copy(main, hub, me, space.id, from) { true }
        }.isSuccess
    }
    if (copied == others.size) serializedTx {
        val app = bundle.appState
        val spaces = app.spaces.map { if (it.id == space.id) it.copy(hubsCopiedAtMs = startedAtMs) else it }
        commitBundle(bundle.copy(appState = app.copy(spaces = spaces)))
    }
    return copied
}

/** Copies in parts. The first one also has the members and settings, if they are [trusted]. */
private suspend fun HttpSpaceClient.copy(from: String, to: String, me: String, spaceId: String, sinceMs: Long, trusted: (JSONObject) -> Boolean) {
    var page = ""
    do {
        val part = exportReplicationSnapshot(from, me, spaceId, sinceMs, page)
        val read = JSONObject(part)
        if (page.isEmpty() && trusted(read)) applyCopy(to, me, spaceId, part)
        else applyReplicationSnapshot(to, me, spaceId, part, messagesOnly = true)
        page = read.optString("next_page")
    } while (page.isNotEmpty())
}

private fun SpaceManifestInfo.sameOwnerAndAdmins(copy: JSONObject): Boolean {
    val theirs = copy.getJSONObject("manifest")
    val admins = theirs.optJSONArray("admin_accounts")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
    return theirs.optString("founder_account_hex") == founderAccountHex && admins.toSet() == adminAccounts.toSet()
}

/** A hub refuses members and settings older than its own. It can still take the messages. */
private suspend fun HttpSpaceClient.applyCopy(hub: String, me: String, spaceId: String, copy: String) {
    try {
        applyReplicationSnapshot(hub, me, spaceId, copy)
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode != 409) throw e
        applyReplicationSnapshot(hub, me, spaceId, copy, messagesOnly = true)
    }
}

/**
 * Puts a Space on [wanted], the main hub first. The new hubs get everything before anybody is sent there, and a hub that
 * is taken off gives back what only it has before it deletes its copy. If that has to wait, the upkeep goes on with it.
 */
internal suspend fun AndroidHaydnBetaController.changeSpaceHubsNow(spaceId: String, wanted: List<String>) {
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(wanted, emptyList())
    if (hubs.isEmpty() || hubs.size != wanted.size) throw NotDoneException("Enter an address starting with https://")
    if (hubs.size > MAX_SPACE_HUBS) throw NotDoneException("A Space can be on up to $MAX_SPACE_HUBS servers.")
    spaceHubUpkeep.lock.withLock {
        val app = state.value
        val me = app.meAccountIdHex
        val space = app.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("This Space is gone.")
        if (space.manifest.founderAccountHex != me) throw NotDoneException("Only the owner can change the servers of a Space.")
        val before = space.listedHubs.ifEmpty { listOf(space.activeHubUrl) }
        if (hubs == before) return
        val client = spaceClient()
        val source = before.firstOrNull { hub ->
            quietly { client.listSpaces(listOf(hub), me).second.any { it.spaceId == spaceId && it.founderAccountHex == me } } == true
        } ?: throw NotDoneException("None of this Space’s servers answered. Nothing was changed.")
        // What the other hubs took while this one was away.
        val sinceMs = (space.hubsCopiedAtMs - SpaceCopy.OVERLAP_MS).coerceAtLeast(0L)
        quietly { copyBetweenHubs(space, source) }
        for (hub in hubs - before.toSet()) {
            quietly { client.copy(source, hub, me, spaceId, 0L) { true } }
                ?: throw NotDoneException("$hub didn’t take the Space. Nothing was changed.")
        }
        val manifest = try {
            client.changeHubs(source, me, spaceId, hubs, leaving = source.takeIf { it !in hubs })
        } catch (e: SpaceHttpStatusException) {
            throw if (e.statusCode == 404) NotDoneException("This Space’s server is too old for this. Nothing was changed.") else e
        }
        serializedTx {
            changeSpace(spaceId) {
                val leaving = it.leavingHubs - hubs.toSet() + (before - hubs.toSet()).associateWith { sinceMs }
                it.copy(manifest = manifest, agreedHubs = hubs, leavingHubs = leaving).onHub(hubs.first())
            }
        }
        for (hub in hubs - source) quietly { client.copy(source, hub, me, spaceId, sinceMs) { true } }
        finishLeaving(spaceId)
    }
}

/** Collects the last messages from hubs that were taken off a Space, and has them delete their copy. */
private suspend fun AndroidHaydnBetaController.finishLeaving(spaceId: String) {
    val me = state.value.meAccountIdHex
    val space = state.value.spaces.firstOrNull { it.id == spaceId && it.manifest.founderAccountHex == me } ?: return
    val hubs = space.listedHubs
    val main = hubs.firstOrNull() ?: return
    val client = spaceClient()
    val done = space.leavingHubs.filter { (hub, sinceMs) ->
        try {
            client.changeHubs(hub, me, spaceId, hubs, leaving = hub)
            val settled = client.listSpaces(listOf(main), me).second.any { it.spaceId == spaceId && it.activeHubs == hubs }
            client.copy(hub, main, me, spaceId, sinceMs) { !settled }
            client.changeHubs(hub, me, spaceId, hubs, leaving = hub, erase = true)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            (e.statusCode == 404 || e.statusCode == 410) && client.isWithout(hub, me, spaceId)
        } catch (_: Exception) {
            false
        }
    }
    if (done.isNotEmpty()) serializedTx { changeSpace(spaceId) { it.copy(leavingHubs = it.leavingHubs - done.keys) } }
}

internal fun AndroidHaydnBetaController.useOfferedSpaceHubsLocked(spaceId: String, hubs: List<String>) = changeSpace(spaceId) { space ->
    val agreed = space.copy(agreedHubs = space.hubs + space.offeredHubs.filter { it in hubs })
    if (space.activeHubUrl in space.listedHubs || agreed.hubs.isEmpty()) agreed else agreed.onHub(agreed.hubs.first())
}

private fun AndroidHaydnBetaController.changeSpace(spaceId: String, change: (BetaSpace) -> BetaSpace) {
    val app = bundle.appState
    commitBundle(bundle.copy(appState = app.copy(spaces = app.spaces.map { if (it.id == spaceId) change(it) else it })))
}

/** Null if it failed. */
private suspend fun <T> quietly(work: suspend () -> T): T? = try {
    work()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
