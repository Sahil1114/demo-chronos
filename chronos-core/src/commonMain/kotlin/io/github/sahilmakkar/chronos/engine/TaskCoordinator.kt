package io.github.sahilmakkar.chronos.engine

import io.github.sahilmakkar.chronos.port.ConstraintVerifier
import io.github.sahilmakkar.chronos.port.TaskExecutor
import io.github.sahilmakkar.chronos.scheduler.WakeScheduler
import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import io.github.sahilmakkar.chronos.storage.TaskEntity
import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.model.TaskData
import io.github.sahilmakkar.chronos.task.model.fromJson
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.task.model.toJson
import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Central execution engine responsible for task claiming, dependency resolution, execution dispatch, and result handling.
 *
 * ### Concurrency and Claiming Model:
 * 1. Queries pending tasks in `ENQUEUED` or `RETRYING` states whose `scheduledAt <= now`.
 * 2. Filters by constraint satisfaction and parent dependency completion.
 * 3. Enforces concurrency limits using a [Semaphore] capped at [maxConcurrentTasks].
 * 4. Atomically transitions tasks from claimable states to [TaskState.RUNNING] inside the acquired semaphore permit.
 * 5. Executes workers within try-catch blocks, rethrowing [CancellationException] while treating uncaught errors as failures.
 * 6. Iterates via an iterative pass loop until no eligible tasks remain (avoiding deep recursion).
 *
 * @param db The Room database instance storing task state.
 * @param taskExecutor Executor dispatching work to registered [io.github.sahilmakkar.chronos.worker.TaskWorker] instances.
 * @param constraintProvider Evaluator checking environmental constraints (network, battery, idle, time window).
 * @param clock Time source used for scheduling and delay comparisons (injected for deterministic testing).
 * @param maxConcurrentTasks Maximum number of tasks permitted to execute simultaneously (defaults to 4).
 * @param wakeScheduler Optional platform background wake scheduler triggered when retry or periodic tasks reschedule.
 */
internal class TaskCoordinator(
    private val db: ChronosDatabase,
    private val taskExecutor: TaskExecutor,
    private val constraintProvider: ConstraintVerifier,
    private val clock: Clock = Clock.System,
    private val maxConcurrentTasks: Int = 4,
    private val wakeScheduler: WakeScheduler? = null,
) {
    private val semaphore = Semaphore(maxConcurrentTasks)

    /**
     * Resets any stranded [TaskState.RUNNING] tasks back to [TaskState.ENQUEUED].
     *
     * Invoked during startup and process recovery to recover tasks abandoned by abrupt app termination.
     */
    suspend fun sweepOrphans() {
        db.taskDao().getTasksByState(state = TaskState.RUNNING).forEach {
            db.taskDao().updateTaskState(id = it.id, state = TaskState.ENQUEUED)
        }
    }

    /**
     * Re-evaluates dependency edges across all chains to unblock eligible children or propagate failures.
     */
    suspend fun sweepChainRecovery() {
        db.taskDao().getAllDependencies().forEach { dep ->
            val parent = db.taskDao().getTask(id = dep.parentTaskId) ?: return@forEach
            val child = db.taskDao().getTask(id = dep.childTaskId) ?: return@forEach
            when {
                parent.state == TaskState.SUCCEEDED && child.state == TaskState.ENQUEUED -> {
                    db.taskDao().updateScheduledAt(
                        id = child.id,
                        scheduledAt = clock.now().toEpochMilliseconds(),
                    )
                }

                parent.state == TaskState.FAILED && child.state == TaskState.ENQUEUED -> {
                    if (dep.chainFailurePolicy == DependentTaskPolicy.STOP_ON_FAILURE) {
                        db.taskDao().updateTaskState(id = child.id, state = TaskState.FAILED)
                    } else {
                        db.taskDao().updateScheduledAt(
                            id = child.id,
                            scheduledAt = clock.now().toEpochMilliseconds(),
                        )
                    }
                }

                parent.state == TaskState.CANCELLED && (child.state == TaskState.ENQUEUED || child.state == TaskState.RETRYING) -> {
                    db.taskDao().updateTaskState(id = child.id, state = TaskState.CANCELLED)
                }
            }
        }
    }

    /**
     * Executes an iterative execution pass, claiming and dispatching all eligible pending tasks.
     *
     * @return Total number of tasks claimed and dispatched during this pass.
     */
    suspend fun runPendingTasks(): Int {
        var totalExecuted = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val nowMs = clock.now().toEpochMilliseconds()
            val pending =
                db.taskDao().getTasksByState(state = TaskState.ENQUEUED) +
                    db.taskDao().getTasksByState(state = TaskState.RETRYING)

            val eligible =
                pending
                    .filter { entity ->
                        entity.scheduledAt <= nowMs &&
                            resolveDependencies(entity = entity) &&
                            constraintProvider.isSatisfied(entity = entity)
                    }.sortedBy { it.scheduledAt }

            if (eligible.isEmpty()) {
                break
            }

            var claimedInPass = 0
            val passMutex = Mutex()
            coroutineScope {
                for (entity in eligible) {
                    launch {
                        semaphore.withPermit {
                            val claimed =
                                db.taskDao().tryClaimDueTask(
                                    id = entity.id,
                                    running = TaskState.RUNNING,
                                    claimable = listOf(TaskState.ENQUEUED, TaskState.RETRYING),
                                    nowMs = nowMs,
                                )

                            if (claimed == 0) return@withPermit

                            passMutex.withLock {
                                claimedInPass++
                            }

                            val attemptCount = entity.runAttemptCount + 1

                            db.taskDao().updateRunAttemptCount(id = entity.id, count = attemptCount)

                            val runningEntity =
                                entity.copy(
                                    state = TaskState.RUNNING,
                                    runAttemptCount = attemptCount,
                                )

                            try {
                                val inputData = TaskData.fromJson(json = runningEntity.inputDataJson)

                                val result =
                                    taskExecutor.execute(
                                        entity = runningEntity,
                                        inputData = inputData,
                                    )

                                handleResult(entity = runningEntity, result = result)
                            } catch (e: CancellationException) {
                                withContext(NonCancellable) {
                                    val current = db.taskDao().getTask(id = runningEntity.id)
                                    if (current != null && current.state != TaskState.CANCELLED) {
                                        db.taskDao().updateTaskState(
                                            id = runningEntity.id,
                                            state = TaskState.ENQUEUED,
                                        )
                                    }
                                }
                                throw e
                            } catch (e: Exception) {
                                val failureResult =
                                    TaskResult.Failure(
                                        outputData =
                                            taskDataOf(
                                                "error" to (e.message ?: "Task execution failed"),
                                            ),
                                    )
                                handleResult(entity = runningEntity, result = failureResult)
                            }
                        }
                    }
                }
            }

            totalExecuted += claimedInPass
            if (claimedInPass == 0) {
                break
            }
        }
        return totalExecuted
    }

    /**
     * Processes execution results: transitions task state, handles retries, chain triggers, and periodic rescheduling.
     */
    private suspend fun handleResult(
        entity: TaskEntity,
        result: TaskResult,
    ) {
        val current = db.taskDao().getTask(id = entity.id)
        if (current?.state == TaskState.CANCELLED) {
            sweepChainRecovery()
            return
        }

        when (result) {
            is TaskResult.Success -> {
                if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                    db.taskDao().updateRunAttemptCount(id = entity.id, count = 0)
                    db.taskDao().updateScheduledAt(
                        id = entity.id,
                        scheduledAt = clock.now().toEpochMilliseconds() + entity.repeatIntervalMs,
                    )
                    db.taskDao().updateTaskStateAndOutput(
                        id = entity.id,
                        state = TaskState.ENQUEUED,
                        outputJson = result.outputData.toJson(),
                    )
                } else {
                    db.taskDao().updateTaskStateAndOutput(
                        id = entity.id,
                        state = TaskState.SUCCEEDED,
                        outputJson = result.outputData.toJson(),
                    )
                }
                sweepChainRecovery()
            }

            is TaskResult.Failure -> {
                if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                    db.taskDao().updateRunAttemptCount(id = entity.id, count = 0)
                    db.taskDao().updateScheduledAt(
                        id = entity.id,
                        scheduledAt = clock.now().toEpochMilliseconds() + entity.repeatIntervalMs,
                    )
                    db.taskDao().updateTaskStateAndOutput(
                        id = entity.id,
                        state = TaskState.ENQUEUED,
                        outputJson = result.outputData.toJson(),
                    )
                } else {
                    db.taskDao().updateTaskStateAndOutput(
                        id = entity.id,
                        state = TaskState.FAILED,
                        outputJson = result.outputData.toJson(),
                    )
                }
                sweepChainRecovery()
            }

            TaskResult.Retry -> {
                val attempt = entity.runAttemptCount
                if (attempt > entity.maxRetries) {
                    if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                        db.taskDao().updateRunAttemptCount(id = entity.id, count = 0)
                        db.taskDao().updateScheduledAt(
                            id = entity.id,
                            scheduledAt =
                                clock
                                    .now()
                                    .toEpochMilliseconds() + entity.repeatIntervalMs,
                        )
                        db.taskDao().updateTaskStateAndOutput(
                            id = entity.id,
                            state = TaskState.ENQUEUED,
                            outputJson = taskDataOf("error" to "Max retries (${entity.maxRetries}) exhausted for interval").toJson(),
                        )
                    } else {
                        db.taskDao().updateTaskStateAndOutput(
                            id = entity.id,
                            state = TaskState.FAILED,
                            outputJson = taskDataOf("error" to "Max retries (${entity.maxRetries}) exhausted").toJson(),
                        )
                    }
                    sweepChainRecovery()
                } else {
                    db.taskDao().updateScheduledAt(
                        id = entity.id,
                        scheduledAt =
                            clock
                                .now()
                                .toEpochMilliseconds() +
                                computeBackoffDelay(
                                    entity = entity,
                                    attempt = attempt,
                                ),
                    )
                    db.taskDao().updateTaskState(id = entity.id, state = TaskState.RETRYING)
                }
            }
        }
        wakeScheduler?.scheduleNextWake()
    }

    /**
     * Evaluates parent task states for a child task in a chain, returning true if all parents succeeded or continued.
     */
    private suspend fun resolveDependencies(entity: TaskEntity): Boolean {
        val deps = db.taskDao().getDependenciesForChild(childTaskId = entity.id)
        for ((parentTaskId, _, chainFailurePolicy) in deps) {
            val parent = db.taskDao().getTask(id = parentTaskId) ?: return false
            when (parent.state) {
                TaskState.SUCCEEDED -> {
                    continue
                }

                TaskState.FAILED -> {
                    if (chainFailurePolicy == DependentTaskPolicy.STOP_ON_FAILURE) {
                        db.taskDao().updateTaskState(id = entity.id, state = TaskState.FAILED)
                        return false
                    } else {
                        continue
                    }
                }

                TaskState.CANCELLED -> {
                    db.taskDao().updateTaskState(id = entity.id, state = TaskState.CANCELLED)
                    return false
                }

                else -> {
                    return false
                }
            }
        }
        return true
    }

    /**
     * Calculates the retry backoff duration in milliseconds according to the task's policy.
     */
    internal fun computeBackoffDelay(
        entity: TaskEntity,
        attempt: Int,
    ): Long =
        entity.backoffPolicy.calculateDelay(
            initialDelayMs = entity.backoffDelayMs,
            attempt = attempt,
        )
}
