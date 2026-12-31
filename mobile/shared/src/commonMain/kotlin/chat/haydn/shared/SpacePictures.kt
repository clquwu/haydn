package chat.haydn.shared

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/** [byAccount]: what could be found. [unanswered]: no server of the Space said what these have now. */
class SpacePictures(val byAccount: Map<String, ByteArray>, val unanswered: Set<String>)

private const val TRY_AGAIN_MS = 30_000L
private const val LONGEST_TRY_AGAIN_MS = 120_000L

/** Asks for the pictures of all [wanted] accounts. Without an answer, it asks again now and then, but not before [mayTryAgain]. */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun loadSpacePictures(
    wanted: ReceiveChannel<String>, mayTryAgain: suspend () -> Unit, ask: suspend (Set<String>) -> SpacePictures, show: suspend (String, ByteArray) -> Unit,
) {
    val missing = HashSet<String>()
    var pauseMs = TRY_AGAIN_MS
    while (true) {
        val next = if (missing.isEmpty()) wanted.receive() else select<String?> {
            wanted.onReceive { it }
            onTimeout(pauseMs) { null }
        }
        if (next == null) {
            mayTryAgain()
            pauseMs = (pauseMs * 2).coerceAtMost(LONGEST_TRY_AGAIN_MS)
        } else {
            missing += next
            // A screen shows many people at once, and one question is enough for all of them.
            delay(200)
        }
        while (true) missing += wanted.tryReceive().getOrNull() ?: break
        val answer = ask(missing.toSet())
        missing.retainAll(answer.unanswered)
        if (missing.isEmpty()) pauseMs = TRY_AGAIN_MS
        for ((account, picture) in answer.byAccount) show(account, picture)
    }
}
