package io.github.sahilmakkar.chronos.task

import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import io.github.sahilmakkar.chronos.task.request.TaskRequest

/**
 * Immutable fluent builder for WorkManager-style DAG continuations supporting fan-out, fan-in,
 * and branch combination.
 *
 * Each [TaskContinuation] tracks all accumulated tasks, dependency edges, and the current frontier
 * of leaf tasks. Calling [then] connects every current leaf task to each newly appended task,
 * advancing the leaf frontier. Calling [combine] merges multiple independent continuations so a
 * subsequent [then] waits on all combined branches (fan-in).
 *
 * ### Example:
 * ```kotlin
 * val left = chronos.beginWith(fetchA).then(parseA)
 * val right = chronos.beginWith(fetchB).then(parseB)
 * val graph = TaskContinuation.combine(listOf(left, right))
 *     .then(mergeAll)
 *     .toTaskGraph()
 * chronos.enqueue(graph)
 * ```
 *
 * @property leafTasks Current terminal frontier of tasks that future [then] steps will depend on.
 * @see TaskGraph
 * @see TaskChain
 * @see io.github.sahilmakkar.chronos.Chronos.beginWith
 */
public class TaskContinuation internal constructor(
    private val tasks: List<TaskRequest>,
    private val edges: List<TaskDependencyEdge>,
    public val leafTasks: List<TaskRequest>,
    private val defaultFailurePolicy: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
) {
    /**
     * Appends a single task depending on all current [leafTasks].
     *
     * @param request Downstream task request to execute once all current leaf tasks complete.
     * @param onFailure Failure propagation policy for the newly created dependency edges.
     * @return A new [TaskContinuation] whose [leafTasks] is `[request]`.
     */
    public fun then(
        request: TaskRequest,
        onFailure: DependentTaskPolicy = defaultFailurePolicy,
    ): TaskContinuation = then(requests = listOf(request), onFailure = onFailure)

    /**
     * Appends a parallel batch of tasks, each depending on all current [leafTasks] (fan-out / barrier).
     *
     * @param requests Downstream task requests to execute in parallel after current leaf tasks complete.
     * @param onFailure Failure propagation policy for the newly created dependency edges.
     * @return A new [TaskContinuation] whose [leafTasks] is [requests].
     */
    public fun then(
        requests: List<TaskRequest>,
        onFailure: DependentTaskPolicy = defaultFailurePolicy,
    ): TaskContinuation {
        if (requests.isEmpty()) return this
        val mergedTasks = mergeTasks(tasks, requests)
        val newEdges = ArrayList<TaskDependencyEdge>(leafTasks.size * requests.size)
        for (parent in leafTasks) {
            for (child in requests) {
                newEdges.add(
                    TaskDependencyEdge(
                        parentTaskId = parent.id,
                        childTaskId = child.id,
                        failurePolicy = onFailure,
                    ),
                )
            }
        }
        return TaskContinuation(
            tasks = mergedTasks,
            edges = mergeEdges(edges, newEdges),
            leafTasks = requests.distinctBy { it.id },
            defaultFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
        )
    }

    /**
     * Materializes and validates this continuation as a [TaskGraph].
     *
     * @throws CyclicDependencyException if the continuation contains a cycle or self-loop.
     */
    public fun toTaskGraph(): TaskGraph = TaskGraph(tasks = tasks, edges = edges)

    public companion object {
        /**
         * Begins a new [TaskContinuation] with a single root task.
         */
        public fun start(request: TaskRequest): TaskContinuation =
            start(requests = listOf(request))

        /**
         * Begins a new [TaskContinuation] with multiple parallel root tasks.
         */
        public fun start(requests: List<TaskRequest>): TaskContinuation {
            val distinct = mergeTasks(emptyList(), requests)
            return TaskContinuation(
                tasks = distinct,
                edges = emptyList(),
                leafTasks = distinct,
            )
        }

        /**
         * Combines multiple [TaskContinuation] branches into a single continuation whose [leafTasks]
         * is the union of all branches' leaves, ready for fan-in via [then].
         *
         * Shared ancestor tasks and identical edges across branches are deduplicated by task ID.
         *
         * @param continuations Branches to combine.
         * @param onFailure Default failure propagation policy applied to the next [then] step
         *   unless explicitly overridden on that [then] call.
         * @return Combined [TaskContinuation].
         */
        public fun combine(
            continuations: List<TaskContinuation>,
            onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
        ): TaskContinuation {
            var allTasks = emptyList<TaskRequest>()
            var allEdges = emptyList<TaskDependencyEdge>()
            var allLeaves = emptyList<TaskRequest>()

            for (continuation in continuations) {
                allTasks = mergeTasks(allTasks, continuation.tasks)
                allEdges = mergeEdges(allEdges, continuation.edges)
                allLeaves = mergeTasks(allLeaves, continuation.leafTasks)
            }

            return TaskContinuation(
                tasks = allTasks,
                edges = allEdges,
                leafTasks = allLeaves,
                defaultFailurePolicy = onFailure,
            )
        }

        private fun mergeTasks(
            existing: List<TaskRequest>,
            incoming: List<TaskRequest>,
        ): List<TaskRequest> {
            val byId = LinkedHashMap<String, TaskRequest>(existing.size + incoming.size)
            for (task in existing) {
                byId[task.id] = task
            }
            for (task in incoming) {
                val prev = byId[task.id]
                if (prev != null) {
                    require(value = prev === task) {
                        "Conflicting TaskRequest instances with duplicate id '${task.id}'."
                    }
                } else {
                    byId[task.id] = task
                }
            }
            return byId.values.toList()
        }

        private fun mergeEdges(
            existing: List<TaskDependencyEdge>,
            incoming: List<TaskDependencyEdge>,
        ): List<TaskDependencyEdge> {
            val byPair = LinkedHashMap<Pair<String, String>, TaskDependencyEdge>(existing.size + incoming.size)
            for (edge in existing) {
                byPair[edge.parentTaskId to edge.childTaskId] = edge
            }
            for (edge in incoming) {
                val key = edge.parentTaskId to edge.childTaskId
                val prev = byPair[key]
                if (prev != null) {
                    require(value = prev.failurePolicy == edge.failurePolicy) {
                        "Conflicting failure policies for edge '${edge.parentTaskId}' -> '${edge.childTaskId}': ${prev.failurePolicy} vs ${edge.failurePolicy}."
                    }
                } else {
                    byPair[key] = edge
                }
            }
            return byPair.values.toList()
        }
    }
}
