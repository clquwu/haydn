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

/**
 * Someone else already has the username that was asked for, or may still come back to it. The servers in [mayHaveIt] were
 * asked before the one that refused, so they may have given it to this account.
 */
class UsernameTakenException(val mayHaveIt: List<String> = emptyList()) : Exception("This username is taken")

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
    /** Servers never get this name. */
    val onboardingDisplayName: String,
    /** The username this one replaces. It comes back if no server gives out the new one. */
    val insteadOf: String? = null,
    /** Set for a username that a server lost, and that this phone puts back. Not more than once a day on each server. */
    val notBeforeMs: Long = 0L,
) {
    internal val isPutBack: Boolean get() = notBeforeMs > 0

    /** More than a day means that the clock was wrong. */
    internal fun isTime(nowMs: Long): Boolean = notBeforeMs - nowMs !in 1..PUT_BACK_EVERY_MS

    internal enum class Outcome { CONFIRMED, WAITING, ABSENT, TAKEN }

    internal companion object {
        const val PUT_BACK_EVERY_MS = 24 * 3_600_000L
    }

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
        if (!canRetry) return Outcome.WAITING

        // A different username set by another device must not be overwritten on reconnect.
        val own = lookupOwn()
        if (own != null) {
            check(own.accountId == accountId)
            return if (own.handle == handle) Outcome.CONFIRMED else Outcome.ABSENT
        }
        return try {
            register(onboardingDisplayName)
            Outcome.CONFIRMED
        } catch (_: UsernameTakenException) {
            // A server keeps the names of people who were away for long, and only says so when somebody wants one.
            Outcome.TAKEN
        }
    }
}
