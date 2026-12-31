package chat.haydn.shared

import kotlin.random.Random

/**
 * How many seconds a server may hold a question until there is news. Different each time, so that a server in between
 * can't tell from the time alone whether there was any.
 */
class HoldTimes(private val random: Random = Random.Default) {
    private var longest = MOST_SECONDS
    private var network = 0
    private var lasted = 0
    /** So many have to last before longer ones are tried again. Twice as many after each that didn't. */
    private var needed = 10

    /** [network] is another number after each change of the connection. */
    fun next(network: Int): Int = silence(network).let { random.nextInt(it / 4, it + 1) }

    /** How many seconds a connection on this [network] can probably be silent. */
    fun silence(network: Int): Int {
        if (network != this.network) {
            longest = MOST_SECONDS
            lasted = 0
            needed = 10
        }
        this.network = network
        return longest
    }

    /** No answer came. Some networks forget a connection that is silent for [seconds]. */
    fun brokeOff(seconds: Int) {
        longest = (minOf(longest, seconds) / 2).coerceAtLeast(LEAST_SECONDS)
        lasted = 0
        needed = (needed * 2).coerceAtMost(320)
    }

    /** An answer came after the whole time. */
    fun lasted() {
        if (longest == MOST_SECONDS || ++lasted < needed) return
        longest = (longest * 2).coerceAtMost(MOST_SECONDS)
        lasted = 0
    }

    companion object {
        /** What a server allows. */
        const val MOST_SECONDS = 120
        private const val LEAST_SECONDS = 20
    }
}
