package chat.haydn.shared

import kotlinx.serialization.Serializable

/** A server's answer to `POST /v1/changes`: one mark for each name, in the order they were asked for. */
@Serializable
data class ChangeReply(val since: String, val marks: List<Long>)

/** The name under which a server marks changes to one's own account. It is only valid together with [since]. */
@Serializable
data class ChangeName(val since: String, val name: String)

/** Grows each time a server saves something under a name. A server that restarts has another [since]. */
data class ChangeMark(val server: String, val since: String, val number: Long)

/** Remembers what was already looked at, so only what changed needs another look. */
class ChangeWatch {
    private val lookedAt = mutableMapOf<String, ChangeMark>()
    private val settled = mutableMapOf<String, ChangeMark>()

    fun hasNews(name: String, mark: ChangeMark): Boolean = settled[name] != mark

    /**
     * Call this after a look at everything under [name], with the [mark] from before it. Settled after two looks for the
     * same mark: the first may bring something that needs another step, or end before everything was read.
     */
    fun looked(name: String, mark: ChangeMark, finished: Boolean) {
        if (finished && lookedAt[name] == mark) settled[name] = mark
        if (finished) lookedAt[name] = mark else lookedAt.remove(name)
    }
}
