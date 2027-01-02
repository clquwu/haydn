package chat.haydn.shared

/** Anyone can react to messages that don't exist, so a chat keeps this many reacted messages apart from its older pages. */
internal const val MAX_REACTIONS_APART = 1_000

/** In an entry of the list: the reactions it doesn't name are as they were saved with the message. */
private const val REST_AS_SAVED = "rest"

/**
 * Sets or clears [actor]'s one reaction to [target], by message and then by person. [before] are the message's own
 * reactions, or null if it isn't loaded. Then the list only has what changed, see [changedBy].
 */
internal fun Map<String, Map<String, String>>.withReaction(
    target: String,
    actor: String,
    emoji: String?,
    before: Map<String, String>?,
): Map<String, Map<String, String>> {
    val people = (this[target] ?: before ?: mapOf(REST_AS_SAVED to "")).toMutableMap()
    when {
        !emoji.isNullOrEmpty() -> people[actor] = emoji
        REST_AS_SAVED in people -> people[actor] = ""
        else -> people.remove(actor)
    }
    // At the end, because the oldest go first when there are too many.
    return this - target + (target to people)
}

/** A message's own reactions after the [changes] that the list has for it. */
internal fun Map<String, String>.changedBy(changes: Map<String, String>?): Map<String, String> = when {
    changes == null -> this
    REST_AS_SAVED in changes -> (this + changes - REST_AS_SAVED).filterValues { it.isNotEmpty() }
    else -> changes
}

/**
 * Records [atMs] for [actor]'s reaction to [target] if it is strictly newer than what was recorded,
 * returning the updated map (bounded to [MAX_REACTIONS_APART] targets), or null if older/replayed.
 */
internal fun Map<String, Map<String, Long>>.withNewerReactionTime(
    target: String,
    actor: String,
    atMs: Long,
): Map<String, Map<String, Long>>? {
    val prior = this[target]?.get(actor)
    if (prior != null && atMs <= prior) return null
    val people = this[target].orEmpty() + (actor to atMs)
    val next = this - target + (target to people)
    return if (next.size <= MAX_REACTIONS_APART) next
    else next.entries.drop(next.size - MAX_REACTIONS_APART).associate { it.key to it.value }
}
