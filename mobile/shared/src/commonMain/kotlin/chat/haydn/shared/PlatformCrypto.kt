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
}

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

fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Hex string must have even length" }
    return ByteArray(length / 2) { i ->
        substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}
