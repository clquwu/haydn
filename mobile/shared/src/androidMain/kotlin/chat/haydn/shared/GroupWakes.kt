package chat.haydn.shared

private fun clean(url: String) = url.trim().trimEnd('/')

/** Locked phones may listen for [channel] on [server]. */
internal data class WakeAt(val channel: String, val server: String)

internal fun Map<String, List<String>>.places(): List<WakeAt> =
    flatMap { (channel, servers) -> servers.map { WakeAt(channel, it) } }

/** What a server does once it has saved the message that this came with. */
internal data class WakeAlong(val kind: WakeKind, val channels: List<String>) {
    val header get() = "${kind.wire} ${channels.joinToString(",")}"
}

/**
 * The wake-ups of one round of posting to [boxes]. A server that gets a message wakes by itself. The others are told as soon as
 * it's clear that they don't get it in this round, because locked phones may listen there.
 */
internal class RoundWakes(boxes: List<GroupBox>) {
    private val busy = boxes.toMutableList()
    private val out = LinkedHashMap<String, WakeKind>()
    private val woken = HashSet<Pair<String, WakeAt>>()

    /** Null for one that went out in an earlier round: its phones were told then, and would alert again. */
    @Synchronized
    fun along(post: BoxPost, server: String, all: List<WakeAt>): WakeAlong? {
        if (post.wakes.isEmpty() || post.sent && post.message !in out) return null
        val channels = all.filter { it.server == server }.map { it.channel }.take(MOST_WITH_A_MESSAGE)
        return if (channels.isEmpty()) null else WakeAlong(WakeKind.valueOf(post.wakes), channels)
    }

    /** The first server has it. */
    @Synchronized
    fun isOut(post: BoxPost) {
        if (post.wakes.isNotEmpty()) out[post.message] = WakeKind.valueOf(post.wakes)
    }

    /** [server] has it and woke these. */
    @Synchronized
    fun taken(post: BoxPost, server: String, along: WakeAlong?) {
        along?.channels?.forEach { woken += post.message to WakeAt(it, server) }
    }

    /** Nothing more goes into [box] in this round. */
    @Synchronized
    fun isDone(box: GroupBox) { busy -= box }

    /** Each one only once. */
    @Synchronized
    fun toTell(all: List<WakeAt>): List<Pair<WakeAt, WakeKind>> {
        val working = busy.mapTo(HashSet()) { clean(it.server) }
        return out.flatMap { (message, kind) -> all.filter { it.server !in working && woken.add(message to it) }.map { it to kind } }
    }

    companion object {
        /** A server takes no more with one message. */
        const val MOST_WITH_A_MESSAGE = 16
    }
}
