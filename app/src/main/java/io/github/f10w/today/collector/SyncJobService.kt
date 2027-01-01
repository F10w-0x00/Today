package io.github.f10w.today.collector

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.github.f10w.today.TodayApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Zero-bloat native Android JobService (no WorkManager/Room overhead, 0 MB idle RAM).
 * Runs every 15 minutes to capture Tier 1 battery curve points, flush UsageStats before OS expiry,
 * and ingest Rust `trackerd` logs when Root is active.
 */
class SyncJobService : JobService() {

    private var runningJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext as? TodayApp ?: return false
        runningJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                SyncCoordinator.syncAll(app, app.repository, forceDeepTelemetry = false)
            } catch (_: Throwable) {
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runningJob?.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 7001
        private const val INTERVAL_MS = 15L * 60L * 1000L

        fun ensureScheduled(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return

            val info = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, SyncJobService::class.java)
            )
                .setPeriodic(INTERVAL_MS)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
    }
}
