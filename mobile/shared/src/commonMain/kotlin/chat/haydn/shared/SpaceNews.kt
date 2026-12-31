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

/** The same for the hub, with the [name] that the user's account in this Space got from it. */
@Serializable
internal data class AskedAbout(val name: String, val id: String, val all: Boolean = false)

/**
 * `POST /v1/news`. [since] is the time of an earlier answer. Without anything newer, this one may take [waitSeconds]. One
 * question for all Spaces of a hub saves connections, but tells it that their accounts are on the same phone.
 */
@Serializable
internal data class SpaceNewsQuestion(val since: Long?, @SerialName("wait_seconds") val waitSeconds: Int, val spaces: List<AskedAbout>)

/** By the hub's clock, or 0. */
@Serializable
data class SpaceNewsTimes(
    @SerialName("mentioned_ms") val mentionedMs: Long = 0,
    @SerialName("posted_ms") val postedMs: Long = 0,
    /** For admins: when files were refused, because very many came in that day. */
    @SerialName("full_ms") val fullMs: Long = 0,
)

@Serializable
data class SpaceNewsAnswer(
    val now: Long, val waits: Boolean = false, val spaces: Map<String, SpaceNewsTimes> = emptyMap(),
    /** Spaces whose name isn't good any more. */
    val renew: List<String> = emptyList(),
)

enum class SpaceSignal { MENTIONED, FULL, POSTED }

/** Tells which answers are news. A hub can repeat the last one, because two things can happen in the same moment. */
class SpaceNewsWatch {
    private val seen = HashMap<Pair<String, String>, SpaceNewsTimes>()

    /** Each is an alert of its own. New posts are none if somebody was mentioned, because that says as much. */
    fun take(hub: String, answer: SpaceNewsAnswer): Set<SpaceSignal> {
        val signals = mutableSetOf<SpaceSignal>()
        for ((space, times) in answer.spaces) {
            val before = seen[hub to space] ?: SpaceNewsTimes()
            if (times.mentionedMs > before.mentionedMs) signals += SpaceSignal.MENTIONED
            if (times.fullMs > before.fullMs) signals += SpaceSignal.FULL
            if (times.postedMs > before.postedMs) signals += SpaceSignal.POSTED
            seen[hub to space] = SpaceNewsTimes(maxOf(before.mentionedMs, times.mentionedMs), maxOf(before.postedMs, times.postedMs), maxOf(before.fullMs, times.fullMs))
        }
        if (SpaceSignal.MENTIONED in signals) signals -= SpaceSignal.POSTED
        return signals
    }
}

/** Which Spaces to ask each hub about. */
internal fun HaydnAppState.watchedSpaces(): Map<String, List<WatchedSpace>> = if (!isOnboarded) emptyMap() else spaces
    .filter { it.alertsNow != SpaceAlerts.NONE }
    .groupBy { it.activeHubUrl.ifBlank { spaceHubUrls.firstOrNull().orEmpty() } }.filterKeys { it.isNotBlank() }
    .mapValues { (_, those) -> those.map { WatchedSpace(it.id, it.alertsNow == SpaceAlerts.ALL) }.sortedBy { it.id } }

/**
 * What to ask one hub next. It takes [MOST_WATCHED] Spaces in one question, so with more of them the questions take turns,
 * and each waits for less long. All together they are as many as for a few Spaces. [since]: the hub's last answer before this.
 */
internal class SpaceNewsTurns(spaces: List<WatchedSpace>, since: Long?) {
    private val parts = spaces.chunked(MOST_WATCHED)
    private val upToMs = MutableList(parts.size) { since }
    private var turn = -1

    fun next(): List<WatchedSpace> {
        turn = (turn + 1) % parts.size
        return parts[turn]
    }

    /** About those of [next] that have a name in [names]. [seconds]: how long a question may take on this network. */
    fun question(names: Map<String, String>, seconds: Int) = SpaceNewsQuestion(
        upToMs[turn], (seconds / parts.size).coerceAtLeast(LEAST_SECONDS), parts[turn].mapNotNull { space -> names[space.id]?.let { AskedAbout(it, space.id, space.all) } },
    )

    /** Up to when everything from this hub is known, or null if some Spaces have had no turn yet. */
    fun answered(nowMs: Long): Long? {
        upToMs[turn] = nowMs
        return if (null in upToMs) null else upToMs.minOf { it!! }
    }

    private companion object {
        /** What a hub takes in one question. */
        const val MOST_WATCHED = 200
        const val LEAST_SECONDS = 5
    }
}
