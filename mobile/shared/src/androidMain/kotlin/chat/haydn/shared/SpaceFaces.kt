package chat.haydn.shared

import android.util.Base64
import kotlinx.coroutines.Dispatchers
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
    val results = space.hubsToAsk(app).map { hub -> runCatching { spaceClient(spaceId).putFace(hub, spaceId, picture) } }
    val failures = results.mapNotNull { it.exceptionOrNull() }
    if (show && failures.size == results.size) throw failures.first()
    // Said again until each one has taken it away. One without the Space has no pictures of it either.
    if (!show && !failures.all { it is SpaceHttpStatusException && it.statusCode == 404 }) throw NotDoneException("One of this Space’s servers didn’t answer and may still show your picture. Try again later.")
    serializedTx { changeSpaceLocked(spaceId) { it.copy(showsMyPicture = show) } }
}

/** A hub that doesn't answer now gets it when the Space is opened. */
internal suspend fun AndroidHaydnBetaController.sendMyPicture(spaceId: String) {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId && it.showsMyPicture } ?: return
    val picture = myPictureFor(space)
    for (hub in space.hubsToAsk(app)) quietly { spaceClient(spaceId).putFace(hub, spaceId, picture) }
}

/** Only reads, so it doesn't take the transaction lock. */
internal suspend fun AndroidHaydnBetaController.spacePicturesNow(spaceId: String, accounts: Set<String>): SpacePictures {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: return SpacePictures(emptyMap(), emptySet())
    val me = space.me
    val mine = myPictureFor(space)
    val cache = stateStore.mediaCache
    fun name(account: String) = "face:$spaceId:$account"
    val found = withContext(Dispatchers.IO) { (accounts - me).associateWith { cache.get(name(it)) ?: ByteArray(0) } }.toMutableMap()
    val unanswered = found.keys.toHashSet()
    for (some in found.keys.toList().chunked(FACES_AT_ONCE - 1).ifEmpty { listOf(emptyList()) }) {
        val known = some.associateWith { hashOf(found.getValue(it)) } + (me to hashOf(mine))
        val (hub, changed) = quietly { spaceClient(spaceId).changedFaces(space.hubsToAsk(app), spaceId, known) } ?: break
        unanswered -= some.toSet()
        // It was away when this account changed it, or lost it.
        if (me in changed) quietly { spaceClient(spaceId).putFace(hub, spaceId, mine) }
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
    return SpacePictures(found.filterValues { it.isNotEmpty() }, unanswered)
}
