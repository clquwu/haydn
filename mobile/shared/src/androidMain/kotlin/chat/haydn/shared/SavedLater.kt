package chat.haydn.shared

import java.io.File
import kotlin.random.Random
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * What the real account does about a chat waits for some hours, each time a random number of them. Otherwise both phones of a new
 * chat would do it at the same moment, and a server could guess from it whose chat it is.
 */
internal object SavedLater {
    private const val HOUR_MS = 3_600_000L
    private const val LEAST_MS = HOUR_MS
    private const val MOST_MS = 6 * HOUR_MS

    fun waitMs(random: Random = Random.Default): Long = random.nextLong(LEAST_MS, MOST_MS)

    /** Also if somebody set the clock back meanwhile. */
    fun isTime(atMs: Long, now: Long): Boolean = now >= atMs || atMs - now > MOST_MS
}

/** Most tests on phones would wait for hours. The one for this doesn't write the file. */
internal fun AndroidHaydnBetaController.laterMs(): Long =
    if (testBuild && File(appContext.filesDir, "records-soon").exists()) 0 else SavedLater.waitMs()

/**
 * A fingerprint of what the contact list saves at once: without it, a restore would look on the wrong servers, turn the
 * message backup on again or never open a request by username. Everything else waits, also Spaces.
 */
internal fun RecoveryDirectoryPayload.urgentPart(): String =
    PlatformCrypto.sha256(Json.encodeToString(relayUrls + messageBackupEnabled.toString() + usernameKeyPrivHex + usernameKeyPubHex).encodeToByteArray()).toHexLower()

/**
 * When the contact list and the message backup are saved: every 4 to 8 hours, also if nothing is new. If only something new were
 * saved, or some hours after it came, a server could compare the times with those of the chats. Within weeks it would know which
 * of a thousand phones they belong to.
 *
 * For the same reason each time is fixed long before, and doesn't depend on when somebody uses the phone. Each use only signs for
 * it, see [ShortUses]. If there was none since the last time, nothing is sent.
 */
internal object SavePace {
    private const val HOUR_MS = 3_600_000L
    private const val LEAST_MS = 4 * HOUR_MS
    const val MOST_MS = 8 * HOUR_MS
    /** After this long without one, it is done during a longer use, and a little later also in a short one. Longer than a night and the time after it. */
    const val OVERDUE_MS = 17 * HOUR_MS

    fun waitMs(random: Random = Random.Default): Long = random.nextLong(LEAST_MS, MOST_MS)

    /** The next time after [plannedAtMs] that is still to come, or that one itself. */
    fun next(plannedAtMs: Long, nowMs: Long, random: Random = Random.Default): Long {
        // None yet, the clock was wrong, or the phone was off for days.
        if (plannedAtMs - nowMs !in -7 * 24 * HOUR_MS..MOST_MS) return nowMs + waitMs(random)
        var at = plannedAtMs
        while (at <= nowMs) at += waitMs(random)
        return at
    }
}

/** Call it inside a turn. Also notes the time from which on a save can be overdue. */
internal fun AndroidHaydnBetaController.planSave(): Long {
    val nowMs = PlatformCrypto.nowEpochMillis()
    val next = SavePace.next(bundle.nextSaveAtMs, nowMs)
    val savedAtMs = bundle.savedAtMs.takeIf { it in 1..nowMs } ?: nowMs
    if (next != bundle.nextSaveAtMs || savedAtMs != bundle.savedAtMs) commitBundle(bundle.copy(nextSaveAtMs = next, savedAtMs = savedAtMs))
    return next
}

internal fun PersistedBetaBundle.isSaveOverdue(nowMs: Long): Boolean = savedAtMs > 0L && nowMs - savedAtMs !in 0 until SavePace.OVERDUE_MS
