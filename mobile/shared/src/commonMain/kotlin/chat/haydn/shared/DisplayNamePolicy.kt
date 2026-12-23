package chat.haydn.shared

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
}

internal fun HaydnAppState.withUpdatedDisplayName(newName: String): HaydnAppState {
    check(isOnboarded && storageInitState == StorageInitState.READY && !hasPendingRestore) {
        "Finish setting up your account first."
    }
    return copy(meName = DisplayNamePolicy.requireValid(newName))
}
