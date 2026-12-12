package io.github.sahilmakkar.chronos.port

import io.github.sahilmakkar.chronos.task.TaskGraph
import io.github.sahilmakkar.chronos.task.policy.ExistingTaskPolicy
import io.github.sahilmakkar.chronos.task.request.OneTimeTaskRequest
import io.github.sahilmakkar.chronos.task.request.PeriodicTaskRequest

/**
 * Internal port for persisting and scheduling task requests.
 */
internal interface TaskEnqueuer {
    fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    )

    fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    )

    fun enqueue(graph: TaskGraph)

    fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    )

    suspend fun awaitPendingMutations() {}
}
