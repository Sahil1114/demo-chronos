package io.github.sahilmakkar.chronos.task

import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import io.github.sahilmakkar.chronos.task.request.TaskRequest

/**
 * Validated Directed Acyclic Graph (DAG) of [TaskRequest] nodes and [TaskDependencyEdge] dependencies.
 *
 * Enforces structural integrity and acyclicity on construction via [DagValidator.validate], supporting
 * arbitrary fan-out, fan-in, diamond, and disconnected multi-root topologies.
 *
 * ### Example:
 * ```kotlin
 * val graph = buildTaskGraph {
 *     add(fetchConfig)
 *     add(fetchUser, dependsOn = listOf(fetchConfig))
 *     add(fetchFeed, dependsOn = listOf(fetchConfig))
 *     add(renderHome, dependsOn = listOf(fetchUser, fetchFeed))
 * }
 * chronos.enqueue(graph)
 * ```
 *
 * @property tasks All task nodes in this graph.
 * @property edges Directed parent-to-child dependency edges between tasks in [tasks].
 * @throws IllegalArgumentException if duplicate task IDs exist or edges reference unknown tasks.
 * @throws CyclicDependencyException if a cycle or self-loop is detected.
 * @see buildTaskGraph
 * @see TaskContinuation
 */
public class TaskGraph(
    tasks: List<TaskRequest>,
    edges: List<TaskDependencyEdge> = emptyList(),
) {
    public val tasks: List<TaskRequest> = tasks.toList()
    public val edges: List<TaskDependencyEdge> = edges.toList()

    init {
        DagValidator.validate(tasks = this.tasks, edges = this.edges)
    }

    /**
     * Returns `true` if this graph contains no tasks.
     */
    public fun isEmpty(): Boolean = tasks.isEmpty()

    /**
     * Returns all tasks ordered in a valid topological execution order respecting [edges].
     */
    public fun topologicalOrder(): List<TaskRequest> =
        DagValidator.topologicalSort(tasks = tasks, edges = edges)
}

/**
 * Mutable DSL builder for constructing a validated [TaskGraph].
 *
 * @see buildTaskGraph
 */
public class TaskGraphBuilder {
    private val tasks: LinkedHashMap<String, TaskRequest> = LinkedHashMap()
    private val edges: MutableList<TaskDependencyEdge> = mutableListOf()
    private val edgePolicies: MutableMap<Pair<String, String>, DependentTaskPolicy> = HashMap()

    /**
     * Adds [request] to the graph and optionally wires dependency edges from each parent in [dependsOn].
     *
     * Any parent in [dependsOn] not yet registered in the builder is automatically registered.
     *
     * @param request The task request node to add.
     * @param dependsOn Upstream parent tasks that must complete before [request] runs.
     * @param onFailure Failure propagation policy applied to each edge created from [dependsOn].
     * @return The added [request] for convenient variable chaining.
     * @throws IllegalArgumentException if a different [TaskRequest] instance with the same ID was already added,
     *   or if an existing edge between the same pair has a conflicting failure policy.
     */
    public fun add(
        request: TaskRequest,
        dependsOn: List<TaskRequest> = emptyList(),
        onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
    ): TaskRequest {
        registerNode(request)
        for (parent in dependsOn) {
            addEdge(parent = parent, child = request, onFailure = onFailure)
        }
        return request
    }

    /**
     * Adds a directed dependency edge from [parent] to [child].
     *
     * Both [parent] and [child] are registered in the graph if not already present.
     *
     * @param parent Upstream parent task request.
     * @param child Downstream dependent child task request.
     * @param onFailure Failure propagation policy applied when [parent] fails.
     * @throws IllegalArgumentException if a conflicting [TaskRequest] shares an ID or a conflicting edge policy exists.
     */
    public fun addEdge(
        parent: TaskRequest,
        child: TaskRequest,
        onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
    ) {
        registerNode(parent)
        registerNode(child)
        val key = parent.id to child.id
        val existingPolicy = edgePolicies[key]
        if (existingPolicy != null) {
            require(value = existingPolicy == onFailure) {
                "Conflicting failure policies for edge '${parent.id}' -> '${child.id}': $existingPolicy vs $onFailure."
            }
            return
        }
        edgePolicies[key] = onFailure
        edges.add(
            TaskDependencyEdge(
                parentTaskId = parent.id,
                childTaskId = child.id,
                failurePolicy = onFailure,
            ),
        )
    }

    private fun registerNode(request: TaskRequest) {
        val existing = tasks[request.id]
        if (existing != null) {
            require(value = existing === request) {
                "Conflicting TaskRequest instances with duplicate id '${request.id}'."
            }
            return
        }
        tasks[request.id] = request
    }

    /**
     * Builds and validates the resulting [TaskGraph].
     *
     * @throws CyclicDependencyException if the configured edges introduce a cycle or self-loop.
     */
    public fun build(): TaskGraph = TaskGraph(
        tasks = tasks.values.toList(),
        edges = edges.toList(),
    )
}

/**
 * Constructs a validated [TaskGraph] using the [TaskGraphBuilder] DSL.
 *
 * @param block Builder configuration block defining tasks and dependency edges.
 * @return A validated [TaskGraph].
 * @throws CyclicDependencyException if a cycle or self-loop is present.
 */
public fun buildTaskGraph(block: TaskGraphBuilder.() -> Unit): TaskGraph =
    TaskGraphBuilder().apply(block).build()
