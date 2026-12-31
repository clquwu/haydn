package chat.haydn.shared

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The small computation that a server wants for a new account, so nobody makes a million of them.
 *
 * It has several small parts. For each, the phone looks for a number that gives, together with the account and the place of
 * the part, a hash with a few zero bits in front. The hash is scrypt (RFC 7914) with 8 MB of memory. `work.rs` on the server
 * checks it. One large part would take as long on average, but then some people waited five times as long as others.
 *
 * It isn't tied to a server, so somebody who makes many accounts computes once for each and can use it at all servers.
 */
internal object AccountWork {
    /** What servers ask for on an ordinary day. */
    const val USUAL_BITS = 5
    /** A server that asks for more is refused, so none can drain the battery. */
    const val MOST_BITS = 10
    /** How often a server can ask for more, because others made accounts meanwhile. */
    const val MOST_ROUNDS = 3
    private const val LEAST_ZEROS = 3
    /** The server checks each, so there are never more of them than this. */
    private const val MOST_PARTS_BITS = 4
    private const val N = 8192
    private const val R = 8

    /** Returns 8 hex digits for each part, or null when the server asks for too much. */
    suspend fun compute(accountIdHex: String, bits: Int): String? = search(accountIdHex, bits, FoundWork()) { }

    /** Goes on from [known]. [reached] hears how far it came, also if it was cut off, for example because it [mustStop]. */
    suspend fun search(accountIdHex: String, bits: Int, known: FoundWork, mustStop: () -> Boolean = { false }, reached: (FoundWork) -> Unit): String? {
        if (bits !in 0..MOST_BITS) return null
        val count = 1 shl (bits - LEAST_ZEROS).coerceIn(0, MOST_PARTS_BITS)
        val zeros = (bits - MOST_PARTS_BITS).coerceAtLeast(LEAST_ZEROS)
        known.answer(count, zeros)?.let { return it }
        val start = "haydn-account-work-v2".encodeToByteArray() + accountIdHex.hexToByteArray()
        val parts = Array(maxOf(count, known.parts.size)) { known.parts.getOrElse(it) { FoundPart() } }
        var turn = 0
        // Takes a number of the next part that isn't done, so that all cores have something to do until the end.
        fun take(): Pair<Int, Int>? = synchronized(parts) {
            repeat(count) {
                val place = turn++ % count
                val part = parts[place]
                if (part.zeros < zeros) return@synchronized (place to part.next).also { parts[place] = part.copy(next = part.next + 1) }
            }
            null
        }
        try {
            withContext(Dispatchers.Default) {
                // One core stays free for the screen.
                repeat((Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 3)) {
                    launch {
                        val scrypt = Scrypt(N, R)
                        while (true) {
                            ensureActive()
                            if (mustStop()) throw GaveWayException()
                            // Whoever took a number also finishes it, so none before `next` is left out.
                            val (place, number) = take() ?: break
                            val hash = scrypt.hash(start + place.toByte(), number.toHexString().hexToByteArray(), 8)
                            val its = hash.toHexString().hexToLong().countLeadingZeroBits()
                            synchronized(parts) { if (its >= LEAST_ZEROS && its > parts[place].zeros) parts[place] = parts[place].copy(number = number, zeros = its) }
                        }
                    }
                }
            }
        } finally {
            reached(FoundWork(parts.toList()))
        }
        return FoundWork(parts.toList()).answer(count, zeros)
    }
}

/** The best [number] so far with its [zeros], and which one to look at [next]. */
@Serializable
data class FoundPart(val number: Int = 0, val zeros: Int = 0, val next: Int = 0)

/** What was found for one account. */
@Serializable
data class FoundWork(val parts: List<FoundPart> = emptyList()) {
    val tries: Int get() = parts.sumOf { it.next }

    fun answer(count: Int, zeros: Int): String? =
        parts.take(count).takeIf { some -> some.size == count && some.all { it.zeros >= zeros } }?.joinToString("") { it.number.toHexString() }
}

/**
 * What was computed for each account, so that no other server makes this phone do it again. It stays here while the app runs,
 * because a new account is only saved once a server has it. [saved] is what was kept with the accounts, see [forAccounts].
 */
internal class AccountWorks(private val saved: () -> Map<String, FoundWork> = { emptyMap() }, private val tell: ((String) -> Unit)? = null) {
    private val found = ConcurrentHashMap<String, FoundWork>()
    private val turns = ConcurrentHashMap<String, Mutex>()

    /** Returns what the server wants, or null when it asks for too much. Goes on later where it had to stop. */
    suspend fun compute(accountIdHex: String, bits: Int, mustStop: () -> Boolean = { false }): String? = turns.computeIfAbsent(accountIdHex) { Mutex() }.withLock {
        val known = found[accountIdHex] ?: saved()[accountIdHex] ?: FoundWork()
        val began = System.nanoTime()
        var searched = false
        AccountWork.search(accountIdHex, bits, known, mustStop) {
            found[accountIdHex] = it
            searched = true
            tell?.invoke("$bits bits: ${it.tries - known.tries} tries from ${known.tries} in ${(System.nanoTime() - began) / 1_000_000} ms")
        }.also { if (it != null && !searched) tell?.invoke("$bits bits were computed before") }
    }

    /** What to save with these [accounts]. */
    fun forAccounts(accounts: Set<String>): Map<String, FoundWork> = (saved() + found).filterKeys { it in accounts }

    fun forget(accountIdHex: String) {
        found.remove(accountIdHex)
        turns.remove(accountIdHex)
    }
}

/** This network made so many new accounts that the server takes no more from it for some hours. */
internal class NewAccountsLaterException : java.io.IOException(HaydnErrorCopy.MANY_NEW_ACCOUNTS)

/** Is this why a server answered 429? It can also be about too many requests. */
internal fun manyNewAccounts(answer: ByteArray): Boolean = numberIn(answer, "new_accounts_in_seconds") != null

/** How many bits a server that answered 428 wants. */
internal fun workAsked(answer: ByteArray): Int? = numberIn(answer, "work")

internal fun devicesIn(answer: ByteArray): String? =
    runCatching { Json.parseToJsonElement(answer.decodeToString()).jsonObject["statement"]?.jsonObject?.toString() }.getOrNull()

private fun numberIn(answer: ByteArray, name: String): Int? =
    runCatching { Json.parseToJsonElement(answer.decodeToString()).jsonObject[name]?.jsonPrimitive?.int }.getOrNull()

/** Keeps its memory between hashes. For one thread. */
internal class Scrypt(private val n: Int, r: Int) {
    private val words = 32 * r
    private val table = IntArray(n * words)
    private val y = IntArray(words)
    private val last = IntArray(16)
    private val z = IntArray(16)

    fun hash(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // Java refuses an empty key. HMAC fills a short key up with zeros anyway.
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        val bytes = stretch(mac, salt, words * 4)
        val x = IntArray(words) { i -> int(bytes, i * 4) }
        for (row in 0 until n) {
            x.copyInto(table, row * words)
            mix(x)
        }
        repeat(n) {
            val row = (x[words - 16] and (n - 1)) * words
            for (i in 0 until words) x[i] = x[i] xor table[row + i]
            mix(x)
        }
        for (i in 0 until words) for (b in 0..3) bytes[i * 4 + b] = (x[i] ushr (8 * b)).toByte()
        return stretch(mac, bytes, length)
    }

    private fun int(from: ByteArray, at: Int): Int =
        (from[at].toInt() and 0xff) or ((from[at + 1].toInt() and 0xff) shl 8) or
            ((from[at + 2].toInt() and 0xff) shl 16) or (from[at + 3].toInt() shl 24)

    /** PBKDF2 with one round, which is all that scrypt uses. */
    private fun stretch(mac: Mac, salt: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        for (at in 0 until length step 32) {
            val number = at / 32 + 1
            mac.update(salt)
            mac.update(byteArrayOf((number ushr 24).toByte(), (number ushr 16).toByte(), (number ushr 8).toByte(), number.toByte()))
            mac.doFinal().copyInto(out, at, 0, minOf(32, length - at))
        }
        return out
    }

    /** scryptBlockMix. */
    private fun mix(x: IntArray) {
        val blocks = words / 16
        x.copyInto(last, 0, words - 16)
        for (block in 0 until blocks) {
            for (i in 0..15) last[i] = last[i] xor x[block * 16 + i]
            salsa()
            last.copyInto(y, (if (block % 2 == 0) block / 2 else blocks / 2 + block / 2) * 16)
        }
        y.copyInto(x)
    }

    /** Salsa20/8 on `last`. */
    private fun salsa() {
        last.copyInto(z)
        repeat(4) {
            quarter(0, 4, 8, 12)
            quarter(5, 9, 13, 1)
            quarter(10, 14, 2, 6)
            quarter(15, 3, 7, 11)
            quarter(0, 1, 2, 3)
            quarter(5, 6, 7, 4)
            quarter(10, 11, 8, 9)
            quarter(15, 12, 13, 14)
        }
        for (i in 0..15) last[i] += z[i]
    }

    private fun quarter(a: Int, b: Int, c: Int, d: Int) {
        val z = z
        z[b] = z[b] xor (z[a] + z[d]).rotateLeft(7)
        z[c] = z[c] xor (z[b] + z[a]).rotateLeft(9)
        z[d] = z[d] xor (z[c] + z[b]).rotateLeft(13)
        z[a] = z[a] xor (z[d] + z[c]).rotateLeft(18)
    }
}
