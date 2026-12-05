package io.github.sahilmakkar.chronos.engine

import io.github.sahilmakkar.chronos.port.ConstraintVerifier
import io.github.sahilmakkar.chronos.port.TaskExecutor
import io.github.sahilmakkar.chronos.scheduler.WakeScheduler
import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import io.github.sahilmakkar.chronos.storage.TaskDependencyEntity
import io.github.sahilmakkar.chronos.storage.TaskEntity
import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.model.TaskData
import io.github.sahilmakkar.chronos.task.model.fromJson
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.task.model.toJson
import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import io.github.sahilmakkar.chronos.task.policy.InputMerger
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
        db.taskDao().resetRunningTasksToEnqueued()
    }

    /**
     * Re-evaluates dependency edges across stored DAGs to propagate terminal failures and
     * cancellations across multi-hop paths and unblock ready zero-delay children.
     */
    suspend fun sweepChainRecovery() {
        val dao = db.taskDao()
        val allDeps = dao.getAllDependencies()
        if (allDeps.isEmpty()) return

        val depsByChild = allDeps.groupBy { it.childTaskId }
        val nowMs = clock.now().toEpochMilliseconds()

        do {
            var changed = false
            for ((childId, deps) in depsByChild) {
                val child = dao.getTask(id = childId) ?: continue
                if (child.state in TERMINAL_STATES) continue

                val parents = deps.mapNotNull { dep -> dao.getTask(id = dep.parentTaskId)?.let { dep to it } }
                if (parents.size < deps.size) continue

                val hasCancelledParent = parents.any { (_, parent) -> parent.state == TaskState.CANCELLED }
                if (hasCancelledParent) {
                    if (child.state == TaskState.ENQUEUED || child.state == TaskState.RETRYING) {
                        dao.updateTaskState(id = child.id, state = TaskState.CANCELLED)
                        changed = true
                    }
                    continue
                }

                val hasBlockingFailure =
                    parents.any { (dep, parent) ->
                        parent.state == TaskState.FAILED &&
                            dep.chainFailurePolicy == DependentTaskPolicy.STOP_ON_FAILURE
                    }
                if (hasBlockingFailure) {
                    if (child.state == TaskState.ENQUEUED) {
                        dao.updateTaskState(id = child.id, state = TaskState.FAILED)
                        changed = true
                    }
                    continue
                }

                val allParentsDone =
                    parents.all { (dep, parent) ->
                        parent.state == TaskState.SUCCEEDED ||
                            (parent.state == TaskState.FAILED && dep.chainFailurePolicy == DependentTaskPolicy.CONTINUE_ON_FAILURE)
                    }
                if (allParentsDone &&
                    child.state == TaskState.ENQUEUED &&
                    child.initialDelayMs == 0L &&
                    child.scheduledAt > nowMs
                ) {
                    dao.updateScheduledAt(id = child.id, scheduledAt = nowMs)
                    changed = true
                }
            }
        } while (changed)
    }

    /**
     * Executes an iterative execution pass, claiming and dispatching all eligible pending tasks.
     *
     * @return Total number of tasks claimed and dispatched during this pass.
     */
    suspend fun runPendingTasks(): Int {
        var totalExecuted = 0
        val dao = db.taskDao()
        while (true) {
            currentCoroutineContext().ensureActive()
            val nowMs = clock.now().toEpochMilliseconds()
            val dueTasks = dao.getDueTasks(states = DUE_STATES, nowMs = nowMs)
            if (dueTasks.isEmpty()) {
                break
            }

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
                    dao.getTasksByIds(ids = parentIds).associateBy { it.id }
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
                                dao.tryClaimDueTask(
                                    id = entity.id,
                                    running = TaskState.RUNNING,
                                    claimable = DUE_STATES,
                                    nowMs = nowMs,
                                )

                            if (claimed == 0) return@withPermit

                            passMutex.withLock {
                                claimedInPass++
                            }

                            val attemptCount = entity.runAttemptCount + 1
                            val runningEntity =
                                entity.copy(
                                    state = TaskState.RUNNING,
                                    runAttemptCount = attemptCount,
                                )

                            try {
                                val inputData = resolveInputData(entity = runningEntity)

                                val result =
                                    taskExecutor.execute(
                                        entity = runningEntity,
                                        inputData = inputData,
                                    )

                                handleResult(entity = runningEntity, result = result)
                            } catch (e: CancellationException) {
                                withContext(NonCancellable) {
                                    val current = dao.getTask(id = runningEntity.id)
                                    if (current != null && current.state != TaskState.CANCELLED) {
                                        dao.updateTaskState(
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
        if (totalExecuted > 0) {
            wakeScheduler?.scheduleNextWake()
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
        val dao = db.taskDao()
        val current = dao.getTask(id = entity.id)
        if (current?.state == TaskState.CANCELLED) {
            sweepChainRecovery()
            return
        }

        when (result) {
            is TaskResult.Success -> {
                if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                    dao.rescheduleTask(
                        id = entity.id,
                        state = TaskState.ENQUEUED,
                        scheduledAt = clock.now().toEpochMilliseconds() + entity.repeatIntervalMs,
                        runAttemptCount = 0,
                        outputJson = result.outputData.toJson(),
                    )
                } else {
                    dao.updateTaskStateAndOutput(
                        id = entity.id,
                        state = TaskState.SUCCEEDED,
                        outputJson = result.outputData.toJson(),
                    )
                }
                sweepChainRecovery()
            }

            is TaskResult.Failure -> {
                if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                    dao.rescheduleTask(
                        id = entity.id,
                        state = TaskState.ENQUEUED,
                        scheduledAt = clock.now().toEpochMilliseconds() + entity.repeatIntervalMs,
                        runAttemptCount = 0,
                        outputJson = result.outputData.toJson(),
                    )
                } else {
                    dao.updateTaskStateAndOutput(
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
                        dao.rescheduleTask(
                            id = entity.id,
                            state = TaskState.ENQUEUED,
                            scheduledAt = clock.now().toEpochMilliseconds() + entity.repeatIntervalMs,
                            runAttemptCount = 0,
                            outputJson = taskDataOf("error" to "Max retries (${entity.maxRetries}) exhausted for interval").toJson(),
                        )
                    } else {
                        dao.updateTaskStateAndOutput(
                            id = entity.id,
                            state = TaskState.FAILED,
                            outputJson = taskDataOf("error" to "Max retries (${entity.maxRetries}) exhausted").toJson(),
                        )
                    }
                    sweepChainRecovery()
                } else {
                    dao.scheduleRetry(
                        id = entity.id,
                        state = TaskState.RETRYING,
                        scheduledAt =
                            clock.now().toEpochMilliseconds() +
                                computeBackoffDelay(
                                    entity = entity,
                                    attempt = attempt,
                                ),
                    )
                }
            }
        }
    }

    /**
     * Evaluates parent task states for a child task in a chain, returning true if all parents succeeded or continued.
     */
    private suspend fun resolveDependencies(
        entity: TaskEntity,
        deps: List<TaskDependencyEntity>,
        parentsById: Map<String, TaskEntity>,
    ): Boolean {
        if (deps.isEmpty()) return true
        for ((parentTaskId, _, chainFailurePolicy) in deps) {
            val parent = parentsById[parentTaskId] ?: return false
            when (parent.state) {
                TaskState.SUCCEEDED -> continue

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

                else -> return false
            }
        }
        return true
    }

    /**
     * Resolves the effective [TaskData] delivered to [entity] by merging outputs from
     * [TaskState.SUCCEEDED] upstream parents using [entity]'s configured [InputMerger] and
     * overlaying [entity]'s own static input parameters on top.
     */
    private suspend fun resolveInputData(entity: TaskEntity): TaskData {
        val ownInput = TaskData.fromJson(json = entity.inputDataJson)
        val deps =
            db.taskDao()
                .getDependenciesForChild(childTaskId = entity.id)
                .sortedBy { it.parentTaskId }
        if (deps.isEmpty()) return ownInput

        val parentsById =
            db.taskDao()
                .getTasksByIds(ids = deps.map { it.parentTaskId })
                .associateBy { it.id }
        val parentOutputs =
            deps.mapNotNull { dep ->
                val parent = parentsById[dep.parentTaskId]
                if (parent != null && parent.state == TaskState.SUCCEEDED) {
                    TaskData.fromJson(json = parent.outputDataJson)
                } else {
                    null
                }
            }
        if (parentOutputs.isEmpty()) return ownInput

        val mergedParents = InputMerger.fromId(id = entity.inputMergerId).merge(inputs = parentOutputs)
        return mergedParents.mergeWith(other = ownInput)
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

    private companion object {
        val DUE_STATES = listOf(TaskState.ENQUEUED, TaskState.RETRYING)
        val TERMINAL_STATES = setOf(TaskState.SUCCEEDED, TaskState.FAILED, TaskState.CANCELLED)
    }
}
