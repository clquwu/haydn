package chat.haydn.shared

/** Where a file is, and the accounts of those who can't fetch it from there. */
data class StoredFile(val servers: List<String>, val outOfReach: Set<String> = emptySet())

/**
 * Chooses servers for one file, one after the other, until everyone it is for can fetch it from one of theirs, or as
 * many of them as possible. [recipients] are the servers each account uses for the chat, [own] the sender's, best first.
 */
internal class MediaPlacement(
    recipients: Map<String, Set<String>>,
    private val own: List<String>,
    minCopies: Int,
) {
    private val recipients = recipients.filterValues { it.isNotEmpty() }
    private val theirs = this.recipients.values.flatten().distinct()
    private val wanted = maxOf(minCopies, theirs.size).coerceAtMost(HaydnConstants.MAX_MEDIA_COPIES)
    private val tried = mutableSetOf<String>()
    val accepted = mutableListOf<String>()

    private fun waiting() = recipients.filterValues { servers -> servers.none { it in accepted } }

    /** The next server to try, or null when there are enough copies or nowhere left to go. */
    fun next(): String? {
        if (accepted.size >= HaydnConstants.MAX_MEDIA_COPIES) return null
        val waiting = waiting().values
        val server = theirs.filter { it !in tried && waiting.any { servers -> it in servers } }
            .maxByOrNull { server -> waiting.count { server in it } }
            ?: (theirs + own).firstOrNull { it !in tried }.takeIf { accepted.size < wanted }
        return server?.also { tried += it }
    }

    /** Null when nobody can fetch the file. */
    fun result(): StoredFile? {
        // People whose servers are all the sender's own, and all failed, may use another one of those as well.
        val outOfReach = waiting().filterValues { servers -> !own.containsAll(servers) || !tried.containsAll(servers) || accepted.none { it in own } }.keys
        val reachesSomebody = accepted.isNotEmpty() && (recipients.isEmpty() || outOfReach.size < recipients.size)
        return if (reachesSomebody) StoredFile(accepted.toList(), outOfReach) else null
    }
}
