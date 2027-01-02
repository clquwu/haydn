package chat.haydn.shared

import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What this phone knows about news in Spaces, as long as the app runs. */
internal class SpaceNewsState(newWait: () -> SpaceNewsWait) {
    /** What to ask with, by hub and Space. A locked phone can't sign, but it can still use this. */
    val names = ConcurrentHashMap<String, String>()
    val watch = SpaceNewsWatch()
    /** The `now` of each hub's last answer. */
    val upToMs = ConcurrentHashMap<String, Long>()
    /** Counts from the first time that somebody looks, which is when the account is open. */
    private val made by lazy(newWait)
    val wait: SpaceNewsWait get() = made.also { it.follow(NetworkWatch.returns.value, SystemClock.elapsedRealtime()) }
}

val AndroidHaydnBetaController.watchesSpaces: Boolean get() = state.value.watchedSpaces().isNotEmpty()

/**
 * Asks the hubs of all Spaces whether something happened there, as long as this runs, and lets them wait with the answer.
 * Whether it is this or the open screen that sees something first makes no difference. Each hub begins at a time of its own,
 * see [SpaceNewsWait], and a change at one of them doesn't make this phone ask the others anew.
 */
suspend fun AndroidHaydnBetaController.watchSpaces(pauseMs: (hub: String, askedAtMs: Long, mostMs: Long) -> Long, onNews: suspend (hub: String, Set<SpaceSignal>) -> Unit) = coroutineScope {
    val asked = state.map { it.watchedSpaces() }.distinctUntilChanged()
    val running = HashMap<String, Pair<Any, Job>>()
    combine(asked, NetworkWatch.returns, ::Pair).collect { (byHub, network) ->
        for (hub in running.keys - byHub.keys) running.remove(hub)?.second?.cancel()
        for ((hub, spaces) in byHub) {
            val what = spaces to network
            if (running[hub]?.first == what) continue
            running[hub]?.second?.cancel()
            running[hub] = what to launch {
                awaitTurnOf(hub)
                // The next network starts this again, with another wait.
                if (!NetworkWatch.online.value) awaitCancellation()
                spaceNews.wait.asks(hub)
                watchHub(hub, spaces, pauseMs, onNews)
            }
        }
    }
}

private suspend fun AndroidHaydnBetaController.watchHub(
    hub: String, spaces: List<WatchedSpace>, pauseMs: (String, Long, Long) -> Long, onNews: suspend (String, Set<SpaceSignal>) -> Unit,
) {
    val news = spaceNews
    val turns = SpaceNewsTurns(spaces, news.upToMs[hub] ?: state.value.spaceNewsUpToMs[hub])
    var offline = 0
    while (true) {
        val askedAtMs = SystemClock.elapsedRealtime()
        val answer = try {
            var why: Exception? = null
            val names = turns.next().mapNotNull { (id) ->
                val known = news.names["$hub|$id"] ?: try {
                    spaceClient(id).newsName(hub).also { news.names["$hub|$id"] = it }
                } catch (e: IOException) {
                    // One account that can't sign in doesn't hold up the others, but a hub that is down does.
                    if (e !is SpaceHttpStatusException) throw e
                    why = e
                    null
                }
                known?.let { id to it }
            }.toMap()
            val any = names.keys.firstOrNull() ?: throw why ?: IOException("No Space to ask about")
            holdForNews { seconds -> turns.question(names, seconds).let { spaceClient(any).awaitNews(hub, it, it.waitSeconds) } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            null
        } catch (_: Exception) {
            null
        }
        offline = if (answer == null) offline + 1 else 0
        if (answer != null) {
            // This device was replaced, or the hub was made anew. Signing in tells. What came meanwhile isn't known yet.
            answer.renew.forEach { news.names.remove("$hub|$it") }
            if (answer.renew.isEmpty()) turns.answered(answer.now)?.let { news.upToMs[hub] = it }
            val signals = news.watch.take(hub, answer)
            if (signals.isNotEmpty()) onNews(hub, signals)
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

/** A vault's messages come as those of a group, so that has to be quiet too. */
internal fun PersistedBetaBundle.withSpaceAlerts(spaceId: String, alerts: SpaceAlerts): PersistedBetaBundle {
    val space = appState.spaces.firstOrNull { it.id == spaceId } ?: return this
    if (space.alerts == alerts && !space.isQuietFromSetup) return this
    val next = copy(appState = appState.copy(spaces = appState.spaces.map { if (it.id == spaceId) it.copy(alerts = alerts, isQuietFromSetup = false) else it }))
    if ((alerts == SpaceAlerts.NONE) == (space.alertsNow == SpaceAlerts.NONE)) return next
    return space.vaultConversationIdByChannel.values.fold(next) { bundle, group -> bundle.withMuted(group, alerts == SpaceAlerts.NONE) }
}

internal suspend fun AndroidHaydnBetaController.findSpaceMembersNow(spaceId: String, typed: String): List<SpaceMemberInfo> {
    val app = state.value
    val space = app.spaces.single { it.id == spaceId }
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(listOf(space.activeHubUrl) + space.hubs, emptyList())
    return spaceClient(spaceId).members(hubs, spaceId, 0, typed).second.members
}
