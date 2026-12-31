package chat.haydn.app

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import chat.haydn.shared.CrashReports
import chat.haydn.shared.CrashStep
import chat.haydn.shared.CrashTrail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/** Nothing of the account is opened here, because this also runs when the phone only checks for messages. */
class HaydnApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The question and the sending have a process of their own.
        if (getProcessName() != packageName) return
        val crashes = HaydnCrashes.get(this) ?: return
        crashes.start { failed(crashes) }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                shown = activity
                CrashTrail.step(CrashStep.FRONT)
            }
            override fun onActivityStopped(activity: Activity) = CrashTrail.step(CrashStep.BACK)
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) { if (shown === activity) shown = null }
        })
        CrashReportJob.schedule(this)
    }

    private var shown: Activity? = null

    /** The app is about to end. Returns true if a question takes its place. */
    private fun failed(crashes: CrashReports): Boolean {
        CrashReportJob.schedule(this)
        if (!crashes.isInFront() || crashes.toAsk() == null) return false
        startActivity(CrashReportActivity.intent(this))
        // Or Android would start this one again, behind the question.
        shown?.finish()
        return true
    }
}

object HaydnCrashes {
    private var reports: CrashReports? = null

    /** Null in a build that names no server for them. */
    @Synchronized
    fun get(context: Context): CrashReports? {
        if (BuildConfig.CRASH_SERVER.isEmpty()) return null
        return reports ?: CrashReports(context, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE).also { reports = it }
    }
}

/** Sends a report once the phone is online, also while Haydn itself doesn't start. */
class CrashReportJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(job: JobParameters): Boolean {
        val reports = HaydnCrashes.get(this) ?: return false
        scope.launch {
            val done = runCatching {
                val list = runCatching { assets.open("servers.json").use { it.readBytes().decodeToString() } }.getOrDefault("")
                reports.send(BuildConfig.CRASH_SERVER, BuildConfig.CRASH_FORWARDERS.split(',').filter { it.isNotEmpty() }, list, BuildConfig.LIST_KEYS.split(','))
            }.getOrDefault(false)
            jobFinished(job, !done)
        }
        return true
    }

    override fun onStopJob(job: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return true
    }

    companion object {
        private const val ID = 71

        /** Does nothing if there is nothing to send, or if it is planned already. */
        fun schedule(context: Context) {
            if (HaydnCrashes.get(context)?.hasAgreed() != true) return
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            if (jobs.getPendingJob(ID) != null) return
            // Android tries again later each time, and after a restart.
            jobs.schedule(
                JobInfo.Builder(ID, ComponentName(context, CrashReportJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).setPersisted(true).build(),
            )
        }
    }
}
