package chat.haydn.shared

import android.util.Log

/**
 * Only in builds for tests: which kinds of accounts each server hears of, so that a test on phones notices when a real
 * account and one of a chat come together again. Only the kind is written down, never an ID, a server's address or content.
 */
internal class RequestKinds(private val bundle: () -> PersistedBetaBundle) {
    fun signed(method: String, target: String, me: ChatAccount?, ahead: Boolean = false) {
        write { "$method ${withKinds(target.removePrefix("/origin/").replaceBefore('/', ""))} signed ${if (ahead) "ahead " else ""}by ${if (me == null) ME else bundle().kindOf(me.accountIdHex).let { if (it == GROUP || it == SPACE || it == CALLS) it else CHAT }}" }
    }

    fun sent(method: String, url: String, body: ByteArray?) {
        write {
            val address = url.substringAfter("://")
            val named = if (body == null || body.size > MOST_BYTES) emptyList() else
                ID.findAll(body.decodeToString()).map { it.value }.distinct().map { bundle().kindOf(it) }.filter { it != OTHER }.distinct().toList()
            "$method ${withKinds("/" + address.substringAfter('/', ""))} at ${placeOf(url)}" + if (named.isEmpty()) "" else " names ${named.sorted().joinToString("+")}"
        }
    }

    private fun placeOf(url: String): String {
        val server = OhttpRoutingPolicy.normalizeOrigin(url)
        val own = bundle().appState.relayUrls.map(OhttpRoutingPolicy::normalizeOrigin).indexOf(server)
        return if (own >= 0) "own server $own" else "another server"
    }

    private fun withKinds(path: String): String = ID.replace(path) { "{${bundle().kindOf(it.value)}}" }.replace(LONG, "{$OTHER}")

    private inline fun write(line: () -> String) {
        runCatching { Log.i(TAG, line()) }
    }

    internal companion object {
        const val TAG = "HaydnWho"
        const val ME = "me"
        const val THEM = "them"
        const val CHAT = "chat"
        const val GROUP = "group"
        const val SPACE = "space"
        const val CALLS = "calls"
        const val THEIR_CHAT = "their-chat"
        const val OTHER = "id"
        private const val MOST_BYTES = 64 * 1024
        private val ID = Regex("(?<![0-9a-f])[0-9a-f]{64}(?![0-9a-f])")
        private val LONG = Regex("(?<![0-9a-f])[0-9a-f]{32}(?![0-9a-f])")
    }
}

/** The user's real account, that of somebody else, or the ones that are only for a chat, a group or a Space. */
internal fun PersistedBetaBundle.kindOf(id: String): String = when {
    id == appState.meAccountIdHex -> RequestKinds.ME
    smallGroups.values.any { group -> listOfNotNull(group.me, group.sendsAs, group.callsAs).any { it.accountIdHex == id } } -> RequestKinds.GROUP
    allSpaceAccounts().any { it.keys?.accountIdHex == id } -> RequestKinds.SPACE
    conversationMeta.values.any { it.callsAs?.accountIdHex == id } -> RequestKinds.CALLS
    chatAccounts().any { it.accountIdHex == id } -> RequestKinds.CHAT
    conversationMeta.values.any { it.peerAccountIdHex == id } || pendingOutgoingInvites.values.any { it.creatorReal == id } ||
        pendingOutgoingHandles.values.any { it.targetAccount == id } || verifiedIntroductions.values.any { it.senderAccount == id } ||
        appState.pendingHandleRequests.any { it.senderAccount == id } || smallGroups.values.any { id in it.memberAccountIds } -> RequestKinds.THEM
    conversationMeta.values.any { it.peerSide == id } || pendingOutgoingInvites.values.any { it.creatorAccount == id } ||
        verifiedIntroductions.values.any { it.peer.side == id } || appState.pendingHandleRequests.any { it.askedBy == id || it.peer?.side == id } -> RequestKinds.THEIR_CHAT
    else -> RequestKinds.OTHER
}
