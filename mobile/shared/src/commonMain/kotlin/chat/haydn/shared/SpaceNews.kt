package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Somebody a post is for. Its text has `@name` in it, unless it is a reply to them. */
@Serializable
data class SpaceMention(val account: String, val name: String = "")

/** What alerts on this phone. Everything still counts as unread. */
@Serializable
enum class SpaceAlerts {
    @SerialName("all")
    ALL,

    @SerialName("mentions")
    MENTIONS,

    @SerialName("none")
    NONE,
}

/** What a phone asks a hub about one Space. */
@Serializable
data class WatchedSpace(val id: String, val all: Boolean = false)

/** `POST /v1/news`. [since] is the time of an earlier answer. Without anything newer, this one may take [waitSeconds]. */
@Serializable
internal data class SpaceNewsQuestion(
    val name: String, val since: Long?, @SerialName("wait_seconds") val waitSeconds: Int, val spaces: List<WatchedSpace>,
)

/** By the hub's clock, or 0. */
@Serializable
data class SpaceNewsTimes(@SerialName("mentioned_ms") val mentionedMs: Long = 0, @SerialName("posted_ms") val postedMs: Long = 0)

@Serializable
data class SpaceNewsAnswer(val now: Long, val waits: Boolean = false, val spaces: Map<String, SpaceNewsTimes> = emptyMap())

enum class SpaceSignal { MENTIONED, POSTED }

/** Tells which answers are news. A hub can repeat the last one, because two things can happen in the same moment. */
class SpaceNewsWatch {
    private val seen = HashMap<Pair<String, String>, SpaceNewsTimes>()

    fun take(hub: String, answer: SpaceNewsAnswer): SpaceSignal? {
        var signal: SpaceSignal? = null
        for ((space, times) in answer.spaces) {
            val before = seen[hub to space] ?: SpaceNewsTimes()
            if (times.mentionedMs > before.mentionedMs) signal = SpaceSignal.MENTIONED
            else if (times.postedMs > before.postedMs && signal == null) signal = SpaceSignal.POSTED
            seen[hub to space] = SpaceNewsTimes(maxOf(before.mentionedMs, times.mentionedMs), maxOf(before.postedMs, times.postedMs))
        }
        return signal
    }
}

/** Which Spaces to ask each hub about. */
internal fun HaydnAppState.watchedSpaces(): Map<String, List<WatchedSpace>> = if (!isOnboarded) emptyMap() else spaces
    .filter { it.alerts != SpaceAlerts.NONE }
    .groupBy { it.activeHubUrl.ifBlank { spaceHubUrls.firstOrNull().orEmpty() } }.filterKeys { it.isNotBlank() }
    .mapValues { (_, those) -> those.map { WatchedSpace(it.id, it.alerts == SpaceAlerts.ALL) }.sortedBy { it.id }.take(MOST_WATCHED) }

/** What a hub takes in one question. */
private const val MOST_WATCHED = 200
