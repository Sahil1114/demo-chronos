package io.github.sahilmakkar.chronos.engine

import io.github.sahilmakkar.chronos.port.ConstraintVerifier
import io.github.sahilmakkar.chronos.port.TaskExecutor
import io.github.sahilmakkar.chronos.scheduler.WakeScheduler
import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import io.github.sahilmakkar.chronos.storage.TaskDependencyEntity
import io.github.sahilmakkar.chronos.storage.TaskEntity
import io.github.sahilmakkar.chronos.storage.getTasksByIdsChunked
import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
 */
internal class TaskCoordinator(
    private val db: ChronosDatabase,
    private val taskExecutor: TaskExecutor,
    private val constraintProvider: ConstraintVerifier,
    private val clock: Clock = Clock.System,
    private val maxConcurrentTasks: Int = 4,
    private val wakeScheduler: WakeScheduler? = null,
    private val autoPruneFinishedAfterMs: Long? = DEFAULT_AUTO_PRUNE_MS,
) {
    private val semaphore = Semaphore(maxConcurrentTasks)
    private val activeTasks = ActiveTaskRegistry()
    private val passMutex = Mutex()
    private val startupMutex = Mutex()
    private var startupRecovered = false

    suspend fun performStartupRecovery() {
        startupMutex.withLock {
            if (startupRecovered) return
            val dao = db.taskDao()
            dao.resetRunningTasksToEnqueued()
            context(dao, clock) {
                sweepChainRecovery()
            }
            if (autoPruneFinishedAfterMs != null) {
                val cutoffMs = clock.now().toEpochMilliseconds() - autoPruneFinishedAfterMs
                dao.deleteFinishedTasksOlderThan(cutoffMs = cutoffMs)
            }
            startupRecovered = true
        }
    }

    suspend fun sweepOrphans() {
        db.taskDao().resetRunningTasksToEnqueued()
    }

    suspend fun sweepChainRecovery() {
        val dao = db.taskDao()
        context(dao, clock) {
            io.github.sahilmakkar.chronos.engine.sweepChainRecovery()
        }
    }

    suspend fun cancelRunningTask(id: String) {
        activeTasks.cancel(taskId = id)
    }

    suspend fun cancelAllRunningTasks() {
        activeTasks.cancelAll()
    }

    suspend fun runPendingTasks(): Int {
        performStartupRecovery()
        return passMutex.withLock {
            val executed = executePendingPasses()
            activeTasks.awaitAll()
            executed
        }
    }

    private suspend fun executePendingPasses(): Int {
        var totalExecuted = 0
        val dao = db.taskDao()
        while (true) {
            currentCoroutineContext().ensureActive()
            val nowMs = clock.now().toEpochMilliseconds()
            val dueTasks = dao.getDueTasks(states = DUE_STATES, nowMs = nowMs)
            if (dueTasks.isEmpty()) break

            val activeDeps = dao.getActiveChildDependencies(activeStates = DUE_STATES)
            val depsByChild = activeDeps.groupBy { it.childTaskId }
            val parentIds =
                dueTasks
                    .flatMap { entity -> depsByChild[entity.id].orEmpty().map { it.parentTaskId } }
                    .distinct()
            val parentsById =
                if (parentIds.isEmpty()) {
                    emptyMap()
                } else {
                    dao.getTasksByIdsChunked(ids = parentIds).associateBy { it.id }
                }

            val passVerifier = constraintProvider.newPassVerifier()
            val eligible =
                dueTasks.filter { entity ->
                    resolveDependencies(
                        entity = entity,
                        deps = depsByChild[entity.id].orEmpty(),
                        parentsById = parentsById,
                    ) &&
                        passVerifier.isSatisfied(entity = entity)
                }

            if (eligible.isEmpty()) break

            var claimedInPass = 0
            val claimMutex = Mutex()
            coroutineScope {
                for (entity in eligible) {
                    launch {
                        semaphore.withPermit {
                            val claimed =
                                dao.tryClaimDueTask(
                                    id = entity.id,
                                    running = TaskState.RUNNING,
                                    claimable = DUE_STATES,
                                    nowMs = nowMs,
                                )

                            if (claimed == 0) return@withPermit

                            claimMutex.withLock {
                                claimedInPass++
                            }

                            val attemptCount = entity.runAttemptCount + 1
                            val runningEntity =
                                entity.copy(
                                    state = TaskState.RUNNING,
                                    runAttemptCount = attemptCount,
                                )

                            val job = currentCoroutineContext()[Job]
                            if (job != null) {
                                activeTasks.register(taskId = runningEntity.id, job = job)
                            }

                            try {
                                val inputData =
                                    context(dao) {
                                        resolveInputData(entity = runningEntity)
                                    }

                                val result =
                                    taskExecutor.execute(
                                        entity = runningEntity,
                                        inputData = inputData,
                                    )

                                context(dao, clock) {
                                    handleTaskResult(entity = runningEntity, result = result)
                                }
                            } catch (e: CancellationException) {
                                withContext(NonCancellable) {
                                    val current = dao.getTask(id = runningEntity.id)
                                    if (current != null && current.state != TaskState.CANCELLED) {
                                        dao.resetInterruptedTask(id = runningEntity.id)
                                    } else {
                                        context(dao, clock) {
                                            propagateCompletion(completedTaskId = runningEntity.id)
                                        }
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
                                context(dao, clock) {
                                    handleTaskResult(entity = runningEntity, result = failureResult)
                                }
                            } finally {
                                if (job != null) {
                                    withContext(NonCancellable) {
                                        activeTasks.unregister(taskId = runningEntity.id, job = job)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            totalExecuted += claimedInPass
            if (claimedInPass == 0) break
        }
        if (totalExecuted > 0) {
            wakeScheduler?.scheduleNextWake()
        }
        return totalExecuted
    }

    private suspend fun resolveDependencies(
        entity: TaskEntity,
        deps: List<TaskDependencyEntity>,
        parentsById: Map<String, TaskEntity>,
    ): Boolean {
        if (deps.isEmpty()) return true
        val dao = db.taskDao()
        val nowMs = clock.now().toEpochMilliseconds()
        for ((parentTaskId, _, chainFailurePolicy) in deps) {
            val parent = parentsById[parentTaskId] ?: return false
            when (parent.state) {
                TaskState.SUCCEEDED -> continue

                TaskState.FAILED -> {
                    if (chainFailurePolicy == DependentTaskPolicy.STOP_ON_FAILURE) {
                        dao.updateTaskState(id = entity.id, state = TaskState.FAILED, finishedAt = nowMs)
                        return false
                    } else {
                        continue
                    }
                }

                TaskState.CANCELLED -> {
                    dao.updateTaskState(id = entity.id, state = TaskState.CANCELLED, finishedAt = nowMs)
                    return false
                }

                else -> return false
            }
        }
        return true
    }

    internal fun computeBackoffDelay(
        entity: TaskEntity,
        attempt: Int,
    ): Long =
        entity.backoffPolicy.calculateDelay(
            initialDelayMs = entity.backoffDelayMs,
            attempt = attempt,
        )

    private companion object {
        val DUE_STATES = listOf(TaskState.ENQUEUED, TaskState.RETRYING)
        const val DEFAULT_AUTO_PRUNE_MS = 7L * 24L * 60L * 60L * 1000L
    }
}
