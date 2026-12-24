package chat.haydn.shared

import kotlinx.serialization.Serializable

internal fun onboardingPublications(
    handle: String?,
    displayName: String,
    origins: List<String>,
): List<PendingHandlePublication> {
    if (handle == null) return emptyList()
    val now = PlatformCrypto.nowEpochMillis()
    return origins.map { PendingHandlePublication(handle, it, now, onboardingDisplayName = displayName) }
}

/** Someone else already has the username that was asked for. */
class UsernameTakenException : Exception("This username is taken")

/**
 * Asks every relay who has a username, before anything is given up for it. Fails when no relay answers, so a
 * change that cannot work never costs someone the username they have.
 */
internal suspend fun requireUsernameFree(
    accountId: String,
    origins: List<String>,
    lookup: suspend (origin: String) -> ExactHandleLookup?,
) {
    val answers = origins.map { origin -> runCatching { lookup(origin) } }
    if (answers.any { it.getOrNull()?.accountId.let { owner -> owner != null && owner != accountId } }) {
        throw UsernameTakenException()
    }
    if (answers.none { it.isSuccess }) throw (answers.firstOrNull()?.exceptionOrNull() ?: IllegalStateException("No relay"))
}

/** Persisted before PUT. Older entries only authorize checking the result of a previous attempt. */
@Serializable
data class PendingHandlePublication(
    val handle: String,
    val originOperatorUrl: String,
    val requestedAtMs: Long = 0L,
    /** Set if the user chose this username for the server, at signup or later. Only then it is sent again. Servers never get this name. */
    val onboardingDisplayName: String? = null,
) {
    internal enum class Outcome { CONFIRMED, WAITING, ABSENT, TAKEN }

    /** A failed lookup or PUT throws, leaving the durable entry in place for the next sync. */
    internal suspend fun reconcile(
        accountId: String,
        canRetry: Boolean,
        lookup: suspend () -> ExactHandleLookup?,
        lookupOwn: suspend () -> ExactHandleLookup?,
        register: suspend (displayName: String) -> Unit,
    ): Outcome {
        val found = lookup()
        if (found != null) {
            check(found.handle == handle)
            return if (found.accountId == accountId) Outcome.CONFIRMED else Outcome.TAKEN
        }
        val name = onboardingDisplayName ?: return Outcome.ABSENT
        if (!canRetry) return Outcome.WAITING

        // A different username set by another device must not be overwritten on reconnect.
        val own = lookupOwn()
        if (own != null) {
            check(own.accountId == accountId)
            return if (own.handle == handle) Outcome.CONFIRMED else Outcome.ABSENT
        }
        register(name)
        return Outcome.CONFIRMED
    }
}
