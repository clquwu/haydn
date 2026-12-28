package chat.haydn.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/** What to do when "Hide from Sia nodes" is on and the servers don't send a file that Sia nodes have. */
enum class SiaAnswer { ONCE, ALWAYS, WAIT }

/** Files that can't be loaded wait here together, so there is one question for all of them. */
class SiaQuestion(private val nowMs: () -> Long) {
    private class State(val asked: CompletableDeferred<SiaAnswer>? = null, val waiting: Int = 0, val quietUntilMs: Long = 0L)

    // Several files ask at the same moment.
    private val state = MutableStateFlow(State())

    /** Whether the question should be on the screen. */
    val open: Flow<Boolean> = state.map { it.asked != null }.distinctUntilChanged()

    suspend fun ask(): SiaAnswer {
        if (nowMs() < state.value.quietUntilMs) return SiaAnswer.WAIT
        val question = state.updateAndGet { State(it.asked ?: CompletableDeferred(), it.waiting + 1, it.quietUntilMs) }.asked!!
        try {
            return question.await()
        } finally {
            // When nobody wants the files any more, for example because the chat was closed, the question goes too.
            state.update { now ->
                when {
                    now.asked !== question -> now
                    now.waiting <= 1 -> State(quietUntilMs = now.quietUntilMs)
                    else -> State(question, now.waiting - 1, now.quietUntilMs)
                }
            }
        }
    }

    fun answer(answer: SiaAnswer) {
        val question = state.value.asked ?: return
        // Every photo of a chat would ask again.
        val quietUntilMs = if (answer == SiaAnswer.WAIT) nowMs() + QUIET_MS else 0L
        state.update { if (it.asked === question) State(quietUntilMs = quietUntilMs) else it }
        question.complete(answer)
    }

    private companion object {
        const val QUIET_MS = 10 * 60_000L
    }
}
