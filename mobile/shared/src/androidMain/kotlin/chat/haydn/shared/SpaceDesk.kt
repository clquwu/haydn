package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Reads what moderators see. It doesn't take the transaction lock. */
internal suspend fun AndroidHaydnBetaController.spaceDeskNow(spaceId: String): SpaceDesk {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("You’re no longer in this Space.")
    val (hub, desk) = spaceClient(spaceId).desk(space.hubsToAsk(app), spaceId)
    return desk.copy(invites = desk.invites.map { it.copy(hub = hub) })
}

/** Changes something that isn't in the Space's settings. */
internal suspend fun AndroidHaydnBetaController.atDesk(spaceId: String, ask: suspend HttpSpaceClient.(AskedSpace) -> Unit) {
    val asked = serializedTx { candidateHubsFor(spaceId) }
    sayingTimeout { spaceClient(spaceId).ask(asked) }
}

/** A new link, and the end of all invites that would have ended by themselves. */
internal suspend fun AndroidHaydnBetaController.replaceSpaceInvitesNow(spaceId: String) {
    rotateSpaceInviteCodeNow(spaceId)
    // The other hubs take the old link until they hear of the new one.
    spaceHubUpkeep.nextAtMs.set(0)
    copyToOtherHubsNow(spaceId)
    spaceClient(spaceId).endAllInvites(state.value.spaces.firstOrNull { it.id == spaceId }?.hubs.orEmpty(), spaceId)
}

/** Each hub only knows and takes those that were made there. */
internal suspend fun HttpSpaceClient.endAllInvites(hubs: List<String>, spaceId: String) {
    var failure: Exception? = null
    for (hub in hubs) try {
        desk(listOf(hub), spaceId).second.invites.forEach { endInvite(listOf(hub), spaceId, it.code) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // One that has no copy yet has no invites either.
        if ((e as? SpaceHttpStatusException)?.statusCode != 404) failure = e
    }
    failure?.let { throw it }
}

/** The hub answers with 423 to everything that somebody with a timeout can't do. */
internal suspend fun <T> sayingTimeout(work: suspend () -> T): T = try {
    work()
} catch (e: SpaceHttpStatusException) {
    throw if (e.statusCode == 423) NotDoneException(HaydnErrorCopy.TIMEOUT) else e
}

/** Why a post was refused during a timeout, and for how long. */
internal suspend fun AndroidHaydnBetaController.whyTimeout(spaceId: String): String {
    val until = spaceMembers(spaceId, 0).getOrNull()?.myTimeoutMs ?: 0
    return timeoutText(until - System.currentTimeMillis())
}

internal fun timeoutText(leftMs: Long): String {
    if (leftMs <= 0) return HaydnErrorCopy.TIMEOUT
    // Rounded up, but an hour isn't 61 minutes because this phone's clock is a few seconds behind the hub's.
    val minutes = ((leftMs - 10_000 + 59_999) / 60_000).coerceAtLeast(1)
    val left = when {
        minutes == 1L -> "1 minute"
        minutes < 120 -> "$minutes minutes"
        minutes < 48 * 60 -> "${(minutes + 59) / 60} hours"
        else -> "${(minutes + 24 * 60 - 1) / (24 * 60)} days"
    }
    return "A moderator put you in timeout. You can read, and post again in $left."
}

internal suspend fun HttpSpaceClient.setTimeout(hubs: List<String>, spaceId: String, whom: String, seconds: Long) {
    val account = requireHexAccount(whom, "whom")
    postAt(hubs, spaceId, "members/$account/timeout", JSONObject().put("seconds", seconds).toString())
}

internal suspend fun HttpSpaceClient.reportMessage(hubs: List<String>, spaceId: String, channelId: String, eventId: String, reason: String) {
    val channel = requireSafeId(channelId, "channelId")
    val event = requireSafeId(eventId, "eventId")
    postAt(hubs, spaceId, "channels/$channel/events/$event/report", JSONObject().put("reason", reason).toString())
}

internal suspend fun HttpSpaceClient.closeReport(hubs: List<String>, spaceId: String, reportId: String) =
    postAt(hubs, spaceId, "reports/${requireSafeId(reportId, "reportId")}/close")

internal suspend fun HttpSpaceClient.createInvite(hubs: List<String>, spaceId: String, hours: Int, uses: Int?) =
    postAt(hubs, spaceId, "invites", JSONObject().put("hours", hours).apply { if (uses != null) put("uses", uses) }.toString())

internal suspend fun HttpSpaceClient.endInvite(hubs: List<String>, spaceId: String, code: String) =
    postAt(hubs, spaceId, "invites/${requireSafeId(code, "code")}/end")
