package io.github.sahilmakkar.chronos.scheduler

import io.github.sahilmakkar.chronos.engine.TaskCoordinator
import io.github.sahilmakkar.chronos.port.TaskEnqueuer
import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import io.github.sahilmakkar.chronos.storage.TaskDependencyEntity
import io.github.sahilmakkar.chronos.storage.TaskTagEntity
import io.github.sahilmakkar.chronos.storage.mapper.toEntity
import io.github.sahilmakkar.chronos.task.CyclicDependencyException
import io.github.sahilmakkar.chronos.task.TaskGraph
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import io.github.sahilmakkar.chronos.task.policy.ExistingTaskPolicy
import io.github.sahilmakkar.chronos.task.request.OneTimeTaskRequest
import io.github.sahilmakkar.chronos.task.request.PeriodicTaskRequest
import io.github.sahilmakkar.chronos.task.request.TaskRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Default [TaskEnqueuer] implementation managing transactional task insertions and wake triggers.
 */
internal class ChronosTaskEnqueuer(
    private val db: ChronosDatabase,
    private val coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator,
    private val clock: Clock = Clock.System,
    private val onEnqueued: ((TaskRequest) -> Unit)? = null,
    private val wakeScheduler: WakeScheduler? = null,
    private val mutationMutex: Mutex = Mutex(),
) : TaskEnqueuer {
    override fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    ) {
        coroutineScope.launch {
            var shouldRun = false
            mutationMutex.withLock {
                val dao = db.taskDao()
                val nowMs = clock.now().toEpochMilliseconds()
                val active = dao.getActiveTasksByName(name = name, states = ACTIVE_STATES)

                when (policy) {
                    ExistingTaskPolicy.KEEP -> {
                        if (active.isNotEmpty()) return@withLock
                    }

                    ExistingTaskPolicy.REPLACE -> {
                        active.forEach {
                            dao.cancelTaskIfActive(id = it.id, finishedAt = nowMs)
                            coordinator.cancelRunningTask(id = it.id)
                        }
                    }

                    ExistingTaskPolicy.APPEND -> {
                        val leaves = dao.getLeavesByName(name = name)
                        if (leaves.isNotEmpty()) {
                            if (dao.taskExists(id = request.id)) {
                                throw CyclicDependencyException("Task '${request.id}' already exists in graph.")
                            }
                            insertWithDependencies(
                                request = request,
                                uniqueName = name,
                                parentIds = leaves.map { it.id },
                            )
                            onEnqueued?.invoke(request)
                            coordinator.sweepChainRecovery()
                            wakeScheduler?.scheduleNextWake()
                            shouldRun = true
                            return@withLock
                        }
                    }

                    ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                        val leaves = dao.getLeavesByName(name = name)
                        val hasBrokenLeaf =
                            leaves.any { it.state == TaskState.FAILED || it.state == TaskState.CANCELLED }
                        if (leaves.isNotEmpty() && !hasBrokenLeaf) {
                            if (dao.taskExists(id = request.id)) {
                                throw CyclicDependencyException("Task '${request.id}' already exists in graph.")
                            }
                            insertWithDependencies(
                                request = request,
                                uniqueName = name,
                                parentIds = leaves.map { it.id },
                            )
                            onEnqueued?.invoke(request)
                            coordinator.sweepChainRecovery()
                            wakeScheduler?.scheduleNextWake()
                            shouldRun = true
                            return@withLock
                        } else if (hasBrokenLeaf) {
                            active.forEach {
                                dao.cancelTaskIfActive(id = it.id, finishedAt = nowMs)
                                coordinator.cancelRunningTask(id = it.id)
                            }
                        }
                    }
                }

                dao.detachName(name = name)
                insertUnique(request = request, name = name)
                onEnqueued?.invoke(request)
                wakeScheduler?.scheduleNextWake()
                shouldRun = true
            }
            if (shouldRun) {
                coordinator.runPendingTasks()
            }
        }
    }

    override fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    ) {
        require(value = policy != ExistingTaskPolicy.APPEND && policy != ExistingTaskPolicy.APPEND_OR_REPLACE) {
            "$policy policy is not supported for periodic work."
        }
        coroutineScope.launch {
            var shouldRun = false
            mutationMutex.withLock {
                val dao = db.taskDao()
                val nowMs = clock.now().toEpochMilliseconds()
                val active = dao.getActiveTasksByName(name = name, states = ACTIVE_STATES)

                when (policy) {
                    ExistingTaskPolicy.KEEP -> {
                        if (active.isNotEmpty()) return@withLock
                    }

                    ExistingTaskPolicy.REPLACE -> {
                        active.forEach {
                            dao.cancelTaskIfActive(id = it.id, finishedAt = nowMs)
                            coordinator.cancelRunningTask(id = it.id)
                        }
                    }

                    ExistingTaskPolicy.APPEND, ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                        error("$policy is rejected by require() above")
                    }
                }

                dao.detachName(name = name)
                insertUnique(request = request, name = name)
                onEnqueued?.invoke(request)
                wakeScheduler?.scheduleNextWake()
                shouldRun = true
            }
            if (shouldRun) {
                coordinator.runPendingTasks()
            }
        }
    }

    override fun enqueue(graph: TaskGraph) {
        if (graph.isEmpty()) return
        coroutineScope.launch {
            mutationMutex.withLock {
                insertGraph(graph = graph, uniqueName = null)
                wakeScheduler?.scheduleNextWake()
            }
            coordinator.runPendingTasks()
        }
    }

    override fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    ) {
        if (graph.isEmpty()) return
        coroutineScope.launch {
            var shouldRun = false
            mutationMutex.withLock {
                val dao = db.taskDao()
                val nowMs = clock.now().toEpochMilliseconds()
                val active = dao.getActiveTasksByName(name = name, states = ACTIVE_STATES)

                when (policy) {
                    ExistingTaskPolicy.KEEP -> {
                        if (active.isNotEmpty()) return@withLock
                    }

                    ExistingTaskPolicy.REPLACE -> {
                        active.forEach {
                            dao.cancelTaskIfActive(id = it.id, finishedAt = nowMs)
                            coordinator.cancelRunningTask(id = it.id)
                        }
                    }

                    ExistingTaskPolicy.APPEND -> {
                        val leaves = dao.getLeavesByName(name = name)
                        if (leaves.isNotEmpty()) {
                            insertGraph(graph = graph, uniqueName = name, attachToParentIds = leaves.map { it.id })
                            coordinator.sweepChainRecovery()
                            wakeScheduler?.scheduleNextWake()
                            shouldRun = true
                            return@withLock
                        }
                    }

                    ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                        val leaves = dao.getLeavesByName(name = name)
                        val hasBrokenLeaf =
                            leaves.any { it.state == TaskState.FAILED || it.state == TaskState.CANCELLED }
                        if (leaves.isNotEmpty() && !hasBrokenLeaf) {
                            insertGraph(graph = graph, uniqueName = name, attachToParentIds = leaves.map { it.id })
                            coordinator.sweepChainRecovery()
                            wakeScheduler?.scheduleNextWake()
                            shouldRun = true
                            return@withLock
                        } else if (hasBrokenLeaf) {
                            active.forEach {
                                dao.cancelTaskIfActive(id = it.id, finishedAt = nowMs)
                                coordinator.cancelRunningTask(id = it.id)
                            }
                        }
                    }
                }

                dao.detachName(name = name)
                insertGraph(graph = graph, uniqueName = name)
                wakeScheduler?.scheduleNextWake()
                shouldRun = true
            }
            if (shouldRun) {
                coordinator.runPendingTasks()
            }
        }
    }

    private suspend fun insertGraph(
        graph: TaskGraph,
        uniqueName: String?,
        attachToParentIds: List<String> = emptyList(),
    ) {
        val nowMs = clock.now().toEpochMilliseconds()
        val orderedTasks = graph.topologicalOrder()
        val childIdsInGraph = graph.edges.mapTo(HashSet()) { it.childTaskId }
        val rootTasks = orderedTasks.filter { it.id !in childIdsInGraph }

        val tasks =
            orderedTasks.map { req ->
                req.toEntity(
                    scheduledAt = nowMs + req.initialDelay.inWholeMilliseconds,
                    uniqueName = uniqueName,
                )
            }
        val tags =
            orderedTasks.flatMap { req ->
                req.tags.map { tag -> TaskTagEntity(taskId = req.id, tag = tag) }
            }
        val graphEdges =
            graph.edges.map { edge ->
                TaskDependencyEntity(
                    parentTaskId = edge.parentTaskId,
                    childTaskId = edge.childTaskId,
                    chainFailurePolicy = edge.failurePolicy,
                )
            }
        val bridgeEdges =
            if (attachToParentIds.isEmpty()) {
                emptyList()
            } else {
                attachToParentIds.flatMap { parentId ->
                    rootTasks.map { root ->
                        TaskDependencyEntity(
                            parentTaskId = parentId,
                            childTaskId = root.id,
                            chainFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                        )
                    }
                }
            }
        db.taskDao().insertChain(tasks = tasks, tags = tags, dependencies = graphEdges + bridgeEdges)
        orderedTasks.forEach { onEnqueued?.invoke(it) }
    }

    private suspend fun insertUnique(
        request: TaskRequest,
        name: String,
    ) {
        db.taskDao().insertTaskWithTags(
            task =
                request.toEntity(
                    scheduledAt =
                        clock
                            .now()
                            .toEpochMilliseconds() + request.initialDelay.inWholeMilliseconds,
                    uniqueName = name,
                ),
            tags = request.tags.map { TaskTagEntity(taskId = request.id, tag = it) },
        )
    }

    private suspend fun insertWithDependencies(
        request: TaskRequest,
        uniqueName: String,
        parentIds: List<String>,
    ) {
        val task =
            request.toEntity(
                scheduledAt = clock.now().toEpochMilliseconds() + request.initialDelay.inWholeMilliseconds,
                uniqueName = uniqueName,
            )

        val tags = request.tags.map { TaskTagEntity(taskId = request.id, tag = it) }

        val dependencies =
            parentIds.map { parentId ->
                TaskDependencyEntity(
                    parentTaskId = parentId,
                    childTaskId = request.id,
                    chainFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                )
            }

        db.taskDao().insertChain(tasks = listOf(task), tags = tags, dependencies = dependencies)
    }

    private companion object {
        val ACTIVE_STATES = listOf(TaskState.ENQUEUED, TaskState.RUNNING, TaskState.RETRYING)
    }
}
