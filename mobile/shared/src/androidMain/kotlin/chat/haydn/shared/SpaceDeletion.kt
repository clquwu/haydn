package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/** The hub had the Space, and its owner deleted it. */
internal fun Result<*>.saysDeleted(): Boolean = (exceptionOrNull() as? SpaceHttpStatusException)?.statusCode == 410

/** Deletes a Space of this account on every hub. Hubs that don't answer are asked again later. */
internal suspend fun AndroidHaydnBetaController.deleteSpaceNow(spaceId: String) = spaceHubUpkeep.lock.withLock {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: return@withLock
    if (space.manifest.founderAccountHex != app.meAccountIdHex) throw NotDoneException("Only the owner can delete a Space.")
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(space.listedHubs + space.activeHubUrl + space.leavingHubs.keys, emptyList())
    // The main hub comes last: as long as it has the Space, the others can still learn from it who owns it now.
    val waiting = hubs.reversed().filterNot { hub -> deleteSpaceOn(hub, spaceId) { copyBetweenHubs(space, hubs.first()) } }
    if (waiting.size == hubs.size) throw NotDoneException("No server confirmed it, so the Space is still there. Try again later.")
    serializedTx { commitBundle(bundle.copy(appState = bundle.appState.withoutDeletedSpace(spaceId, waiting))) }
}

internal suspend fun AndroidHaydnBetaController.finishDeletingSpaces() {
    for (space in state.value.deletedSpaces.filter { it.waitingFor.isNotEmpty() }) {
        val waiting = space.waitingFor.filterNot { deleteSpaceOn(it, space.id) {} }
        if (waiting == space.waitingFor) continue
        serializedTx { commitBundle(bundle.copy(appState = bundle.appState.updateDeletedSpace(space.id) { it.copy(waitingFor = waiting) })) }
    }
}

/** True once [hub] doesn't have the Space any more. [explain] tells a hub that this account became the owner. */
private suspend fun AndroidHaydnBetaController.deleteSpaceOn(hub: String, spaceId: String, explain: suspend () -> Unit): Boolean {
    val me = state.value.meAccountIdHex
    val client = spaceClient()
    suspend fun ask(): Int = try {
        client.deleteSpace(hub, me, spaceId)
        204
    } catch (e: SpaceHttpStatusException) {
        e.statusCode
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        0
    }
    var answer = ask()
    if (answer == 403) {
        runCatching { explain() }
        answer = ask()
    }
    return when (answer) {
        204, 410 -> true
        404 -> client.isWithout(hub, me, spaceId)
        else -> false
    }
}

/** A hub that is too old to delete a Space answers 404 as well, but still shows it. */
internal suspend fun HttpSpaceClient.isWithout(hub: String, me: String, spaceId: String): Boolean =
    (runCatching { hasSpace(hub, me, spaceId) }.exceptionOrNull() as? SpaceHttpStatusException)?.statusCode in listOf(404, 410)
