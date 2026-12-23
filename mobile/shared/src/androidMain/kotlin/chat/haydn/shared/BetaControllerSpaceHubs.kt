package chat.haydn.shared

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** What this session knows about keeping Spaces on several hubs in step. */
internal class SpaceHubUpkeep {
    val running = AtomicBoolean()
    val nextAtMs = AtomicLong()
    val copies = mutableMapOf<String, SpaceCopy>()
}

/**
 * Copies this account's own Spaces between their hubs, and moves back to a Space's first hub once it answers again.
 * Runs next to message sync and never holds it up.
 */
internal fun AndroidHaydnBetaController.keepSpaceHubsInStep() {
    val now = System.currentTimeMillis()
    if (state.value.spaces.none { it.hubs.size > 1 } || now < spaceHubUpkeep.nextAtMs.get()) return
    if (!spaceHubUpkeep.running.compareAndSet(false, true)) return
    spaceHubUpkeep.nextAtMs.set(now + SpaceCopy.CHECK_EVERY_MS)
    controllerScope.launch {
        try {
            for (space in state.value.spaces.filter { it.hubs.size > 1 }) runCatching { keepInStep(space) }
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
        if (back?.any { it.spaceId == space.id } != true) return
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
