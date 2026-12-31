package chat.haydn.shared

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lets those who want the same thing go one after the other. */
internal class Turns {
    private class Turn(val mutex: Mutex = Mutex(), var wanted: Int = 0)

    private val turns = HashMap<String, Turn>()

    suspend fun <T> oneAtATime(name: String, work: suspend () -> T): T {
        val turn = synchronized(turns) { turns.getOrPut(name, ::Turn).also { it.wanted++ } }
        try {
            return turn.mutex.withLock { work() }
        } finally {
            synchronized(turns) { if (--turn.wanted == 0) turns -= name }
        }
    }

    internal val size: Int get() = synchronized(turns) { turns.size }
}
