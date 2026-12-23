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
    val answers = hubs.reversed().associateWith { hub -> deleteSpaceOn(hub, spaceId) { copyBetweenHubs(space, hubs.first()) } }
    val waiting = answers.filterValues { it != DELETED }.keys.toList()
    if (waiting.size == hubs.size) {
        if (answers.values.any(::isRefusal)) throw NotDoneException("No server confirmed it, so the Space is still there. Try again later.")
        throw SpaceHubSilentException("No server confirmed it, so the Space is still there. Try again later, or remove it from this phone anyway.")
    }
    serializedTx { commitBundle(bundle.copy(appState = bundle.appState.withoutDeletedSpace(spaceId, waiting))) }
}

internal suspend fun AndroidHaydnBetaController.finishDeletingSpaces() {
    for (space in state.value.deletedSpaces.filter { it.waitingFor.isNotEmpty() }) {
        val waiting = space.waitingFor.filterNot { deleteSpaceOn(it, space.id) {} == DELETED }
        if (waiting == space.waitingFor) continue
        serializedTx { commitBundle(bundle.copy(appState = bundle.appState.updateDeletedSpace(space.id) { it.copy(waitingFor = waiting) })) }
    }
}

private const val DELETED = 204

/** The hub is there and knows the Space, but the user has to do something else first, or wait. */
internal fun isRefusal(status: Int?): Boolean = status in listOf(401, 409, 429)

/** Takes a Space off this phone without its hubs, which are forgotten too unless another Space is on them. */
internal suspend fun AndroidHaydnBetaController.forgetSpaceNow(spaceId: String) =
    serializedTx { commitBundle(bundle.withoutSpace(spaceId)) }

internal fun PersistedBetaBundle.withoutSpace(spaceId: String): PersistedBetaBundle {
    val space = appState.spaces.firstOrNull { it.id == spaceId }
    val (waiting, others) = pendingSpaceRestores.partition { it.spaceId == spaceId }
    if (space == null && waiting.isEmpty()) return this
    val left = appState.spaces.filterNot { it.id == spaceId }
    val hubs = space?.run { hubs + agreedHubs.orEmpty() + activeHubUrl + leavingHubs.keys }.orEmpty() + waiting.map { it.hubUrl }
    return copy(
        appState = appState.copy(spaces = left).withActiveSpaceIn(left),
        pendingSpaceRestores = others,
        knownSpaceHubs = knownSpaceHubs - (hubs - others.map { it.hubUrl }.toSet()).toSet(),
    ).rememberingSpaceHubs()
}

/** [DELETED] once [hub] doesn't have the Space any more, or what it said instead. [explain] tells a hub that this account became the owner. */
private suspend fun AndroidHaydnBetaController.deleteSpaceOn(hub: String, spaceId: String, explain: suspend () -> Unit): Int {
    val me = state.value.meAccountIdHex
    val client = spaceClient()
    suspend fun ask(): Int = try {
        client.deleteSpace(hub, me, spaceId)
        DELETED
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
    return if (answer == 410 || answer == 404 && client.isWithout(hub, me, spaceId)) DELETED else answer
}

/** A hub that is too old to delete a Space answers 404 as well, but still shows it. */
internal suspend fun HttpSpaceClient.isWithout(hub: String, me: String, spaceId: String): Boolean =
    (runCatching { hasSpace(hub, me, spaceId) }.exceptionOrNull() as? SpaceHttpStatusException)?.statusCode in listOf(404, 410)
