package chat.haydn.shared

/**
 * Who this phone is connected to in a group call.
 *
 * Every two people in the call have their own connection. Whoever answers says so to everybody, and those who are in the
 * call then offer them one.
 * Not thread-safe: only used while the controller holds its lock.
 */
internal class GroupCallPeers(private val maxCalls: Int = 4) {
    data class Offer(val sdp: String, val relayOnly: Boolean)

    private var callIdHex = ""
    private val ringing = mutableSetOf<String>()
    private val joined = mutableSetOf<String>()
    private val offered = mutableSetOf<String>()

    /** The offers that this phone answers, until their senders leave. Connecting takes a while. */
    private val toAnswer = mutableMapOf<String, Offer>()

    /** Offers from members who joined before this phone answered. */
    private val early = LinkedHashMap<String, MutableMap<String, Offer>>()

    /** When this phone answered. Those who are there need a moment to offer it a connection. */
    private var cameAtMs = 0L

    fun startCall(callIdHex: String, members: Collection<String>) {
        begin(callIdHex)
        ringing += members
    }

    /** This phone answered. Returns the offers that came before, to answer now. The others still have to offer theirs. */
    fun answerCall(callIdHex: String): Map<String, Offer> {
        begin(callIdHex)
        return early[callIdHex].orEmpty().toMap().also { early.clear() }
    }

    fun isIn(callIdHex: String): Boolean = callIdHex.isNotEmpty() && callIdHex == this.callIdHex

    /** Whether this phone is connected to [account], or tries to be. */
    fun knows(account: String): Boolean = account in joined || account in offered || account in ringing

    fun needsOffer(account: String): Boolean = account !in joined && account !in offered

    fun offered(account: String) {
        offered += account
    }

    /** Returns true when the caller's own connection offer to [account] was answered, false when it is no longer wanted. */
    fun answered(callIdHex: String, account: String): Boolean {
        if (!isIn(callIdHex) || (account !in ringing && account !in offered)) return false
        ringing -= account
        offered -= account
        joined += account
        return true
    }

    /**
     * A member who joined offers a connection. Returns true if this phone should answer it now.
     * When two members offer to each other at once, the offer from the lower account ID counts.
     */
    fun onOffer(callIdHex: String, me: String, from: String, offer: Offer): Boolean {
        if (!isIn(callIdHex)) {
            early.getOrPut(callIdHex) { mutableMapOf() }[from] = offer
            while (early.size > maxCalls) early.remove(early.keys.first())
            return false
        }
        if (from in offered && me < from) return false
        offered -= from
        ringing -= from
        joined += from
        toAnswer[from] = offer
        return true
    }

    /** False once [from] left or offered again. */
    fun stillWants(callIdHex: String, from: String, offer: Offer): Boolean = isIn(callIdHex) && toAnswer[from] === offer

    /** Those in this call who are no longer among [members] of the group. */
    fun strangers(members: Collection<String>): Set<String> = ringing + joined + offered + toAnswer.keys - members.toSet()

    fun left(callIdHex: String, account: String) {
        early[callIdHex]?.remove(account)
        if (!isIn(callIdHex)) return
        ringing -= account
        offered -= account
        joined -= account
        toAnswer -= account
    }

    /** True once there is nobody to talk to: everyone who joined left again, or everyone called declined. */
    fun isEmpty(): Boolean = joined.isEmpty() && ringing.isEmpty()

    fun hasJoined(): Boolean = joined.isNotEmpty()

    fun came(nowMs: Long) {
        cameAtMs = nowMs
    }

    /** Whether [account] was offered a connection, and hasn't answered yet. */
    fun waitsFor(callIdHex: String, account: String): Boolean = isIn(callIdHex) && account in offered

    /** How long the call still has to wait for somebody who is in it, but not connected yet. Null once nobody is. */
    fun waitsMs(nowMs: Long): Long? = when {
        joined.isNotEmpty() || offered.isNotEmpty() -> Long.MAX_VALUE
        cameAtMs != 0L && nowMs - cameAtMs in 0 until SETTLE_MS -> SETTLE_MS - (nowMs - cameAtMs)
        else -> null
    }

    /** Every two have a connection of their own, so each one more costs every phone in the call. */
    fun hasRoom(): Boolean = joined.size + offered.size < MOST_IN_CALL - 1

    companion object {
        const val MOST_IN_CALL = 8
        private const val SETTLE_MS = 8_000L
    }

    fun endCall() = begin("")

    private fun begin(callIdHex: String) {
        this.callIdHex = callIdHex
        ringing.clear()
        joined.clear()
        offered.clear()
        toAnswer.clear()
        cameAtMs = 0L
    }
}
