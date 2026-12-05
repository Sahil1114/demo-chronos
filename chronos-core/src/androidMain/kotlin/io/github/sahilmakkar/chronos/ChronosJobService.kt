package io.github.sahilmakkar.chronos

import android.app.job.JobParameters
import android.app.job.JobService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Android [JobService] that wakes up the application process to dispatch due Chronos tasks.
 *
 * Chronos utilizes Android's native [android.app.job.JobScheduler] strictly as an OS-level
 * background wake trigger rather than an execution engine. When a task is enqueued with a future
 * scheduled execution time, [io.github.sahilmakkar.chronos.scheduler.AndroidJobWakeScheduler]
 * schedules a [ChronosJobService] job matching the earliest pending task's delay and constraints.
 *
 * When triggered by the Android OS, this service obtains the process-wide [Chronos.Companion.instance]
 * and invokes [Chronos.runPendingTasksNow] asynchronously on a background coroutine scope.
 *
 * @see io.github.sahilmakkar.chronos.scheduler.AndroidJobWakeScheduler
 */
public class ChronosJobService : JobService() {
    private var serviceScope: CoroutineScope = newServiceScope()
    private val instanceTokens: ConcurrentHashMap<Int, Any> = ConcurrentHashMap()

    /**
     * Starts an asynchronous wake pass to execute all pending eligible Chronos tasks.
     *
     * @param params Job parameters supplied by Android [android.app.job.JobScheduler].
     * @return `true` so the OS keeps the job active until [jobFinished] is called.
     */
    public override fun onStartJob(params: JobParameters?): Boolean {
        if (!serviceScope.isActive) {
            serviceScope = newServiceScope()
        }

        val jobId = params?.jobId
        val token = Any()
        if (jobId != null) {
            instanceTokens[jobId] = token
            activeJobs[jobId] = token
        }

        serviceScope.launch {
            val needsReschedule =
                try {
                    val chronos = Chronos.instance
                    chronos.runPendingTasksNow()
                    false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    true
                } finally {
                    if (jobId != null) {
                        activeJobs.remove(jobId, token)
                        instanceTokens.remove(jobId, token)
                    }
                }

            if (params != null) {
                jobFinished(params, needsReschedule)
            }
        }

        return true
    }

    /**
     * Cancels in-flight wake execution when the OS interrupts the job before completion.
     *
     * @param params Job parameters identifying the stopped job.
     * @return `true` to request that the OS reschedule the job.
     */
    public override fun onStopJob(params: JobParameters?): Boolean {
        serviceScope.cancel()
        val jobId = params?.jobId
        if (jobId != null) {
            val token = instanceTokens.remove(jobId)
            if (token != null) {
                activeJobs.remove(jobId, token)
            }
        } else {
            instanceTokens.forEach { (id, token) -> activeJobs.remove(id, token) }
            instanceTokens.clear()
        }
        return true
    }

    /**
     * Cancels the service coroutine scope and clears any active job markers owned by this instance.
     */
    public override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        instanceTokens.forEach { (id, token) -> activeJobs.remove(id, token) }
        instanceTokens.clear()
    }

    internal companion object {
        private val activeJobs: ConcurrentHashMap<Int, Any> = ConcurrentHashMap()

        fun activeJobIdsSnapshot(): Set<Int> = activeJobs.keys.toSet()

        private fun newServiceScope(): CoroutineScope =
            CoroutineScope(context = SupervisorJob() + Dispatchers.Default)
    }
}
