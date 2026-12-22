package chat.haydn.shared

/**
 * Holds ICE candidates that arrive while a call is still ringing.
 *
 * The caller starts gathering as soon as the offer is sent, so its candidates normally reach the
 * other phone before anyone answers. Without them, a relay-only call has no route and never connects.
 * Bounded, because the call may never be answered. Not thread-safe: the caller holds the engine lock.
 */
internal class RingingIceBuffer<T>(
    private val maxCalls: Int = 4,
    private val maxPerCall: Int = 64,
) {
    private val calls = LinkedHashMap<String, MutableList<Pair<String, T>>>()

    fun add(callIdHex: String, peerKey: String, candidate: T) {
        val waiting = calls.getOrPut(callIdHex) { mutableListOf() }
        if (waiting.size < maxPerCall) waiting += peerKey to candidate
        while (calls.size > maxCalls) calls.remove(calls.keys.first())
    }

    /** Returns the candidates for an answered call, oldest first, and forgets every other call. */
    fun take(callIdHex: String): List<Pair<String, T>> =
        calls[callIdHex].orEmpty().toList().also { calls.clear() }

    fun clear() = calls.clear()
}
