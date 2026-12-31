package chat.haydn.shared

/*
 * While none of its servers answers, a group goes on over Quilibrium. The letters are the ones that wait
 * for its boxes, and they still go there later, for whoever wasn't there. All members use the same inbox, which comes from
 * the group's key: another one with each key, and another one each day. So nobody else can find or read it, a node can't tell
 * whose it is, and whoever was removed doesn't know the next one. `BetaControllerGroupsOnNodes.kt` does the work.
 */

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS

/** Somebody who was away may still write with a key that was replaced since. */
private const val READ_OLD_KEYS_MS = 3 * DAY_MS
private const val MOST_KEYS = 4
/** Nodes forget a letter after this. */
private const val LETTERS_STAY_MS = 7 * DAY_MS
/** How long nothing counts as lost after the servers were down: not everybody is back at once. */
internal const val AFTER_OUTAGE_MS = DAY_MS

/** Shown to the user. */
const val GROUP_CALL_NEEDS_SERVER = "The group’s servers don’t answer right now. Calls in a group need one."

/** What nodes get: a [letter] as the boxes get it, when it was written, and whether a locked phone tells about it. */
internal class NodeLetter(val letter: ByteArray, val atMs: Long, val alerts: Boolean) {
    fun encode(): ByteArray = byteArrayOf(VERSION, if (alerts) 1 else 0) + ByteArray(8) { (atMs ushr (56 - 8 * it)).toByte() } + letter

    companion object {
        private const val VERSION: Byte = 1
        private const val HEAD = 10

        /** Null for one from a newer version, or for rubbish. */
        fun decode(bytes: ByteArray): NodeLetter? =
            if (bytes.size <= HEAD || bytes[0] != VERSION) null
            else NodeLetter(bytes.copyOfRange(HEAD, bytes.size), (2 until HEAD).fold(0L) { all, i -> (all shl 8) or (bytes[i].toLong() and 0xff) }, bytes[1] == 1.toByte())
    }
}

/** The names of an inbox on this phone. It writes and reads there as if these were two. */
internal fun nodeBox(secret: String, writes: Boolean): String =
    PlatformCrypto.sha256("haydn group nodes/1|${if (writes) "write" else "read"}|$secret".encodeToByteArray()).toHexLower()

/**
 * How much groups may leave on nodes. News about removed devices comes out of the same half of what a node takes from a
 * phone, and always needs some room.
 */
internal class NodeBudget {
    private val sent = ArrayDeque<Pair<Long, Int>>()

    fun take(bytes: Int, nowMs: Long): Boolean {
        while (sent.isNotEmpty() && nowMs - sent.first().first !in 0 until HOUR_MS) sent.removeFirst()
        val packets = 1 + bytes / PACKET
        if (sent.sumOf { it.second } + packets > MOST_AN_HOUR) return false
        sent.addLast(nowMs to packets)
        return true
    }

    companion object {
        const val MOST_AN_HOUR = 50
        private const val PACKET = 60_000
    }
}

/** Whether the group has to be looked for on nodes: none of the servers that it uses, or used until lately, answers. */
internal fun GroupSecrets.isCutOff(nowMs: Long, isSilent: (String) -> Boolean): Boolean =
    boxes.filter { !it.gone && (it.replacedAtMs == 0L || nowMs - it.replacedAtMs in 0 until DAY_MS) }
        .groupBy { it.replacedAtMs }.values.any { together -> together.all { isSilent(it.box.server) } }

/** The keys whose inboxes are read, the newest first. */
internal fun GroupSecrets.keysOnNodes(nowMs: Long): List<GroupKey> =
    keys.filter { it.replacedAtMs == 0L || nowMs - it.replacedAtMs in 0 until READ_OLD_KEYS_MS }.take(MOST_KEYS)

/**
 * What waits for boxes on servers that don't answer, in its order, with the key of its inbox. Nothing of a call: without a
 * server hardly any would come about, and all of its messages would take the room of others.
 */
internal fun GroupSecrets.postsForNodes(isSilent: (String) -> Boolean): List<Pair<GroupKey, BoxPost>> {
    val using = current.map { it.box.id }
    return posts.filter { post ->
        val to = (post.left?.ifEmpty { null } ?: using).toSet()
        val waiting = boxes.filter { it.box.id in to && !it.gone }
        post.message.isNotEmpty() && post.nodes != BoxPost.ON_NODES && !post.sent && post.keepSeconds == 0 && post.wakes != WakeKind.CALL.name &&
            waiting.isNotEmpty() && waiting.all { isSilent(it.box.server) }
    }.mapNotNull { post -> keyOf(post)?.let { it to post } }
}

/** [nodes] is what happened to these [messages]. One that was only for nodes has nothing left to wait for. */
internal fun GroupSecrets.withNodes(messages: Set<String>, nodes: Int): GroupSecrets =
    copy(posts = posts.map { if (it.message in messages) it.copy(nodes = nodes) else it }.filterNot { it.nodes == BoxPost.ON_NODES && it.left?.isEmpty() == true })

/**
 * On the owner's phone, at the start of an outage: the current key once more, for those who only have the one before. The
 * letter that brought it is in the boxes. Only nodes get this one.
 */
internal fun GroupSecrets.withKeyAgain(group: String, me: String, nowMs: Long): GroupSecrets {
    val before = keys.getOrNull(1)?.takeIf { nowMs - it.replacedAtMs in 0 until LETTERS_STAY_MS } ?: return this
    if (slots.isEmpty() || current.isEmpty() || plans.holdsUp) return this
    return withPost(sealedKeyAgain(group, me, before), nowMs, only = emptyList())
}
