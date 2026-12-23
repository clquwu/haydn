package chat.haydn.shared

/** Anyone can react to messages that don't exist, so a chat keeps the reactions to this many messages. */
internal const val MAX_REACTED_MESSAGES = 2_000

/**
 * Sets or clears [actor]'s one reaction to [target], by message and then by person. When there are too many, those to
 * messages this phone doesn't know go first, starting with the ones only [actor] reacted to.
 */
internal fun Map<String, Map<String, String>>.withReaction(
    target: String,
    actor: String,
    emoji: String?,
    known: Set<String>,
    before: Map<String, String> = emptyMap(),
): Map<String, Map<String, String>> {
    val next = toMutableMap()
    val people = (next.remove(target) ?: before).toMutableMap()
    if (emoji == null) people.remove(actor) else people[actor] = emoji
    if (people.isNotEmpty()) next[target] = people
    val extra = next.size - MAX_REACTED_MESSAGES
    if (extra > 0) {
        next.keys.filter { it != target }.sortedBy {
            when {
                it in known -> 2
                next.getValue(it).keys == setOf(actor) -> 0
                else -> 1
            }
        }.take(extra).forEach(next::remove)
    }
    return next
}
