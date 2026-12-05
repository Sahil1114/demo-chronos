package io.github.sahilmakkar.chronos.scheduler

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import io.github.sahilmakkar.chronos.ChronosJobService
import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.constraints.NetworkType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Android [WakeScheduler] implementation scheduling [ChronosJobService] jobs via native [JobScheduler].
 *
 * Implements Option B (the Wake Trigger architecture):
 * 1. Queries the database for the earliest pending task in `ENQUEUED` or `RETRYING` states.
 * 2. If no tasks remain pending, cancels pending [JobScheduler] wake jobs.
 * 3. Maps hardware and network constraints from the earliest task to [JobInfo.Builder].
 * 4. Schedules a [ChronosJobService] job with `minimumLatency` equal to `maxOf(0L, scheduledAt - now)`.
 *
 * Actively running jobs are never cancelled by rescheduling. [scheduleNextWake] is invoked from
 * inside a running wake pass (by the coordinator and by `runPendingTasksNow`), and scheduling a
 * [JobInfo] with the same ID as an active job on Android [JobScheduler] would cancel that running
 * job mid-execution. To prevent this, wakes alternate between [CHRONOS_JOB_ID] and [CHRONOS_JOB_ID_ALT]:
 * the next wake always uses an ID not currently executing in [ChronosJobService], while any idle
 * pending job on the other ID is cancelled.
 *
 * Limitation: [JobInfo] constraints are taken from the earliest pending task only. A later task
 * with looser constraints is not woken earlier than the earliest task's constraints allow.
 */
internal class AndroidJobWakeScheduler(
    private val context: Context,
    private val db: ChronosDatabase,
    private val clock: Clock = Clock.System,
    private val jobScheduler: JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler,
    private val activeJobIdsProvider: () -> Set<Int> = ChronosJobService::activeJobIdsSnapshot,
) : WakeScheduler {
    private val mutex = Mutex()

    /**
     * Inspects the database for the earliest pending task and schedules an Android [JobScheduler] wake job.
     *
     * Queries [io.github.sahilmakkar.chronos.storage.TaskDao.getNextDueTask] for tasks in `ENQUEUED`
     * or `RETRYING` states. If no tasks remain, cancels all Chronos wake jobs (preserving any
     * currently executing job so its wake pass can complete). Otherwise, calculates the delay until
     * `scheduledAt`, translates environment constraints into [JobInfo], and schedules [ChronosJobService]
     * under a job ID that is not currently active.
     */
    override suspend fun scheduleNextWake() {
        mutex.withLock {
            val states = listOf(TaskState.ENQUEUED, TaskState.RETRYING)
            val nextTask = db.taskDao().getNextDueTask(states = states)
            val activeIds = activeJobIdsProvider()

            if (nextTask == null) {
                if (activeIds.isEmpty()) {
                    cancelWake()
                } else {
                    cancelIdleJobs(activeIds = activeIds)
                }
                return
            }

            val targetJobId = JOB_IDS.firstOrNull { it !in activeIds } ?: return

            val nowMs = clock.now().toEpochMilliseconds()
            val delayMs = maxOf(a = 0L, b = nextTask.scheduledAt - nowMs)

            val networkType =
                when (nextTask.networkType) {
                    NetworkType.CONNECTED -> JobInfo.NETWORK_TYPE_ANY
                    NetworkType.UNMETERED -> JobInfo.NETWORK_TYPE_UNMETERED
                    NetworkType.NOT_REQUIRED -> JobInfo.NETWORK_TYPE_NONE
                }

            val builder =
                JobInfo
                    .Builder(targetJobId, ComponentName(context, ChronosJobService::class.java))
                    .setMinimumLatency(delayMs)
                    .setRequiredNetworkType(networkType)

            if (nextTask.requiresCharging) {
                builder.setRequiresCharging(true)
            }
            if (nextTask.requiresDeviceIdle) {
                builder.setRequiresDeviceIdle(true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nextTask.requiresBatteryNotLow) {
                    builder.setRequiresBatteryNotLow(true)
                }
                if (nextTask.requiresStorageNotLow) {
                    builder.setRequiresStorageNotLow(true)
                }
            }

            jobScheduler.schedule(builder.build())

            JOB_IDS
                .filter { it != targetJobId && it !in activeIds }
                .forEach { jobScheduler.cancel(it) }
        }
    }

    /**
     * Cancels every [ChronosJobService] wake job registered by Chronos, including both alternating IDs.
     */
    override fun cancelWake() {
        JOB_IDS.forEach { jobScheduler.cancel(it) }
    }

    private fun cancelIdleJobs(activeIds: Set<Int>) {
        JOB_IDS
            .filter { it !in activeIds }
            .forEach { jobScheduler.cancel(it) }
    }

    companion object {
        /**
         * Primary job ID for Chronos wake jobs (`"CHRO"` in ASCII).
         */
        const val CHRONOS_JOB_ID: Int = 0x4348524F

        /**
         * Alternate job ID used while [CHRONOS_JOB_ID] is actively running.
         */
        const val CHRONOS_JOB_ID_ALT: Int = 0x43485250

        private val JOB_IDS = listOf(CHRONOS_JOB_ID, CHRONOS_JOB_ID_ALT)
    }
}
