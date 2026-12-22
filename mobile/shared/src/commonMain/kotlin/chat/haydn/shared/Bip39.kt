package chat.haydn.shared

/**
 * Standard BIP39 24-word mnemonic generator, validator, and 64-byte PBKDF2-HMAC-SHA512
 * seed derivation for Haydn's separate chat account root (`chat.haydn.account.v1`).
 */
object Bip39 {
    /** Generate a cryptographically random 24-word (256-bit entropy + 8-bit checksum) mnemonic. */
    fun generate24Words(): List<String> = entropyToMnemonic(PlatformCrypto.randomBytes(32))

    /** Convert 32 bytes (256 bits) of entropy into 24 BIP39 English words. */
    fun entropyToMnemonic(entropy32: ByteArray): List<String> {
        require(entropy32.size == 32) { "24-word mnemonic requires 32 bytes of entropy" }
        val checksumByte = PlatformCrypto.sha256(entropy32)[0].toInt() and 0xff
        val bits = BooleanArray(264)
        for (byteIndex in 0 until 32) {
            val b = entropy32[byteIndex].toInt() and 0xff
            for (bit in 0 until 8) {
                bits[byteIndex * 8 + bit] = ((b ushr (7 - bit)) and 1) == 1
            }
        }
        for (bit in 0 until 8) {
            bits[256 + bit] = ((checksumByte ushr (7 - bit)) and 1) == 1
        }
        return List(24) { wordIdx ->
            var value = 0
            for (b in 0 until 11) {
                value = (value shl 1) or if (bits[wordIdx * 11 + b]) 1 else 0
            }
            Bip39Wordlist.ENGLISH[value]
        }
    }

    /** Validate a 24-word English BIP39 mnemonic (word membership + SHA-256 checksum). */
    fun validate24Words(words: List<String>): Boolean {
        if (words.size != 24) return false
        val indices = words.map { Bip39Wordlist.INDEX[it.trim().lowercase()] ?: return false }
        val bits = BooleanArray(264)
        for (wordIdx in 0 until 24) {
            val v = indices[wordIdx]
            for (b in 0 until 11) {
                bits[wordIdx * 11 + b] = ((v ushr (10 - b)) and 1) == 1
            }
        }
        val entropy = ByteArray(32)
        for (byteIndex in 0 until 32) {
            var b = 0
            for (bit in 0 until 8) {
                b = (b shl 1) or if (bits[byteIndex * 8 + bit]) 1 else 0
            }
            entropy[byteIndex] = b.toByte()
        }
        var checksum = 0
        for (bit in 0 until 8) {
            checksum = (checksum shl 1) or if (bits[256 + bit]) 1 else 0
        }
        val expected = PlatformCrypto.sha256(entropy)[0].toInt() and 0xff
        return checksum == expected
    }

    /** Derive the standard 64-byte BIP39 seed via PBKDF2-HMAC-SHA512 (2048 iterations, NFKD normalized — Audit L-01). */
    fun toSeed64(words: List<String>, passphrase: String = ""): ByteArray {
        require(validate24Words(words)) { "Invalid 24-word BIP39 recovery phrase" }
        val normalized = PlatformCrypto.normalizeNfkd(words.joinToString(" ") { it.trim().lowercase() })
        val normPass = PlatformCrypto.normalizeNfkd(passphrase)
        return PlatformCrypto.pbkdf2HmacSha512(
            password = normalized,
            salt = "mnemonic$normPass",
            iterations = 2048,
            keyLengthBytes = 64,
        )
    }
}
