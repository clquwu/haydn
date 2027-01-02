package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal data class NewOwnerForward(val onMain: SpaceManifestInfo? = null, val canRetry: Boolean = false)

/** True only when a backup claims we own the Space and we aren't waiting to tell [main] about our own handover. */
internal fun shouldForwardNewOwner(space: BetaSpace, main: String, backupSaysMe: Boolean): Boolean =
    backupSaysMe && !space.isMine && space.me.isNotBlank() && main !in space.handover?.waitingFor.orEmpty()

/**
 * Brings a signed handover from a backup hub to the main hub when the saved owner is still somebody else.
 * A backup isn't believed on its own: [main] checks the signatures, and only its answer changes the saved owner.
 */
internal suspend fun forwardNewOwner(client: HttpSpaceClient, backup: String, main: String, spaceId: String, me: String): NewOwnerForward = try {
    if (client.bringNewOwner(backup, main, spaceId)) {
        val onMain = client.manifest(main, spaceId)
        NewOwnerForward(onMain = onMain.takeIf { it.founderAccountHex == me })
    } else {
        NewOwnerForward()
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    val status = (e as? SpaceHttpStatusException)?.statusCode
    NewOwnerForward(canRetry = status == null || status !in 400..499 || status in setOf(401, 408, 429))
}

/** Tells [main] who the owner is, with the signed handover that [hub] has. False if [hub] doesn't know it either. */
internal suspend fun HttpSpaceClient.bringNewOwner(hub: String, main: String, spaceId: String): Boolean {
    val proof = ownerProof(hub, spaceId)?.ifEmpty { null } ?: return false
    // Without the time, a main hub that was restored from a backup would take this for everything it lacks.
    val said = JsonObject(Json.parseToJsonElement(proof).jsonObject + ("since_ms" to JsonPrimitive(Long.MAX_VALUE)))
    // Whoever runs [hub] could have written other settings into it, so only the owner may come from there.
    applyReplicationSnapshot(main, spaceId, said.toString(), noNewRights = true)
    return true
}

/** Tells the hubs that were away when the user gave the Space to somebody else. */
internal suspend fun AndroidHaydnBetaController.finishHandover(spaceId: String, listings: SpaceListings, runningCalls: RunningCalls? = null) {
    val space = serializedTx { bundle.appState.spaces.firstOrNull { it.id == spaceId } } ?: return
    val handover = space.handover ?: return
    val done = if (space.isMine) handover.waitingFor else handover.waitingFor.filter { hub ->
        // One that was taken off the list must not hear from this phone any more.
        if (hub !in space.hubs) return@filter true
        val listed = listings.of(hub, spaceId).getOrNull() ?: return@filter false
        spaceClient(spaceId, runningCalls).tellOfHandover(hub, listed, space, handover.to, handover.step)
    }
    if (done.isNotEmpty()) serializedTx { changeSpaceLocked(spaceId) { it.withHandoverDone(handover.to, done) } }
}

/** Whether nothing is left to say to [hub]. */
internal suspend fun HttpSpaceClient.tellOfHandover(hub: String, listed: List<SpaceManifestInfo>, space: BetaSpace, to: String, step: Int): Boolean {
    val there = listed.firstOrNull { it.spaceId == space.id } ?: return true
    // A number as high as this phone's is from after the handover, so the Space came back to this account since.
    if (there.founderAccountHex != me || there.manifestRevision >= space.manifest.manifestRevision) return true
    return try {
        transferOwner(listOf(hub), space.id, to, step)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: SpaceHttpStatusException) {
        // If the hub refuses, the new owner's phone brings it.
        e.statusCode in 400..499 && e.statusCode !in setOf(401, 408, 429)
    } catch (_: Exception) {
        false
    }
}
