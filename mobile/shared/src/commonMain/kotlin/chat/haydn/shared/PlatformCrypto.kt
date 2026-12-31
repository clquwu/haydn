package chat.haydn.shared

/**
 * Minimal platform-backed standard cryptographic primitives needed by `commonMain`
 * for BIP39 seed derivation, safety-code digests, and client-side attachment AEAD.
 * (All post-quantum messaging cryptography runs inside `coppice-client`.)
 */
expect object PlatformCrypto {
    fun sha256(data: ByteArray): ByteArray
    fun pbkdf2HmacSha512(password: String, salt: String, iterations: Int, keyLengthBytes: Int): ByteArray
    fun randomBytes(count: Int): ByteArray
    fun aes256GcmEncrypt(key32: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray
    fun aes256GcmDecrypt(key32: ByteArray, nonceAndCiphertext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray
    fun normalizeNfkd(input: String): String
    fun nowEpochMillis(): Long

    /** For signing and for [agree], on the curve P-256. */
    fun newSigningKey(): SigningKey
    fun sign(privateKey: ByteArray, data: ByteArray): ByteArray
    /** False also for anything that isn't a key or a signature. */
    fun verifies(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean
    /** The secret that two keys share: one's private with the other's public. Throws if [publicKey] isn't one. */
    fun agree(privateKey: ByteArray, publicKey: ByteArray): ByteArray
}

class SigningKey(val privateKey: ByteArray, val publicKey: ByteArray)

/** Truncate a UTF-8 string strictly within [maxBytes] without splitting multi-byte codepoints (Audit L-01). */
fun String.truncateUtf8Bytes(maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    val encoded = encodeToByteArray()
    if (encoded.size <= maxBytes) return this
    var end = maxBytes
    while (end > 0 && (encoded[end].toInt() and 0xC0) == 0x80) {
        end--
    }
    return encoded.copyOfRange(0, end).decodeToString()
}

private const val HEX_DIGITS = "0123456789abcdef"

fun ByteArray.toHexLower(): String {
    val out = CharArray(size * 2)
    forEachIndexed { i, byte ->
        out[i * 2] = HEX_DIGITS[(byte.toInt() shr 4) and 0xf]
        out[i * 2 + 1] = HEX_DIGITS[byte.toInt() and 0xf]
    }
    return out.concatToString()
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Hex string must have even length" }
    return ByteArray(length / 2) { i -> ((hexDigit(this[i * 2]) shl 4) or hexDigit(this[i * 2 + 1])).toByte() }
}

private fun hexDigit(char: Char): Int = when (char) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> throw NumberFormatException("Not a hex digit")
}
