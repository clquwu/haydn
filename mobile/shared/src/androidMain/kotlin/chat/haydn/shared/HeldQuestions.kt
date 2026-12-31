package chat.haydn.shared

import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Questions that a server answers once there is news, so that the app doesn't have to ask every few seconds.
 * The other half is services/haydn-relay/src/waiting.rs in haydn-nodes.
 */

/** Tells a server in between that the answer may take this long. Always the same, because it could learn from it. */
internal const val WAIT_HEADER = "x-haydn-wait"

/** Each takes a thread. These are extra ones, so other requests never wait for them. */
internal const val MOST_HELD = 24
private const val END_AGAIN_MS = 200L
private val holders = Dispatchers.IO.limitedParallelism(MOST_HELD)

/** A server has the question, but its answer never came. */
internal class NoAnswerException : IOException("No answer came")

/** One question on its way. */
internal class HeldQuestion(seconds: Int) {
    private var connection: HttpURLConnection? = null
    private var isOver = false

    /** Whether a server has it. */
    @Volatile var arrived = false

    /** Nothing of it runs any more. */
    @Volatile var ended = false

    val readTimeoutMs = (seconds + 20) * 1_000

    @Synchronized
    fun started(connection: HttpURLConnection) {
        if (isOver) throw IOException("Nobody waits for this answer any more")
        this.connection = connection
        arrived = false
    }

    /** Giving up before the connection was made ends nothing, so ask again once the question is out. */
    @Synchronized
    fun sent() {
        if (isOver) throw IOException("Nobody waits for this answer any more")
        arrived = true
    }

    /** The connection can be used again. */
    @Synchronized
    fun answered() {
        connection = null
    }

    @Synchronized
    fun giveUp() {
        isOver = true
        connection?.let { runCatching { it.disconnect() } }
    }
}

/** Asks with [ask]. Its connection ends as soon as nobody waits for the answer, which also tells the server. */
internal suspend fun <T> hold(seconds: Int, ask: (HeldQuestion) -> T): T = coroutineScope {
    val question = HeldQuestion(seconds)
    val watcher = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            // Ending a connection that is only being made ends nothing. Without trying again, that question would go on to its end.
            withContext(NonCancellable) {
                question.giveUp()
                while (!question.ended) { delay(END_AGAIN_MS); question.giveUp() }
            }
        }
    }
    try {
        withContext(holders) { ask(question) }
    } catch (e: Exception) {
        // Ending the connection looks like a failure too, and not always like one of the network.
        coroutineContext.ensureActive()
        throw e
    } finally {
        question.ended = true
        watcher.cancel()
    }
}

/** Remembers when an answer didn't come at all, for the next question. */
internal suspend fun <T> AndroidHaydnBetaController.holdForNews(ask: suspend (seconds: Int) -> T): T {
    val seconds = synchronized(holdTimes) { holdTimes.next(NetworkWatch.returns.value) }
    val start = SystemClock.elapsedRealtime()
    try {
        return ask(seconds).also {
            if (SystemClock.elapsedRealtime() - start >= seconds * 1000L) synchronized(holdTimes) { holdTimes.lasted() }
        }
    } catch (e: NoAnswerException) {
        synchronized(holdTimes) { holdTimes.brokeOff(seconds) }
        throw e
    }
}
