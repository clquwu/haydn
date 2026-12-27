package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.putJsonObject

/** The hub had the Space, and its owner deleted it. */
internal fun Result<*>.saysDeleted(): Boolean = (exceptionOrNull() as? SpaceHttpStatusException)?.statusCode == 410

internal fun Result<*>.saysUnknown(): Boolean = (exceptionOrNull() as? SpaceHttpStatusException)?.statusCode == 404

/** Deletes a Space of this account on every hub. Hubs that don't answer are asked again later. */
internal suspend fun AndroidHaydnBetaController.deleteSpaceNow(spaceId: String) = spaceHubUpkeep.lock.withLock {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: return@withLock
    if (space.manifest.founderAccountHex != app.meAccountIdHex) throw NotDoneException("Only the owner can delete a Space.")
    val hubs = space.hubsWithCopy
    val me = app.meAccountIdHex
    val proof = if (hubs.size == 1) "" else (listOf(space.activeHubUrl).filter { it in hubs } + hubs).distinct()
        .firstNotNullOfOrNull { hub -> quietly { spaceClient().ownerProof(hub, me, spaceId) } } ?: space.ownerProof
    // Before the first hub does it: the answer can get lost, and then no hub can show any more who owns the Space.
    serializedTx { changeSpaceLocked(spaceId) { it.copy(deletionAsked = true, ownerProof = proof) } }
    // The main hub comes last. Until then the Space stays here too, for when the app is closed halfway.
    val answers = hubs.reversed().associateWith { hub -> deleteSpaceOn(hub, spaceId, proof) }
    val waiting = answers.filterValues { it != DELETED }.keys.toList()
    if (waiting.size == hubs.size) {
        // It is certain that no hub did it.
        if (0 !in answers.values) serializedTx { changeSpaceLocked(spaceId) { it.copy(deletionAsked = false) } }
        if (answers.values.any(::isRefusal)) throw NotDoneException("No server confirmed it, so the Space is still there. Try again later.")
        throw SpaceHubSilentException("No server confirmed it, so the Space is still there. Try again later, or remove it from this phone anyway.")
    }
    // A refresh may have noticed it meanwhile.
    serializedTx {
        val left = bundle.appState.withoutDeletedSpace(spaceId, waiting).updateDeletedSpace(spaceId) { it.stillWaitingFor(waiting) }
        commitBundle(bundle.copy(appState = left))
    }
}

internal suspend fun AndroidHaydnBetaController.finishDeletingSpaces() {
    for (space in state.value.deletedSpaces.filter { it.waitingFor.isNotEmpty() }) {
        val waiting = space.waitingFor.filterNot { deleteSpaceOn(it, space.id, space.ownerProof) == DELETED }
        if (waiting == space.waitingFor) continue
        serializedTx { commitBundle(bundle.copy(appState = bundle.appState.updateDeletedSpace(space.id) { it.stillWaitingFor(waiting) })) }
    }
}

private fun DeletedSpace.stillWaitingFor(hubs: List<String>) = copy(waitingFor = hubs, ownerProof = if (hubs.isEmpty()) "" else ownerProof)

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
        removedSpaces = removedSpaces + spaceId,
        knownSpaceHubs = knownSpaceHubs - (hubs - others.map { it.hubUrl }.toSet()).toSet(),
    ).rememberingSpaceHubs()
}

private suspend fun AndroidHaydnBetaController.deleteSpaceOn(hub: String, spaceId: String, ownerProof: String): Int =
    spaceClient().deleteSpaceOn(hub, state.value.meAccountIdHex, spaceId, ownerProof)

/** [DELETED] once [hub] doesn't have the Space any more, or what it said instead. 0 if it didn't say anything. */
internal suspend fun HttpSpaceClient.deleteSpaceOn(hub: String, me: String, spaceId: String, ownerProof: String): Int {
    suspend fun ask(): Int = try {
        deleteSpace(hub, me, spaceId)
        DELETED
    } catch (e: SpaceHttpStatusException) {
        e.statusCode
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        0
    }
    var answer = ask()
    if (answer == 403 && ownerProof.isNotEmpty()) {
        quietly { applyReplicationSnapshot(hub, me, spaceId, ownerProof) }
        answer = ask()
    }
    return if (answer == 410 || answer == 404 && isWithout(hub, me, spaceId)) DELETED else answer
}

/**
 * What tells another hub that this account became the owner of a Space: a copy without messages and without other members.
 * Empty if the account made the Space, which every hub knows. Null if [hub] doesn't know this account as the owner.
 */
internal suspend fun HttpSpaceClient.ownerProof(hub: String, me: String, spaceId: String): String? {
    val copy = Json.parseToJsonElement(exportReplicationSnapshot(hub, me, spaceId, Long.MAX_VALUE, "").raw).jsonObject
    val manifest = copy.getValue("manifest").jsonObject
    if (manifest["founder_account_hex"]?.jsonPrimitive?.content != me) return null
    val origin = copy["origin"] as? JsonObject
    if ((origin?.get("changes") as? JsonArray).isNullOrEmpty()) return ""
    val member = copy.getValue("members").jsonObject.getValue(me)
    val leaf = SpaceMerkleVerifier.memberLeafHash(readable.decodeFromJsonElement<SpaceMemberInfo>(member))
    // Hubs compare these with the members in the copy.
    val roots = mapOf(
        "membership_root_hex" to JsonPrimitive(leaf.toHexLower()),
        "revocation_root_hex" to JsonPrimitive(PlatformCrypto.sha256("haydn.space.revocations.v1|".encodeToByteArray()).toHexLower()),
    )
    return buildJsonObject {
        put("manifest", JsonObject(manifest + roots))
        putJsonObject("members") { put(me, member) }
        putJsonObject("channel_events") {}
        putJsonObject("changes") {}
        put("origin", origin!!)
        copy["statements"]?.let { put("statements", it) }
    }.toString()
}

private val readable = Json { ignoreUnknownKeys = true }

/** A hub that is too old to delete a Space answers 404 as well, but still shows it. */
internal suspend fun HttpSpaceClient.isWithout(hub: String, me: String, spaceId: String): Boolean =
    (runCatching { hasSpace(hub, me, spaceId) }.exceptionOrNull() as? SpaceHttpStatusException)?.statusCode in listOf(404, 410)
