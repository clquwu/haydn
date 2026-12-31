package chat.haydn.shared

/** Where a file is, and the accounts of those who can't fetch it from there. */
data class StoredFile(val servers: List<String>)

/**
 * Chooses servers for one file, one after the other, until everyone it is for can fetch it from one of theirs, or as
 * many of them as possible. [recipients] are the servers each account uses for the chat, [own] the sender's. [copies] are
 * enough if everybody can fetch one of them, with [onAll] it goes to all servers of the chat. [order] puts the best first.
 * One that [mayTake] says no to only gets it if there is no other way.
 */
internal class MediaPlacement(
    recipients: Map<String, Set<String>>,
    own: List<String>,
    copies: Int,
    onAll: Boolean = false,
    order: (List<String>) -> List<String> = { it },
    private val mayTake: (String) -> Boolean = { true },
) {
    private val recipients = recipients.filterValues { it.isNotEmpty() }
    private val theirs = order(this.recipients.values.flatten().distinct())
    private val own = order(own)
    private val wanted = maxOf(copies, if (onAll) theirs.size else 0).coerceAtMost(HaydnConstants.MAX_MEDIA_COPIES)
    private val tried = mutableSetOf<String>()
    val accepted = mutableListOf<String>()

    private fun waiting() = recipients.filterValues { servers -> servers.none { it in accepted } }

    /** The next server to try, or null when there are enough copies or nowhere left to go. */
    fun next(): String? {
        if (accepted.size >= HaydnConstants.MAX_MEDIA_COPIES) return null
        val waiting = waiting().values
        val server = theirs.filter { it !in tried && waiting.any { servers -> it in servers } }
            .maxWithOrNull(compareBy<String> { mayTake(it) }.thenBy { server -> waiting.count { server in it } })
            ?: (theirs + own).filter { it !in tried }.let { left -> left.firstOrNull(mayTake) ?: left.firstOrNull() }.takeIf { accepted.size < wanted }
        return server?.also { tried += it }
    }

    /** Null when nobody can fetch the file. */
    fun result(): StoredFile? {
        // People whose servers are all the sender's own, and all failed, may use another one of those as well.
        val outOfReach = waiting().filterValues { servers -> !own.containsAll(servers) || !tried.containsAll(servers) || accepted.none { it in own } }.keys
        val reachesSomebody = accepted.isNotEmpty() && (recipients.isEmpty() || outOfReach.size < recipients.size)
        return if (reachesSomebody) StoredFile(accepted.toList()) else null
    }
}
