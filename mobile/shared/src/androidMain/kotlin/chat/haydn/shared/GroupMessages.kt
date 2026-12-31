package chat.haydn.shared

/** Between the ID that was sent and the account that sent it. An ID from another phone never has it. */
private const val SENDER_MARK = ':'

/** The ID of a message as it was sent, which is what other phones know. */
internal fun sentId(eventIdHex: String): String = eventIdHex.substringBefore(SENDER_MARK)

/**
 * The messages of a group by ID and sender. Senders pick the IDs, so a member can use the one of somebody else's message
 * again. The first message here keeps the plain ID, and one of another member gets the sender's account behind it.
 * Which one is first can differ between phones, so replies and reactions also say who sent the message they mean.
 */
internal class GroupMessages(private val group: SmallGroupMeta, private val myAccount: String, messages: List<BetaMessage>) {
    private val byId = messages.associateBy { it.eventIdHex }

    /** The ID for a message that just arrived. Null if it is here already. */
    fun newId(sentId: String, sender: String): String? {
        val first = byId[sentId]
        if (first != null && !first.fromMe && first.senderAccount == sender) return null
        val withSender = "$sentId$SENDER_MARK$sender"
        return if (withSender in byId) null else if (first == null) sentId else withSender
    }

    /**
     * The message that somebody replies or reacts to. Null if it could be another one. Their phone doesn't know the [sender]
     * of a message that isn't loaded there.
     */
    fun meant(sentId: String, sender: String?): String? {
        if (sender == null) return sentId.takeIf { group.memberAccountIds.none { isReused("$sentId$SENDER_MARK$it") } }
        val withSender = "$sentId$SENDER_MARK$sender"
        if (isReused(withSender)) return withSender
        return sentId.takeIf { it !in byId || senderOf(it) == sender }
    }

    /** Also when the message isn't loaded any more. */
    private fun isReused(withSender: String) = withSender in byId || withSender in group.reusedIds

    /** Null if the message isn't loaded. */
    fun senderOf(eventIdHex: String): String? {
        val message = byId[eventIdHex] ?: return null
        return when {
            SENDER_MARK in eventIdHex -> eventIdHex.substringAfter(SENDER_MARK)
            message.fromMe -> myAccount
            else -> message.senderAccount
        }
    }
}

/** Each message of somebody else by its ID and its sender. */
internal fun List<BetaMessage>.namesOfOthers(): Set<String> = filter { !it.fromMe }.mapTo(HashSet()) { message ->
    if (SENDER_MARK in message.eventIdHex) message.eventIdHex else "${message.eventIdHex}$SENDER_MARK${message.senderAccount}"
}

/** One page has 250 messages. More than a few can only cover the same time if clocks were wrong. */
private const val MOST_PAGES_TO_LOOK_IN = 6

/** Whether an older message, written [atMs], is in a page that isn't loaded. [namesIn] reads one, see [namesOfOthers]. */
internal fun PersistedBetaBundle.isInHistory(group: String, sentId: String, sender: String, atMs: Long, namesIn: (file: String) -> Set<String>): Boolean {
    val name = "$sentId$SENDER_MARK$sender"
    return localHistory[group]?.pages.orEmpty().filter { it.newestAtMs >= atMs }.take(MOST_PAGES_TO_LOOK_IN).any { name in namesIn(it.file) }
}

private const val MOST_REUSED_IDS = 200

/** Remembers a message whose ID was taken already. Does nothing for the ID of any other message. */
internal fun PersistedBetaBundle.withReusedId(groupId: String, eventIdHex: String?): PersistedBetaBundle {
    val group = smallGroups[groupId]
    if (group == null || eventIdHex == null || SENDER_MARK !in eventIdHex) return this
    val ids = (group.reusedIds - eventIdHex + eventIdHex).takeLast(MOST_REUSED_IDS)
    return copy(smallGroups = smallGroups + (groupId to group.copy(reusedIds = ids)))
}

/** Null if [conversationId] isn't a group. */
internal fun AndroidHaydnBetaController.groupMessages(conversationId: String): GroupMessages? {
    val group = bundle.smallGroups[conversationId] ?: return null
    val chat = bundle.appState.conversations.firstOrNull { it.id == conversationId }
    return GroupMessages(group, bundle.appState.meAccountIdHex, hydratedOlderMessages[conversationId].orEmpty() + chat?.messages.orEmpty())
}
