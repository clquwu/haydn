package chat.haydn.shared

import org.json.JSONObject

/** Reads what moderators see. It doesn't take the transaction lock. */
internal suspend fun AndroidHaydnBetaController.spaceDeskNow(spaceId: String): SpaceDesk {
    val app = state.value
    val space = app.spaces.firstOrNull { it.id == spaceId } ?: throw NotDoneException("You’re no longer in this Space.")
    val (hub, desk) = onNewHub { spaceClient().desk(space.hubsToAsk(app), app.meAccountIdHex, spaceId) }
    return desk.copy(invites = desk.invites.map { it.copy(hub = hub) })
}

/** Changes something that isn't in the Space's settings. */
internal suspend fun AndroidHaydnBetaController.atDesk(spaceId: String, ask: suspend HttpSpaceClient.(AskedSpace) -> Unit) {
    val asked = serializedTx { candidateHubsFor(spaceId) }
    onNewHub { sayingTimeout { spaceClient().ask(asked) } }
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
    val minutes = (leftMs + 59_999) / 60_000
    val left = when {
        minutes <= 0 -> return HaydnErrorCopy.TIMEOUT
        minutes == 1L -> "1 minute"
        minutes < 120 -> "$minutes minutes"
        minutes < 48 * 60 -> "${(minutes + 59) / 60} hours"
        else -> "${(minutes + 24 * 60 - 1) / (24 * 60)} days"
    }
    return "A moderator put you in timeout. You can read, and post again in $left."
}

internal suspend fun HttpSpaceClient.setTimeout(hubs: List<String>, me: String, spaceId: String, whom: String, seconds: Long) {
    val account = requireHexAccount(whom, "whom")
    postAt(hubs, me, spaceId, "members/$account/timeout", JSONObject().put("seconds", seconds))
}

internal suspend fun HttpSpaceClient.reportMessage(hubs: List<String>, me: String, spaceId: String, channelId: String, eventId: String, reason: String) {
    val channel = requireSafeId(channelId, "channelId")
    val event = requireSafeId(eventId, "eventId")
    postAt(hubs, me, spaceId, "channels/$channel/events/$event/report", JSONObject().put("reason", reason))
}

internal suspend fun HttpSpaceClient.closeReport(hubs: List<String>, me: String, spaceId: String, reportId: String) =
    postAt(hubs, me, spaceId, "reports/${requireSafeId(reportId, "reportId")}/close", JSONObject())

internal suspend fun HttpSpaceClient.createInvite(hubs: List<String>, me: String, spaceId: String, hours: Int, uses: Int?) =
    postAt(hubs, me, spaceId, "invites", JSONObject().put("hours", hours).apply { if (uses != null) put("uses", uses) })

internal suspend fun HttpSpaceClient.endInvite(hubs: List<String>, me: String, spaceId: String, code: String) =
    postAt(hubs, me, spaceId, "invites/${requireSafeId(code, "code")}/end", JSONObject())
