package chat.haydn.shared

/**
 * Exact-match optional public handle validation (`plan-stepup-codex.md` §2).
 * Matches `services/haydn-relay` `normalize_exact_handle` byte-for-byte.
 * Zero prefix suggestions, zero fuzzy search, zero contact upload.
 */
object HandlePolicy {
    const val FORMAT_ERROR = "Use 3–32 characters from a–z, 0–9, dots and underscores. Don’t put dots together or at either end."

    const val CANNOT_SEAL = "This person’s app can’t receive private requests yet. Ask them to update Haydn, or send them an invite link."

    fun isValidOptional(raw: String): Boolean = raw.isBlank() || normalizeExact(raw) != null

    /** A restore must never publish a username left in the new-account form. */
    fun onboardingUsername(raw: String?, restoring: Boolean): String? {
        if (restoring || raw.isNullOrBlank()) return null
        return requireNotNull(normalizeExact(raw)) { FORMAT_ERROR }
    }

    fun normalizeExact(raw: String): String? {
        val cleaned = raw.trim().removePrefix("@").lowercase()
        if (cleaned.length !in 3..32) return null
        if (cleaned.startsWith('.') || cleaned.endsWith('.') || ".." in cleaned) return null
        if (!cleaned.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' }) return null
        return cleaned
    }

    /** `@name` on one's own servers, or `@name@server` on another one. */
    fun parseAddress(raw: String): HandleAddress? {
        val text = raw.trim().removePrefix("@")
        if ('@' !in text) return normalizeExact(text)?.let { HandleAddress(it, null) }
        val host = text.substringAfter('@').lowercase()
        if (host.length > 253 || !HOST.matches(host)) return null
        return normalizeExact(text.substringBefore('@'))?.let { HandleAddress(it, host) }
    }

    /** What people on other servers type. Null when [parseAddress] wouldn't take it, for example with an IPv6 address. */
    fun addressOn(handle: String, origin: String): HandleAddress? = parseAddress("$handle@${origin.substringAfter("://")}")

    private val HOST = Regex("""[a-z0-9-]+(\.[a-z0-9-]+)+(:\d{1,5})?""")
}

data class HandleAddress(val handle: String, val host: String?) {
    override fun toString() = if (host == null) handle else "$handle@$host"
}
