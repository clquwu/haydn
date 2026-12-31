package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/*
 * A round looks after many things: the account, usernames, invites, vouchers, backups, groups and more. Any server can refuse one of
 * them, or never answer. None of that may keep a message from being shown that is already there. So new messages are read
 * first, what fails is left for later, and while something takes long, whatever comes in is read in between.
 */

/** From then on, a round is slow, and messages are read beside it. */
internal const val SLOW_AFTER_MS = 3_000L
internal const val LOOK_BESIDE_MS = 500L
/** So long, the servers that answered wait for the others. */
internal const val OTHERS_ANSWER_WITHIN_MS = 1_500L

/**
 * Runs all [steps], each in a [turn] of its own. One that fails is noted in [issues], and the next one runs all the same. One that
 * had to give way runs again, up to [tries] times in all. False if [goesOn] said no, for example because there is another account now.
 */
internal suspend fun runSteps(
    steps: List<suspend () -> Unit>, givingWay: GivingWay, turn: suspend (suspend () -> Unit) -> Unit, issues: MutableList<String>, tries: Int, goesOn: () -> Boolean,
): Boolean {
    for (step in steps) {
        var triesLeft = tries
        do {
            var finished = true
            var isOver = false
            val issuesBefore = issues.size
            turn {
                if (!goesOn()) isOver = true
                else finished = givingWay.during {
                    try {
                        step()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        issues += "looking after your account"
                    }
                }
            }
            if (isOver) return false
            // Only somebody else was in the way, not a server.
            if (!finished) while (issues.size > issuesBefore) issues.removeAt(issues.lastIndex)
        } while (!finished && --triesLeft > 0)
    }
    return true
}

/** A round that breaks off has failed, for example because the phone was locked while it saved. The next one goes on from the disk. */
internal suspend fun <T> orFailure(round: suspend () -> Result<T>): Result<T> = try {
    round()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

/** Runs [rest]. If that is slow, [look] runs beside it, again and again until it is over. */
internal suspend fun <T> withLooksBeside(look: suspend () -> Unit, rest: suspend () -> T): T = coroutineScope {
    val isOver = CompletableDeferred<Unit>()
    launch {
        var pause = SLOW_AFTER_MS
        while (withTimeoutOrNull(pause) { isOver.await() } == null) {
            try {
                look()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The next round finds it.
            }
            pause = LOOK_BESIDE_MS
        }
    }
    try { rest() } finally { isOver.complete(Unit) }
}

/** Asks all [servers] at once. If some take long, [soFar] hears once what the others said. Null for those that don't answer. */
internal suspend fun <S : Any, A : Any> askTogether(servers: List<S>, ask: suspend (S) -> A?, soFar: (suspend (Map<S, A>) -> Unit)? = null): Map<S, A?> = coroutineScope {
    val answers = ConcurrentHashMap<S, A>()
    val all = servers.map { server ->
        async {
            server to try { ask(server) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }?.also { answers[server] = it }
        }
    }
    if (soFar != null) while (withTimeoutOrNull(OTHERS_ANSWER_WITHIN_MS) { all.joinAll() } == null) {
        if (answers.isEmpty()) continue
        soFar(answers.toMap())
        break
    }
    all.associate { it.await() }
}

/** Those [chats] last that may take long, so that no other has to wait for them. */
internal fun slowOnesLast(chats: Collection<String>, isSlow: (String) -> Boolean): List<String> = chats.partition { !isSlow(it) }.let { (quick, slow) -> quick + slow }
