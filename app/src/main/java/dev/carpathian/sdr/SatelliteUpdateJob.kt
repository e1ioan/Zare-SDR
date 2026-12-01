package dev.carpathian.sdr

import android.app.job.*
import android.content.Context
import kotlinx.coroutines.*

/** Inexact OS scheduling; no location, wake lock, or radio start. */
class SatelliteUpdateJob : JobService() {
    private var worker: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker =
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val repository = SatelliteRepository.get(this@SatelliteUpdateJob)
                    repository.load()
                    if (repository.state.value.autoUpdate && repository.blocked() == null) {
                        for (entry in repository.state.value.entries.filter { it.favorite }) {
                            ensureActive()
                            if (
                                System.currentTimeMillis() >=
                                    repository.nextUpdate(entry.catalogNumber)
                            ) {
                                if (
                                    runCatching { repository.refresh(entry.catalogNumber) }
                                        .isFailure
                                )
                                    break
                            }
                        }
                    }
                    SatelliteReminders.reschedule(this@SatelliteUpdateJob)
                } finally {
                    jobFinished(params, false)
                }
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.cancel()
        return false
    }

    companion object {
        private const val JOB = 8021

        internal fun schedule(context: Context, enabled: Boolean) {
            SatelliteJobs.periodic(
                context,
                JOB,
                SatelliteUpdateJob::class.java,
                enabled,
                2 * 60 * 60 * 1000L,
                network = true,
            )
        }
    }
}
