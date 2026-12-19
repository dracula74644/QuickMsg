package com.quickmsg.app.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Checks for a new version about every hour, even when QuickMsg is closed, so the user is alerted
 * ([AppUpdates] posts the "ready to install" pop-up). Android may batch or delay it to save battery.
 */
class UpdateJob : JobService() {
    companion object {
        private const val JOB_ID = 7301
        private const val PERIOD_MS = 60 * 60 * 1000L

        /** Schedules the hourly check once; calling it again leaves an existing schedule alone. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            runCatching {
                scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true) // survives a restart
                    .build())
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        AppUpdates.backgroundCheck(applicationContext) { jobFinished(params, false) }
        return true // finishes on the updater's thread
    }

    override fun onStopJob(params: JobParameters) = true // try again later
}
