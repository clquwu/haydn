package chat.haydn.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/*
 * A chat can go over Quilibrium, a network of nodes that many people run, instead of over Haydn's servers
 * (`core/haydn-quil-delivery`). Both people have to turn that on. They tell each other inside the chat, and its owner
 * then says how. Until both know, everything goes over the servers as before.
 */

/** [address] is `host:port`. Nobody else can answer for a node, because of its [id] (`Qm…`). */
@Serializable
data class QuilibriumNode(val address: String, val id: String)

/** A node that this app knows, and who runs it. */
data class KnownNode(val node: QuilibriumNode, val operator: String)

/** The same as in the signed list of servers. */
const val OUR_OPERATOR = "Haydn"
private const val NODES_PER_CHAT = 4

/**
 * The nodes of one chat, in the order in which they are used: messages go to the first two that take them. Haydn's own
 * nodes carry one copy as long as there are any, and somebody else's the other, so that no chat depends on one operator.
 * [order] differs from chat to chat, which spreads them.
 */
fun nodesForChat(known: List<KnownNode>, order: (KnownNode) -> String): List<QuilibriumNode> {
    val (ours, others) = known.distinctBy { it.node.address }.sortedBy(order).partition { it.operator == OUR_OPERATOR }
    // Of different operators as far as there are.
    val spread = (others.distinctBy { it.operator } + others).distinct()
    return (ours.take(1) + spread.take(NODES_PER_CHAT - 2) + ours.drop(1) + spread.drop(NODES_PER_CHAT - 2)).take(NODES_PER_CHAT).map { it.node }
}

/** How one chat goes over Quilibrium. Everything is hex. */
@Serializable
data class QuilibriumRoute(
    val revision: Long,
    /** What every delivery server of this chat gets too: who can write in it. */
    val config: String,
    /** Only the two phones know it. The inboxes and their keys come from it. */
    val secret: String,
    val nodes: List<QuilibriumNode>,
    /** How many of the nodes get each message. */
    val copies: Int,
) {
    val isValid: Boolean
        get() = revision > 0 && config.length in 2..MAX_CONFIG && config.length % 2 == 0 && config.all(::isHex) &&
            secret.length == 64 && secret.all(::isHex) && nodes.size in 1..MAX_NODES && copies in 1..nodes.size &&
            nodes.all { it.address.length in 3..300 && it.id.length in 10..100 } && nodes.distinctBy { it.address }.size == nodes.size

    private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f'

    private companion object {
        const val MAX_CONFIG = 16 * 1024
        const val MAX_NODES = 8
    }
}

/** What one phone tells the other. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class QuilibriumWord(
    /** Whether its user wants this. */
    val on: Boolean,
    /** The revision of the route that it can use, or 0. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val has: Long = 0,
    /** Only from the chat's owner. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val route: QuilibriumRoute? = null,
    /** The secret of the letterbox where this account leaves changes of its devices for the other one, see `AccountNews.kt`. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val news: String = "",
)

/** What both phones of a chat said so far. */
@Serializable
data class QuilibriumUse(
    val route: QuilibriumRoute? = null,
    val said: Boolean = false,
    /** The revision that this phone said it can use. */
    val saidHas: Long = 0,
    val otherSaid: Boolean = false,
    val otherHas: Long = 0,
    /** Since when one of them no longer wants it. */
    val stoppedAtMs: Long = 0,
    /** This phone could use a route once, maybe another one than now. */
    val everRead: Boolean = false,
    /** From the other phone, see [QuilibriumWord.news]. */
    val news: String = "",
    /** This phone told the other one its own. */
    val saidNews: Boolean = false,
    /** Since when this chat was set up over nodes. Its servers don't have what was sent then, but this phone does. */
    val fromStartMs: Long = 0,
) {
    private val bothWant get() = said && otherSaid

    /** This phone's messages go over Quilibrium. */
    fun sends(isOwner: Boolean): Boolean =
        bothWant && route != null && saidHas == route.revision && (!isOwner || otherHas == route.revision)

    /**
     * The other phone's may. After it stopped, some can still be under way for as long as nodes keep them. While the chat
     * moves to another route, this phone goes on with the one before.
     */
    fun reads(nowMs: Long): Boolean =
        route != null && (everRead || saidHas > 0) && (stoppedAtMs == 0L || nowMs - stoppedAtMs < READ_ON_MS)

    /** Whether the owner has to choose a route before it says anything: the first, or one over other nodes than before. */
    fun needsRoute(isOwner: Boolean, wants: Boolean, known: List<KnownNode>): Boolean {
        if (!isOwner || !wants || !otherSaid) return false
        val current = route ?: return true
        val ours = known.filter { it.operator == OUR_OPERATOR }.map { it.node }
        return current.nodes.count { node -> known.any { it.node == node } } < current.copies ||
            (ours.isNotEmpty() && current.nodes.first() !in ours)
    }

    /** What this phone still has to tell the other one. It only uses nodes that it [knows] itself. */
    fun nextWord(isOwner: Boolean, wants: Boolean, knows: (QuilibriumNode) -> Boolean): QuilibriumWord? {
        if (!wants) return if (said) QuilibriumWord(on = false) else null
        val has = route?.takeIf { isOwner || it.revision == saidHas || it.nodes.all(knows) }?.revision ?: 0L
        if (said && has == saidHas && saidNews) return null
        return QuilibriumWord(on = true, has = has, route = route.takeIf { isOwner && has != saidHas })
    }

    fun afterSaying(word: QuilibriumWord, nowMs: Long): QuilibriumUse =
        copy(said = word.on, saidNews = saidNews || word.on, saidHas = if (word.on) word.has else saidHas, everRead = everRead || saidHas > 0 || word.has > 0).stopped(nowMs)

    fun afterHearing(word: QuilibriumWord, isOwner: Boolean, nowMs: Long): QuilibriumUse {
        val newer = word.route?.takeIf { !isOwner && it.isValid && it.revision > (route?.revision ?: 0L) }
        return copy(otherSaid = word.on, otherHas = if (isOwner) word.has else 0L, route = newer ?: route, news = word.news.ifEmpty { news }).stopped(nowMs)
    }

    private fun stopped(nowMs: Long) = copy(stoppedAtMs = if (bothWant && saidHas > 0) 0L else if (stoppedAtMs == 0L) nowMs else stoppedAtMs)

    companion object {
        /** For both phones of a chat that begins on nodes, see `QuilibriumSetup.kt`. */
        fun fromStart(route: QuilibriumRoute, nowMs: Long) =
            QuilibriumUse(route, said = true, saidHas = route.revision, otherSaid = true, otherHas = route.revision, everRead = true, fromStartMs = nowMs)

        /** Nodes keep a message for 7 days. */
        private const val READ_ON_MS = 8L * 86_400_000L
    }
}
