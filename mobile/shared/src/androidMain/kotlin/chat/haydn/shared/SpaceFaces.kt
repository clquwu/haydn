package chat.haydn.shared

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** As many as a hub answers at once, with this account among them. */
private const val FACES_AT_ONCE = 50
private const val MAX_FACE_BYTES = 8 * 1024

private fun hashOf(picture: ByteArray): String = if (picture.isEmpty()) "" else PlatformCrypto.sha256(picture).toHexLower()

/** What the hubs of this Space should have. */
private suspend fun AndroidHaydnBetaController.myPictureFor(space: BetaSpace, shown: Boolean = space.showsMyPicture): ByteArray {
    val app = state.value
    val id = app.pictures[app.meAccountIdHex]?.takeIf { shown } ?: return ByteArray(0)
    return profilePicture(id) ?: ByteArray(0)
}

internal suspend fun AndroidHaydnBetaController.showPictureInSpaceNow(spaceId: String, show: Boolean) {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("This Space is gone.")
    val picture = myPictureFor(space, show)
    val results = space.hubsToAsk(app).map { hub -> runCatching { spaceClient().putFace(hub, app.meAccountIdHex, spaceId, picture) } }
    val failures = results.mapNotNull { it.exceptionOrNull() }
    // An old hub never had one.
    val isOld = { e: Throwable -> e is SpaceHttpStatusException && (e.statusCode == 404 || e.statusCode == 405) }
    if (show && failures.size == results.size) throw if (failures.any(isOld)) NotDoneException(HaydnErrorCopy.OLD_HUB_SORT) else failures.first()
    // Said again until each one has taken it away.
    if (!show && !failures.all(isOld)) throw NotDoneException("One of this Space’s servers didn’t answer and may still show your picture. Try again later.")
    serializedTx { changeSpaceLocked(spaceId) { it.copy(showsMyPicture = show) } }
}

/** After this account got another picture. A hub that doesn't answer now gets it when the Space is opened. */
internal fun AndroidHaydnBetaController.updateFacesSoon() {
    val app = state.value
    for (space in app.spaces.filter { it.showsMyPicture }) controllerScope.launch {
        val picture = myPictureFor(space)
        for (hub in space.hubsToAsk(app)) quietly { spaceClient().putFace(hub, app.meAccountIdHex, space.id, picture) }
    }
}

/** Only reads, so it doesn't take the transaction lock. */
internal suspend fun AndroidHaydnBetaController.spacePicturesNow(spaceId: String, accounts: Set<String>): Map<String, ByteArray> {
    val app = state.value
    val me = app.meAccountIdHex
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: return emptyMap()
    val mine = myPictureFor(space)
    val cache = stateStore.mediaCache
    fun name(account: String) = "face:$spaceId:$account"
    val found = withContext(Dispatchers.IO) { (accounts - me).associateWith { cache.get(name(it)) ?: ByteArray(0) } }.toMutableMap()
    for (some in found.keys.toList().chunked(FACES_AT_ONCE - 1).ifEmpty { listOf(emptyList()) }) {
        val known = some.associateWith { hashOf(found.getValue(it)) } + (me to hashOf(mine))
        val (hub, changed) = quietly { spaceClient().changedFaces(space.hubsToAsk(app), me, spaceId, known) } ?: break
        // It was away when this account changed it, or lost it.
        if (me in changed) quietly { spaceClient().putFace(hub, me, spaceId, mine) }
        withContext(Dispatchers.IO) {
            for ((account, text) in changed) if (account in some) {
                val picture = runCatching { Base64.decode(text, Base64.NO_WRAP) }.getOrNull()?.takeIf { it.size <= MAX_FACE_BYTES } ?: continue
                found[account] = picture
                cache.forget(name(account))
                if (picture.isNotEmpty()) cache.put(name(account), picture)
            }
        }
    }
    if (me in accounts) found[me] = mine
    return found.filterValues { it.isNotEmpty() }
}
