package chat.haydn.app

import android.app.KeyguardManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chat.haydn.shared.CALL_NOT_ANSWERED
import chat.haydn.shared.CallPhase
import chat.haydn.shared.StorageInitState
import chat.haydn.shared.tendAccountInBackground
import java.util.concurrent.TimeUnit

/**
 * Periodic Android WorkManager catch-up worker (`plan-stepup-codex.md` §4.4).
 * Posts ONLY a generic lock-screen notification (`VISIBILITY_PRIVATE`, zero sender,
 * zero message body, zero avatar, zero inline reply while locked).
 */
class HaydnSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // The open app checks all the time.
        if (HaydnConnectionService.appInFront.value) return Result.success()
        // The keys stay closed while the phone is locked. The next turn comes soon enough, and trying again would only make it later.
        if (applicationContext.getSystemService(KeyguardManager::class.java).isDeviceLocked) return Result.success()
        return try {
            // Audit H-08: share process-scoped single-writer controller with Activity!
            val controller = HaydnAppControllerHolder.get(applicationContext)
            if (controller.state.value.storageInitState != StorageInitState.READY) {
                controller.initialize()
            }
            if (controller.state.value.storageInitState == StorageInitState.WAITS_FOR_UNLOCK) return Result.success()
            // Audit R5-M13: if protected storage failed to unlock/initialize, retry later instead of reporting success!
            if (controller.state.value.storageInitState == StorageInitState.LOCKED_OR_CORRUPTED) {
                return againSoon()
            }
            if (!controller.state.value.isOnboarded) return Result.success()
            val syncRes = controller.syncNow()
            val call = controller.activeCall.value
            val rings = (controller.state.value.stayConnected || call.phase.ongoing) && HaydnConnectionService.start(applicationContext)
            // Only the service rings, and ends the call when nobody answers.
            if (!rings && call.phase == CallPhase.INCOMING_RINGING && !HaydnConnectionService.appInFront.value) {
                controller.endActiveCall(CALL_NOT_ANSWERED, call.callIdHex)
            }
            HaydnAlerts.postUnread(applicationContext, controller)
            if (!rings) {
                controller.tendAccountInBackground()
                HaydnAlerts.postUnread(applicationContext, controller)
            }
            // Audit R4 §2: retry background sync if partial/full sync failed!
            if (syncRes.isFailure || controller.state.value.lastError != null) {
                againSoon()
            } else {
                Result.success()
            }
        } catch (_: Throwable) {
            againSoon()
        }
    }

    /**
     * Android waits twice as long after each try, for up to five hours, and not for the regular 15 minutes. So a server that
     * stays down must not count as a failure for ever, or news from the others would come just as rarely.
     */
    private fun againSoon(): Result = if (runAttemptCount < 3) Result.retry() else Result.success()

    companion object {
        private const val WORK_NAME = "haydn_periodic_catchup"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<HaydnSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
