package chat.haydn.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chat.haydn.shared.StorageInitState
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
        return try {
            // Audit H-08: share process-scoped single-writer controller with Activity!
            val controller = HaydnAppControllerHolder.get(applicationContext)
            if (controller.state.value.storageInitState != StorageInitState.READY) {
                controller.initialize()
            }
            // Audit R5-M13: if protected storage failed to unlock/initialize, retry later instead of reporting success!
            if (controller.state.value.storageInitState == StorageInitState.LOCKED_OR_CORRUPTED) {
                return Result.retry()
            }
            if (!controller.state.value.isOnboarded) return Result.success()
            val syncRes = controller.syncNow()

            // Audit R8-M14 / Codex R9-M11: track durable notification eligibility by exact unread event identity
            // AND acknowledge ONLY AFTER notification permission is confirmed and `nm.notify()` succeeds!
            val unnotifiedKeys = controller.peekUnnotifiedIncomingKeys()
            if (unnotifiedKeys.isNotEmpty()) {
                val posted = showGenericAlert(applicationContext)
                if (posted) {
                    controller.acknowledgeNotifiedIncomingKeys(unnotifiedKeys)
                }
            }
            // Audit R4 §2: retry background sync if partial/full sync failed!
            if (syncRes.isFailure || controller.state.value.lastError != null) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "haydn_periodic_catchup"
        private const val CHANNEL_ID = "haydn_generic_alerts"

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

        /** Returns `true` ONLY when notification permission is granted and `nm.notify()` succeeded (Audit Codex R9-M11). */
        private fun showGenericAlert(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            if (!nm.areNotificationsEnabled()) return false
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Haydn messages",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(channel)
            // Audit Codex R10-L10: verify the specific channel was not muted/disabled by the user before acknowledging!
            val liveChannel = nm.getNotificationChannel(CHANNEL_ID)
            if (liveChannel != null && liveChannel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("Haydn")
                .setContentText("You may have new messages")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()
            nm.notify(1001, notification)
            return true
        }
    }
}
