package chat.haydn.shared

/** Anyone can react to messages that don't exist, so a chat keeps the reactions to this many messages. */
internal const val MAX_REACTED_MESSAGES = 2_000

/**
 * Sets or clears [actor]'s one reaction to [target], by message and then by person. When there are too many, those to
 * messages this phone doesn't know go first, starting with the ones only [actor] reacted to. A message without reactions
 * stays in the list, because its copy among the older messages on the disk may still have the last one. For the same
 * reason it doesn't go before the others.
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
    next[target] = people
    val extra = next.size - MAX_REACTED_MESSAGES
    if (extra > 0) {
        next.keys.filter { it != target }.sortedBy {
            when {
                it in known -> 2
                next.getValue(it).keys.singleOrNull() == actor -> 0
                else -> 1
            }
        }.take(extra).forEach(next::remove)
    }
    return next
}

/**
 * After the messages in [paged] moved to the disk with the reactions they had. Those go first when there are too many, and
 * later changes stay, because only this list has them.
 */
internal fun Map<String, Map<String, String>>.withPaged(paged: Set<String>): Map<String, Map<String, String>> {
    val (saved, others) = entries.partition { it.key in paged }
    return (saved.filter { it.value.isNotEmpty() } + others).associate { it.key to it.value }
}
