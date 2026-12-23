package chat.haydn.shared

/** Shown for somebody whose name isn't known yet. Apps also send it to servers in place of the user's name. */
const val NEW_CONTACT = "New contact"

/** The relay limits display names by UTF-8 bytes, not characters. */
object DisplayNamePolicy {
    fun fits(value: String): Boolean = value.encodeToByteArray().size <= 64

    /** Line breaks and marks that turn the reading direction around. */
    fun isInvisibleControl(c: Char): Boolean =
        c.isISOControl() || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\u200E' || c == '\u200F'

    fun requireValid(raw: String): String {
        val name = raw.filterNot(::isInvisibleControl).trim()
        require(name.isNotEmpty()) { "Enter a display name" }
        require(fits(name)) { "Enter a shorter display name" }
        return name
    }

    /** [name], with a number if it would look like one of [taken]. */
    fun distinctFrom(name: String, taken: Collection<String>): String {
        val used = taken.map(::look).toSet()
        return generateSequence(1) { it + 1 }.map { if (it == 1) name else "$name ($it)" }.first { look(it) !in used }
    }

    private fun look(name: String): String {
        val lower = name.lowercase()
        return lower.filter(Char::isLetterOrDigit).ifEmpty { lower.trim() }
    }

    /** One name for each account, in the same order. */
    fun distinct(names: List<String>): List<String> =
        names.fold(emptyList()) { before, name -> before + distinctFrom(name, before) }
}

internal fun HaydnAppState.withUpdatedDisplayName(newName: String): HaydnAppState {
    check(isOnboarded && storageInitState == StorageInitState.READY && !hasPendingRestore) {
        "Finish setting up your account first."
    }
    return copy(meName = DisplayNamePolicy.requireValid(newName))
}
