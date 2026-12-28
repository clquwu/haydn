package chat.haydn.shared

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The small computation that a server wants for a new account, so nobody makes a million of them.
 *
 * It looks for a number that gives, together with the account, a hash with a few zero bits in
 * front. The hash is scrypt (RFC 7914) with 8 MB of memory. `work.rs` on the server checks it.
 */
internal object AccountWork {
    /** A server that asks for more is refused, so none can drain the battery. */
    const val MOST_BITS = 10
    /** How often a server can ask for more, because others made accounts meanwhile. */
    const val MOST_ROUNDS = 3
    private const val N = 8192
    private const val R = 8

    /** Returns 16 hex digits, or null when the server asks for too much. */
    suspend fun compute(accountIdHex: String, bits: Int): String? {
        if (bits !in 0..MOST_BITS) return null
        val password = "haydn-account-work-v1".encodeToByteArray() + accountIdHex.hexToByteArray()
        val next = AtomicLong()
        val found = AtomicReference<String?>()
        withContext(Dispatchers.Default) {
            // One core stays free for the screen.
            repeat((Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 3)) {
                launch {
                    val scrypt = Scrypt(N, R)
                    while (found.get() == null) {
                        ensureActive()
                        val number = next.getAndIncrement().toHexString()
                        if (zeroBits(scrypt.hash(password, number.hexToByteArray(), 8)) >= bits) found.compareAndSet(null, number)
                    }
                }
            }
        }
        return found.get()
    }

    private fun zeroBits(hash: ByteArray): Int = hash.toHexString().hexToLong().countLeadingZeroBits()
}

/** This network made so many new accounts that the server takes no more from it for some hours. */
internal class NewAccountsLaterException : java.io.IOException(HaydnErrorCopy.MANY_NEW_ACCOUNTS)

/** Is this why a server answered 429? It can also be about too many requests. */
internal fun manyNewAccounts(answer: ByteArray): Boolean = numberIn(answer, "new_accounts_in_seconds") != null

/** How many bits a server that answered 428 wants. */
internal fun workAsked(answer: ByteArray): Int? = numberIn(answer, "work")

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
