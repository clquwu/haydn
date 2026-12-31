package chat.haydn.shared

import kotlin.random.Random

/** How good two servers are together, the best first: for one chat, or when one passes requests on to the other. */
enum class Pairing {
    /** Different people run them, and nobody gets both the IP address and the chat. */
    BEST,

    /** At least one isn't on the signed list. Whoever entered it decides for themselves. */
    FREE,

    /** One that we know would get both, or keeps both copies. Only while nobody else can. */
    ONLY_OURS,

    /** Two operators whom we don't know. They could be the same person. Only while no known one answers. */
    BOTH_OUTSIDE,

    /** One of them passes requests on, so it shouldn't keep the chat. Only if somebody entered it and has no other. */
    KEEPS_AND_PASSES_ON,

    /** The same server, two of an operator whom we don't know, or one of those that would get both the IP address and the chat. */
    NEVER,
}

/** Where a chat should be. [canWait]: what it has now works, so this doesn't have to happen right away. */
data class ChatPlace(val first: String, val second: String, val canWait: Boolean = false)

/** What is known about servers right now. Each of the next says more than the one before. */
class ServerStates(
    /** Didn't answer the last time. */
    val isDown: (String) -> Boolean = { false },
    /** Has been for a while, so chats go on without it. */
    val isOut: (String) -> Boolean = { false },
    /** Won't come back, or may not be used any more. */
    val isGone: (String) -> Boolean = { false },
)

/**
 * The only place that decides which servers may be used together: for chats, group boxes and every request that one server
 * passes on to another. Without a [list], for example in an app that somebody built, all of them are the user's choice.
 *
 * Whoever keeps a chat never passes on requests about it: the second server of a chat gets each message a moment after the
 * first one, so by the time alone it could tell whose IP address belongs to it. Therefore each operator does only one of the
 * two for everybody, whatever its place on the list. The list says which, see [ListedServer.job]:
 * - Without a word, or with one that this app doesn't know, one of the others passes on, and ours are `both`.
 * - `both` for one of the others: it passes on until somebody does only that, and keeps chats from then on.
 * - `both` for ours: they keep, and pass on while nobody else can. With `keeps` they don't do that either.
 * - Two servers of one operator with different jobs count as if nothing was said.
 */
class ServerChoice(private val list: ServerList?, private val delays: ServerDelays = ServerDelays()) {
    private val byAddress = list?.servers.orEmpty().associateBy { it.address }
    private val knownOperators = list?.servers.orEmpty().filter { it.known }.mapTo(HashSet()) { nameOf(it.operator) }

    private enum class Job { KEEPS, PASSES_ON, BOTH }

    private val jobs: Map<String, Job> = list?.servers.orEmpty().groupBy { nameOf(it.operator) }.mapValues { (operator, servers) ->
        when (servers.map { it.job }.distinct().singleOrNull()) {
            "keeps" -> Job.KEEPS
            "passes_on" -> Job.PASSES_ON
            "both" -> Job.BOTH
            else -> if (operator in knownOperators) Job.BOTH else Job.PASSES_ON
        }
    }

    /** The operators that keep nothing. Somebody has to keep the chats, so never all of them. */
    private val passOn: Set<String> = jobs.filterValues { it == Job.PASSES_ON }.keys
        .ifEmpty { jobs.filter { (operator, job) -> job == Job.BOTH && operator !in knownOperators }.keys }
        .takeIf { it.size < jobs.size }.orEmpty()

    private fun neverPassesOn(server: String) = passOn.isNotEmpty() && jobs[operatorOf(server)] == Job.KEEPS

    private fun nameOf(operator: String) = operator.trim().lowercase()
    private fun find(server: String) = byAddress[OhttpRoutingPolicy.normalizeOrigin(server)]

    /** A server without a listed operator counts as one of its own. */
    fun operatorOf(server: String): String = find(server)?.let { nameOf(it.operator) } ?: OhttpRoutingPolicy.normalizeOrigin(server)

    fun isListed(server: String): Boolean = find(server) != null

    fun isKnown(server: String): Boolean = isListed(server) && operatorOf(server) in knownOperators

    /** A server on the list that passes requests on, and that nothing is kept on. */
    fun onlyPassesOn(server: String): Boolean = isListed(server) && operatorOf(server) in passOn

    /** All of those. */
    val passers: List<String> = list?.servers.orEmpty().filter { nameOf(it.operator) in passOn }.map { it.address }

    /** For the two servers of a chat. */
    fun keeping(one: String, other: String): Pairing = when {
        OhttpRoutingPolicy.normalizeOrigin(one) == OhttpRoutingPolicy.normalizeOrigin(other) -> Pairing.NEVER
        !isListed(one) || !isListed(other) -> Pairing.FREE
        operatorOf(one) == operatorOf(other) && !isKnown(one) -> Pairing.NEVER
        onlyPassesOn(one) || onlyPassesOn(other) -> Pairing.KEEPS_AND_PASSES_ON
        operatorOf(one) == operatorOf(other) -> Pairing.ONLY_OURS
        else -> if (isKnown(one) || isKnown(other)) Pairing.BEST else Pairing.BOTH_OUTSIDE
    }

    /** When [forwarder] passes a request on to [target]. It sees the IP address, and [target] what the request is about. */
    fun passing(forwarder: String, target: String): Pairing = when {
        OhttpRoutingPolicy.normalizeOrigin(forwarder) == OhttpRoutingPolicy.normalizeOrigin(target) -> Pairing.NEVER
        !isListed(forwarder) || !isListed(target) -> Pairing.FREE
        operatorOf(forwarder) == operatorOf(target) -> if (isKnown(target) && !neverPassesOn(forwarder)) Pairing.ONLY_OURS else Pairing.NEVER
        // Nothing should be there, but a call or a chat that hasn't moved yet can be.
        onlyPassesOn(target) -> if (isKnown(forwarder) || isKnown(target)) Pairing.BEST else Pairing.BOTH_OUTSIDE
        onlyPassesOn(forwarder) -> Pairing.BEST
        // It keeps the chats that are on both.
        isKnown(forwarder) && !neverPassesOn(forwarder) -> Pairing.ONLY_OURS
        else -> Pairing.NEVER
    }

    /**
     * Which of [others] may be used together with [server] for a chat, the best first. Chats are spread over equally good ones by
     * [key]. [all] are the servers that could answer, also those that have no room.
     */
    fun partners(server: String, others: List<String>, key: String, all: List<String> = others, isDown: (String) -> Boolean = { false }): List<String> {
        val noKnownAnswers = (all + server).none { isKnown(it) && !isDown(it) }
        val hasNoOther = all.none { !onlyPassesOn(it) && keeping(server, it) != Pairing.NEVER }
        return others.distinct().filter { !isDown(it) }.groupBy { keeping(server, it) }
            .filterKeys { it != Pairing.NEVER && (it != Pairing.BOTH_OUTSIDE || noKnownAnswers) && (it != Pairing.KEEPS_AND_PASSES_ON || hasNoOther) }
            .toList().sortedBy { it.first }.flatMap { (_, those) -> nearestFirst(those, key) { delays.between(server, it) } }
    }

    /** Where to begin something new, the best first: those that are down last, and only after them one that should keep nothing. */
    fun startsAt(servers: List<String>, key: String, isDown: (String) -> Boolean): List<String> = nearestFirst(servers.distinct(), key) { server ->
        val best = (servers + passers).filter { it != server }.groupBy { passing(it, server) }.minByOrNull { it.key }?.takeIf { it.key != Pairing.NEVER }
        best?.value?.mapNotNull { delays.through(it, server) }?.minOrNull()
    }.sortedWith(compareBy({ onlyPassesOn(it) }, { isDown(it) }))

    /**
     * Who passes a request on to [target], one after the other until somebody does it. [own] are the user's servers. Others on
     * the list help when they are the better choice, unless the user has servers that aren't on it: then only at the end.
     * [mayAskOthers] is asked right before that, except before our own two would do it together. [mayAskOurs] is asked before one
     * of ours that we would rather not ask, because the same people then see everything.
     * [isDown]: the last request to it failed. [rests]: the same, and it isn't time yet to try again.
     */
    fun forwarders(
        target: String, own: List<String>, mayAskOthers: () -> Boolean = { true }, mayAskOurs: () -> Boolean = { true },
        rests: ((String) -> Boolean)? = null, isDown: (String) -> Boolean,
    ): Sequence<String> = sequence {
        val mine = own.map(OhttpRoutingPolicy::normalizeOrigin).filter { it != target && OhttpRoutingPolicy.isProductionHttpsOrigin(it) }.distinct()
        val ways = mine.groupBy { passing(it, target) }
        val chosenByHand = mine.any { !isListed(it) }
        suspend fun SequenceScope<String>.askMine(kind: Pairing) = yieldAll(nearestFirst(ways[kind].orEmpty(), target) { delays.through(it, target) })
        // Nobody else learns that somebody uses a server of their own. One for each request, because without a connection it fails as well.
        suspend fun SequenceScope<String>.askOther(kind: Pairing): String? {
            if (!isListed(target) || !(kind == Pairing.BEST && !chosenByHand || mayAskOthers())) return null
            val others = byAddress.keys.filter { it !in mine && passing(it, target) == kind && OhttpRoutingPolicy.isProductionHttpsOrigin(it) && !(rests ?: isDown)(it) }
            // Another one each time among those that take about as long.
            return nearestFirst(others, "${Random.nextLong()}") { delays.through(it, target) }.firstOrNull()?.also { yield(it) }
        }
        val asked = mine.filter(::isKnown).toMutableList()
        askMine(Pairing.BEST)
        askMine(Pairing.FREE)
        val askedBest = !chosenByHand && askOther(Pairing.BEST)?.also { asked += it } != null
        var oursMay: Boolean? = null
        suspend fun SequenceScope<String>.askOurs(ask: suspend SequenceScope<String>.() -> Unit) {
            if (oursMay ?: mayAskOurs().also { oursMay = it }) ask()
        }
        if (Pairing.ONLY_OURS in ways) askOurs { askMine(Pairing.ONLY_OURS) }
        // Also one that was left out because it failed a moment ago. If ours may not, it has just answered.
        if (chosenByHand || oursMay == false && !askedBest) askOther(Pairing.BEST)?.let { asked += it }
        if (oursMay != false && byAddress.keys.any { it !in mine && passing(it, target) == Pairing.ONLY_OURS }) askOurs { askOther(Pairing.ONLY_OURS) }
        if (asked.none { isKnown(it) && !isDown(it) }) {
            askMine(Pairing.BOTH_OUTSIDE)
            askOther(Pairing.BOTH_OUTSIDE)
        }
    }

    /**
     * Where a chat on [first] and [second] should be. It changes as little as possible. New servers come from [others],
     * [all] also has those without room. [bridge] is a server that has to be left, but still tells the other person where the
     * chat went. [reachesWithout]: they can also be told without any server. Null when nobody could tell them.
     */
    fun place(
        first: String, second: String, others: List<String>, key: String, states: ServerStates, all: List<String> = others,
        bridge: String = "", reachesWithout: Boolean = false,
    ): ChatPlace? {
        // One that should keep nothing is the one to replace.
        val now = listOf(first, second).filter { it.isNotEmpty() }.sortedBy(::onlyPassesOn)
        val unchanged = ChatPlace(first, second)
        val fresh = others.filter { it !in now && !states.isOut(it) && !states.isDown(it) }
        fun partnerOf(server: String) = partners(server, fresh, key, all) { states.isDown(it) || states.isOut(it) }.firstOrNull()

        val kept = now.firstOrNull { !states.isOut(it) }
        if (kept == null) {
            if (now.none(states.isGone)) return unchanged
            val start = startsAt(fresh, key) { false }.minByOrNull { !isKnown(it) } ?: return null
            val last = listOf(first, second).firstOrNull { it.isNotEmpty() && !states.isDown(it) }
            // The new one passes this on to the old one, where the other person looks.
            if (last != null) return ChatPlace(start, last)
            return if (reachesWithout) ChatPlace(start, partnerOf(start).orEmpty()) else null
        }
        val other = now.firstOrNull { it != kept }
        if (onlyPassesOn(kept)) {
            val better = startsAt(fresh.filterNot(::onlyPassesOn), key) { false }.firstOrNull()
            // It tells the other person where the chat went.
            if (better != null) return ChatPlace(better, kept, canWait = other == null || !states.isOut(other))
        }
        val best = partnerOf(kept)
        return when {
            other == null -> ChatPlace(kept, best.orEmpty())
            other == bridge && !states.isDown(other) -> unchanged
            states.isOut(other) -> if (best != null) ChatPlace(kept, best) else if (states.isGone(other)) ChatPlace(kept, "") else unchanged
            best != null && keeping(kept, best) < keeping(kept, other) && keeping(kept, other) != Pairing.FREE -> ChatPlace(kept, best, canWait = true)
            else -> unchanged
        }
    }

    /** [stay] with others from the list that keep things, until there are [count]: first of all one that we know and one that we don't. */
    fun fillUp(stay: List<String>, count: Int): List<String> {
        val listed = list?.servers.orEmpty().map { it.address }.filterNot(::onlyPassesOn)
        val chosen = stay.toMutableList()
        while (chosen.size < count) {
            val left = listed.filter { it !in chosen }
            chosen += when {
                chosen.none(::isKnown) -> left.firstOrNull(::isKnown)
                chosen.none { isListed(it) && !isKnown(it) } -> left.firstOrNull { !isKnown(it) }
                else -> null
            } ?: left.firstOrNull { server -> chosen.none { operatorOf(it) == operatorOf(server) } } ?: left.firstOrNull() ?: break
        }
        return chosen
    }

    /** Those that take the least time first, unless there is little between them. */
    fun nearestFirst(servers: List<String>, key: String, ms: (String) -> Int?): List<String> {
        val spread = servers.sortedBy { PlatformCrypto.sha256("$key|$it".encodeToByteArray()).toHexLower() }
        val times = servers.associateWith(ms)
        val best = times.values.filterNotNull().minOrNull() ?: return spread
        val (near, far) = spread.partition { server -> times[server].let { it == null || !ServerDelays.isMuch(it, best) } }
        return near + far.sortedBy { times[it] }
    }
}

/** The servers that were on a signed list once and aren't on [list] any more, except those that the user [entered]. */
fun serversOffTheList(list: ServerList?, wereListed: Set<String>, entered: Set<String>): Set<String> =
    if (list == null) emptySet() else wereListed - list.servers.mapTo(HashSet()) { it.address } - list.unreadable - entered
