package chat.haydn.shared

/**
 * The code that two people compare to know that nobody sits between them. Both phones show the same one.
 *
 * Each account has a half of its own: 30 digits from its number alone. Somebody in between would have to find an account
 * whose half is the same as the real one. With one hash over both accounts, any pair that matches would do, and that is
 * found with far fewer tries.
 */
object SafetyCode {
    private const val DOMAIN = "chat.haydn.safety-code.v2"
    private const val GROUPS = 6
    private const val BYTES_PER_GROUP = 5

    fun compute(accountAHex: String, accountBHex: String): String =
        listOf(half(accountAHex), half(accountBHex)).sorted().joinToString(" ")

    internal fun half(accountHex: String): String {
        val hash = PlatformCrypto.sha256("$DOMAIN|${HaydnConstants.IDENTITY_NAMESPACE}|${accountHex.lowercase()}".encodeToByteArray())
        return (0 until GROUPS).joinToString(" ") { group ->
            val number = (0 until BYTES_PER_GROUP).fold(0L) { sum, i -> (sum shl 8) or (hash[group * BYTES_PER_GROUP + i].toLong() and 0xff) }
            (number % 100_000L).toString().padStart(5, '0')
        }
    }
}

/** Null where there is nobody to compare it with. */
fun BetaConversation.securityCode(meAccountIdHex: String): String? =
    if (isGroup || isReadOnlyArchive || !isLocalCoppiceBacked || peerAccountIdHex.length != 64) null
    else SafetyCode.compute(meAccountIdHex, peerAccountIdHex)
