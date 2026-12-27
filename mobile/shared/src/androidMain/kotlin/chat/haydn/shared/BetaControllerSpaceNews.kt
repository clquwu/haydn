package chat.haydn.shared

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What this phone knows about news in Spaces, as long as the app runs. */
internal class SpaceNewsState {
    /** What to ask each hub with. A locked phone can't sign, but it can still use this. */
    val names = ConcurrentHashMap<String, String>()
    val watch = SpaceNewsWatch()
    /** The `now` of each hub's last answer. */
    val upToMs = ConcurrentHashMap<String, Long>()
}

val AndroidHaydnBetaController.watchesSpaces: Boolean get() = state.value.watchedSpaces().isNotEmpty()

/**
 * Asks the hubs of all Spaces whether something happened there, as long as this runs, and lets them wait with the answer.
 * Whether it is this or the open screen that sees something first makes no difference.
 */
suspend fun AndroidHaydnBetaController.watchSpaces(pauseMs: (hub: String, askedAtMs: Long, mostMs: Long) -> Long, onNews: suspend (SpaceSignal) -> Unit) {
    val asked = state.map { it.meAccountIdHex to it.watchedSpaces() }.distinctUntilChanged()
    combine(asked, NetworkWatch.returns) { what, _ -> what }.collectLatest { (account, byHub) ->
        coroutineScope {
            for ((hub, spaces) in byHub) launch { watchHub(hub, account, spaces, pauseMs, onNews) }
        }
    }
}

private suspend fun AndroidHaydnBetaController.watchHub(
    hub: String, account: String, spaces: List<WatchedSpace>, pauseMs: (String, Long, Long) -> Long, onNews: suspend (SpaceSignal) -> Unit,
) {
    val news = spaceNews
    var offline = 0
    while (true) {
        val askedAtMs = SystemClock.elapsedRealtime()
        val answer = try {
            val name = news.names["$hub|$account"] ?: spaceClient().newsName(hub, account).also {
                // A hub from before 28 December 2026. It may be updated some day.
                if (it == null) return delay(OLD_HUB_PAUSE_MS)
                news.names["$hub|$account"] = it
            }!!
            val since = news.upToMs[hub] ?: state.value.spaceNewsUpToMs[hub]
            holdForNews { spaceClient().awaitNews(hub, SpaceNewsQuestion(name, since, it, spaces), it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpaceHttpStatusException) {
            // This device was replaced, or the hub was made anew. Signing in tells.
            if (e.statusCode == 401) news.names.remove("$hub|$account")
            null
        } catch (_: Exception) {
            null
        }
        offline = if (answer == null) offline + 1 else 0
        if (answer != null) {
            news.upToMs[hub] = answer.now
            news.watch.take(hub, answer)?.let { onNews(it) }
        }
        val wait = SyncPollingPolicy.backgroundDelayMs(hasActiveCall = false, offline)
        // Not all phones at once, for example after the hub was restarted.
        delay(if (answer?.waits == true) pauseMs(hub, askedAtMs, wait) else wait + Random.nextLong(1_000L))
    }
}

/** After an update or a restart, this phone goes on from here. Best when the app closes, because until then its user saw everything. */
suspend fun AndroidHaydnBetaController.saveSpaceNewsTime() {
    if (spaceNews.upToMs.isEmpty()) return
    serializedTx {
        val now = bundle.appState.spaceNewsUpToMs + spaceNews.upToMs
        runCatching { if (now != bundle.appState.spaceNewsUpToMs) commitBundle(bundle.copy(appState = bundle.appState.copy(spaceNewsUpToMs = now))) }
    }
}

private const val OLD_HUB_PAUSE_MS = 6 * 3_600_000L

/** A vault's messages come as those of a group, so that has to be quiet too. */
internal fun PersistedBetaBundle.withSpaceAlerts(spaceId: String, alerts: SpaceAlerts): PersistedBetaBundle {
    val space = appState.spaces.firstOrNull { it.id == spaceId } ?: return this
    if (space.alerts == alerts) return this
    val next = copy(appState = appState.copy(spaces = appState.spaces.map { if (it.id == spaceId) it.copy(alerts = alerts) else it }))
    if ((alerts == SpaceAlerts.NONE) == (space.alerts == SpaceAlerts.NONE)) return next
    return space.vaultConversationIdByChannel.values.fold(next) { bundle, group -> bundle.withMuted(group, alerts == SpaceAlerts.NONE) }
}

internal suspend fun AndroidHaydnBetaController.findSpaceMembersNow(spaceId: String, typed: String): List<SpaceMemberInfo> {
    val app = state.value
    val space = app.spaces.single { it.id == spaceId }
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(space.activeHubUrl) + space.hubs, emptyList())
    return spaceClient().members(hubs, app.meAccountIdHex, spaceId, 0, typed).second.members
}
