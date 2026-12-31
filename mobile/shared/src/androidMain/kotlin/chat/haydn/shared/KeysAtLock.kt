package chat.haydn.shared

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.coppice.client.CoppiceKeyStore

/*
 * Android opens Haydn's keys only while the phone is unlocked. But once open, they stayed in memory, also on a locked phone. Now they are
 * forgotten there, within minutes, and opened again after the next unlock. Whoever reads the memory of a locked phone after that should
 * find no key for the real account, for chats between two people, for the backup or for older messages.
 *
 * What stays in memory, because a locked phone needs it:
 * - The newest messages and whatever else is in the saved state, for example secrets of groups and Spaces. Alerts and calls use parts of it.
 * - The key of photos and files, so that one on its way arrives. Each file in a chat also has a key of its own.
 * - Accounts, while a call, a voice channel, a file or a post in a Space goes on.
 * - The accounts of Spaces that alert. Their server can ask this phone to sign in again at any time.
 * - For up to an hour after a restore, the key that opens the locked secrets of accounts, see [KeyForLateLists]. A contact list that
 *   comes late would need the 24 words again without it, and what it opens is in the saved state then anyway.
 *
 * Not on Android 12 to 14. After somebody unlocked with their face, those often don't open the keys again, see [saysKeysWait].
 */
internal class KeysAtLock(
    private val scope: CoroutineScope,
    private val isLocked: () -> Boolean,
    private val isScreenOn: () -> Boolean,
    private val forgetKeys: suspend () -> Unit,
    /** False if some are still needed. */
    private val closeAccounts: suspend () -> Boolean,
    private val pause: suspend (ms: Long) -> Unit = { delay(it) },
) {
    private var job: Job? = null

    fun screenWentOff() = synchronized(this) {
        job?.cancel()
        job = scope.launch {
            // Phones lock right away or some time later, and tell nobody.
            var wait = 500L
            while (!isLocked()) {
                if (isScreenOn()) return@launch
                pause(wait)
                wait = (wait * 2).coerceAtMost(AGAIN_MS)
            }
            attempt(forgetKeys)
            var isDone = false
            while (!isDone && isLocked()) {
                attempt { isDone = closeAccounts() }
                if (!isDone) pause(AGAIN_MS)
            }
        }
    }

    private suspend fun attempt(work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A key that is still there does no harm to anything that runs.
        }
    }

    companion object {
        const val AGAIN_MS = 60_000L
        /** Longer than a piece of a file takes on a slow connection. */
        const val UNUSED_MS = 5 * 60_000L

        fun mayForget(sdk: Int) = !keysNeedScreenLock(sdk)
    }
}

/** Call it when the screen goes off. */
fun AndroidHaydnBetaController.screenWentOff() {
    if (KeysAtLock.mayForget(Build.VERSION.SDK_INT)) keysAtLock.screenWentOff()
}

internal suspend fun AndroidHaydnBetaController.forgetKeysNow() {
    // On a locked phone, none of these stores does anything. Whoever uses one after the next unlock opens it again.
    CoppiceKeyStore.forgetKeys()
    // The chat needs its store for all it does, so it can't be in use any more either.
    serializedTx { if (stillLocked()) closeCachedEndpoint() }
}

/** Something that signs again and again, so its account has to stay open when the phone locks. */
internal inline fun <T> AndroidHaydnBetaController.needingAccounts(work: () -> T): T {
    needAccounts.incrementAndGet()
    try {
        return work()
    } finally {
        needAccounts.decrementAndGet()
    }
}

/** Says whether all are closed. */
internal fun AndroidHaydnBetaController.closeUnusedAccounts(): Boolean {
    val isBusy = activeCall.value.phase !in setOf(CallPhase.IDLE, CallPhase.ENDED) || endingCalls.value > 0 || activeSpaceVoice.value != null || largeFileWork.isMoving() ||
        needAccounts.get() > 0 || spaceHubUpkeep.sending.values.any { it.isBusy }
    if (isBusy) return false
    return sdkRoom.closeUnused(KeysAtLock.UNUSED_MS, except = accountsThatAlert(bundle))
}

/** Asking a server for news normally takes no key, but after a restart it can want a new sign-in. */
internal fun accountsThatAlert(bundle: PersistedBetaBundle): Set<String> = bundle.appState.watchedSpaces().values.flatten()
    .mapNotNullTo(HashSet()) { bundle.spaceAccounts[it.id]?.keys?.namespace }
