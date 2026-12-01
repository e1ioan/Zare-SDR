package dev.carpathian.sdr

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Retain a registered periodic job, including while its callback is running. Replacing it restarts
 * its scheduling window and can immediately run the callback again.
 */
internal object SatelliteJobs {
    @Synchronized
    @Suppress("DEPRECATION")
    fun periodic(
        context: Context,
        id: Int,
        service: Class<out JobService>,
        enabled: Boolean,
        intervalMillis: Long,
        network: Boolean = false,
    ) {
        val app = context.applicationContext
        val scheduler = app.getSystemService(JobScheduler::class.java)
        val existing = scheduler.getPendingJob(id)
        if (!enabled) {
            if (existing != null) scheduler.cancel(id)
            return
        }
        val component = ComponentName(app, service)
        val networkType = if (network) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
        if (
            existing != null &&
                existing.service == component &&
                existing.isPeriodic &&
                existing.intervalMillis == intervalMillis &&
                existing.isPersisted &&
                existing.networkType == networkType
        )
            return
        val job =
            JobInfo.Builder(id, component)
                .setPeriodic(intervalMillis)
                .setPersisted(true)
                .setRequiredNetworkType(networkType)
                .build()
        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) {
            "Android rejected satellite background job $id"
        }
    }
}
