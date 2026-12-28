package chat.haydn.shared

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Lets the user's message cut off a slow check that can be made again later. */
internal class GivingWay {
    private val waiting = AtomicInteger()
    @Volatile @PublishedApi internal var canStop = false
    @Volatile @PublishedApi internal var stopped = false

    /** Somebody is waiting until [end]. */
    inner class Request {
        private val waits = AtomicBoolean(true)
        fun end() {
            if (waits.getAndSet(false)) waiting.decrementAndGet()
        }
    }

    fun request(): Request = Request().also { waiting.incrementAndGet() }

    /** Asked during each request to a server that takes long. */
    fun mustStop(): Boolean = (canStop && waiting.get() > 0).also { if (it) stopped = true }

    /** For whoever has the turn. False if somebody else needed it, and [check] has to run again after that. */
    suspend inline fun during(check: () -> Unit): Boolean {
        stopped = false
        canStop = true
        try {
            check()
        } finally {
            canStop = false
        }
        return !stopped
    }
}
