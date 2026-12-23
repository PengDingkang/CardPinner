package org.hdhmc.cardpinner.hook

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * At most one pending run of a job, on an executor that a hot reload may replace. A run that
 * a shut-down executor dropped never clears the pending mark itself, so the module calls
 * [reset] after replacing the executor.
 */
internal class PendingJob {
    private val lock = Any()
    private var scheduled = false

    /** Schedules [job] after [delayMs] unless a run is already pending. */
    fun schedule(executor: ScheduledExecutorService?, delayMs: Long, job: () -> Unit) {
        synchronized(lock) {
            if (scheduled) return
            scheduled = true
        }
        try {
            if (executor == null) {
                reset()
                return
            }
            executor.schedule({
                reset()
                job()
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            reset()
        }
    }

    /** Forgets the pending run, so the next [schedule] queues the job again. */
    fun reset() {
        synchronized(lock) { scheduled = false }
    }
}
