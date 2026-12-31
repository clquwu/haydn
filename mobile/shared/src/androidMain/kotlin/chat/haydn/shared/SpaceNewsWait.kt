package chat.haydn.shared

import android.os.SystemClock
import kotlin.random.Random
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

/**
 * When this phone may talk to the servers of Spaces by itself.
 *
 * After a start and after a change of network, the real account comes back to its servers at once. If the accounts of the
 * Spaces came back in the same moments, whoever runs all of these servers could tell after some days whose they are. So each
 * server of a Space has a random time of its own by then, unless the user opens the Spaces and would wait for it.
 *
 * All times are those of a clock that also goes on while the phone sleeps.
 */
internal class SpaceNewsWait(private val leastMs: Long = LEAST_MS, private val mostMs: Long = MOST_MS, private val random: Random = Random.Default) {
    /** [firstMs]: the first start or change of network that this server hasn't been asked after. */
    private class Turn(var firstMs: Long, var atMs: Long, var isOver: Boolean = false)

    private val turns = HashMap<String, Turn>()
    private var network: Int? = null
    private var changedMs = 0L
    private val opened = MutableStateFlow(false)

    /** Since the last start or change of network, somebody has been in the Spaces of this phone. */
    val isOpen: Boolean get() = opened.value

    /** Called with every question, and does nothing if [now] is no other network than before. */
    @Synchronized
    fun follow(now: Int, nowMs: Long) {
        if (now == network) return
        network = now
        changedMs = nowMs
        opened.value = false
        for (turn in turns.values) {
            // A network that keeps changing doesn't put it off for ever.
            if (turn.isOver || nowMs - turn.firstMs >= mostMs) turn.firstMs = nowMs
            turn.isOver = false
            turn.atMs = drawn(turn.firstMs)
        }
    }

    private fun drawn(firstMs: Long): Long {
        val latest = firstMs + mostMs
        val earliest = minOf(changedMs + leastMs, latest)
        return if (earliest < latest) random.nextLong(earliest, latest) else latest
    }

    /** How long to leave this server alone. */
    @Synchronized
    fun leftMs(hub: String, nowMs: Long): Long {
        val turn = turns.getOrPut(hub) { Turn(changedMs, drawn(changedMs)) }
        return if (isOpen || turn.isOver) 0L else (turn.atMs - nowMs).coerceAtLeast(0L)
    }

    /** This server hears from the phone now, so another change of network counts anew for it. */
    @Synchronized
    fun asks(hub: String) { turns[hub]?.isOver = true }

    /** How long to leave all of them alone, also for what isn't about news. */
    @Synchronized
    fun quietMs(nowMs: Long): Long = if (isOpen) 0L else (changedMs + leastMs - nowMs).coerceAtLeast(0L)

    fun open() { opened.value = true }

    /** What comes first: the time of [hub], somebody opens the Spaces, or [isThere]. */
    suspend fun awaitTurn(hub: String, isThere: Flow<Boolean>, nowMs: () -> Long) {
        while (true) {
            val left = leftMs(hub, nowMs())
            if (left == 0L || withTimeoutOrNull(left) { merge(opened, isThere).first { it } } != null) return
        }
    }

    /** What the phone does next to a round of the real account waits this long, so that they aren't at the same moment. */
    fun asideMs(): Long = if (isOpen || leastMs == 0L) 0L else random.nextLong(5_000L, 45_000L)

    companion object {
        const val LEAST_MS = 60_000L
        const val MOST_MS = 15 * 60_000L
    }
}

/**
 * A test on phones can put its own wait into the file `spaces-wait`, the shortest and the longest in seconds. With the file
 * `records-soon` nothing waits.
 */
internal fun AndroidHaydnBetaController.newSpaceNewsWait(): SpaceNewsWait {
    val asked = testLines("spaces-wait")?.firstOrNull()?.split(' ')?.mapNotNull(String::toLongOrNull)
    return when {
        asked?.size == 2 -> SpaceNewsWait(asked[0] * 1_000L, asked[1] * 1_000L)
        laterMs() == 0L -> SpaceNewsWait(0L, 0L)
        else -> SpaceNewsWait()
    }
}

/** The voice server of a Space is the same one, and the phone is connected to that anyway. */
internal suspend fun AndroidHaydnBetaController.awaitTurnOf(hub: String) {
    val isInVoice = combine(activeSpaceVoice, state) { voice, app -> voice.isIn && app.spaces.any { it.id == voice?.spaceId && it.activeHubUrl == hub } }
    spaceNews.wait.awaitTurn(hub, isInVoice, SystemClock::elapsedRealtime)
}
