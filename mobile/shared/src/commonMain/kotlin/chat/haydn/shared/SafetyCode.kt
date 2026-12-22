package chat.haydn.shared

/**
 * Symmetric pairwise safety-code derivation over both pinned account root IDs.
 * Produces 5 space-separated 5-digit groups (25 digits, ~83 bits display fingerprint)
 * identical on both peers' phones for in-person QR, visual comparison, or spoken TTS.
 */
object SafetyCode {
    private const val DOMAIN = "chat.haydn.safety-code.v1"

    fun compute(accountAHex: String, accountBHex: String): String {
        val sorted = listOf(accountAHex.lowercase(), accountBHex.lowercase()).sorted()
        val transcript = "$DOMAIN|${HaydnConstants.IDENTITY_NAMESPACE}|${sorted[0]}|${sorted[1]}"
        val hash = PlatformCrypto.sha256(transcript.encodeToByteArray())
        val groups = (0 until 5).map { idx ->
            val offset = idx * 4
            val v = ((hash[offset].toInt() and 0xff) shl 24) or
                ((hash[offset + 1].toInt() and 0xff) shl 16) or
                ((hash[offset + 2].toInt() and 0xff) shl 8) or
                (hash[offset + 3].toInt() and 0xff)
            val num = (v.toLong() and 0xffffffffL) % 100_000L
            num.toString().padStart(5, '0')
        }
        return groups.joinToString(" ")
    }
}
