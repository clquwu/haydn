package chat.haydn.shared

/**
 * Who this phone is connected to in a group call.
 *
 * Every two people in the call have their own connection. The caller offers one to each member. Whoever
 * answers then offers one to the other members, and those already in the call answer it.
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

    fun startCall(callIdHex: String, members: Collection<String>) {
        begin(callIdHex)
        ringing += members
    }

    /** This phone answered [caller]. Returns the offers from members who joined earlier, to answer now. */
    fun answerCall(callIdHex: String, caller: String): Map<String, Offer> {
        begin(callIdHex)
        joined += caller
        return early[callIdHex].orEmpty().minus(caller).also { early.clear() }
    }

    fun isIn(callIdHex: String): Boolean = callIdHex.isNotEmpty() && callIdHex == this.callIdHex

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

    fun endCall() = begin("")

    private fun begin(callIdHex: String) {
        this.callIdHex = callIdHex
        ringing.clear()
        joined.clear()
        offered.clear()
        toAnswer.clear()
    }
}
