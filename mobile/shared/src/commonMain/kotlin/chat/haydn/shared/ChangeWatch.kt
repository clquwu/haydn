package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** `POST /v1/changes`. With [since] and [marks] from an earlier answer, this one may take [waitSeconds] when it would be the same. */
@Serializable
internal data class ChangeQuestion(
    val names: List<String>,
    val since: String? = null,
    val marks: List<Long> = emptyList(),
    @SerialName("wait_seconds") val waitSeconds: Int? = null,
    /** Asks about the device list of this account instead, and about nothing else. */
    val list: String? = null,
)

/** One mark for each name, in the order they were asked for. [waits] is as in [WakeReport]. */
@Serializable
data class ChangeReply(val since: String, val marks: List<Long>, val waits: Boolean = false)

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

    /** Only the second look is missing, see [looked]. It doesn't have to wait, because it comes once for each mark. */
    fun needsOnlySecondLook(name: String, mark: ChangeMark): Boolean = hasNews(name, mark) && lookedAt[name] == mark

    /**
     * Call this after a look at everything under [name], with the [mark] from before it. Settled after two looks for the
     * same mark: the first may bring something that needs another step, or end before everything was read.
     */
    fun looked(name: String, mark: ChangeMark, finished: Boolean) {
        if (finished && lookedAt[name] == mark) settled[name] = mark
        // Another server can still have the mark from before.
        else if (!finished || settled[name] != mark) settled.remove(name)
        if (finished) lookedAt[name] = mark else lookedAt.remove(name)
    }
}
