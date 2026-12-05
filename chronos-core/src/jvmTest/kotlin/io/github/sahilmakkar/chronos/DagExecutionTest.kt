package io.github.sahilmakkar.chronos

import io.github.sahilmakkar.chronos.storage.TaskDependencyEntity
import io.github.sahilmakkar.chronos.storage.mapper.toEntity
import io.github.sahilmakkar.chronos.task.TaskContinuation
import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.buildTaskGraph
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy
import io.github.sahilmakkar.chronos.task.policy.ExistingTaskPolicy
import io.github.sahilmakkar.chronos.task.policy.InputMerger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class DagExecutionTest {
    private lateinit var h: TestHarness

    @BeforeTest
    fun setUp() {
        h = TestHarness()
    }

    @AfterTest
    fun tearDown() =
        runBlocking {
            h.close()
        }

    @Test
    fun `diamond graph executes A then B and C concurrently then D`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d = h.request()

            h.executor.script = { entity ->
                if (entity.id == b.id || entity.id == c.id) {
                    delay(50)
                }
                TaskResult.Success()
            }

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    add(d, dependsOn = listOf(b, c))
                }

            h.enqueue(graph)
            h.runPendingTasks()

            assertEquals(4, h.executor.executed.size)
            assertEquals(a.id, h.executor.executed.first())
            assertEquals(d.id, h.executor.executed.last())
            assertEquals(setOf(b.id, c.id), h.executor.executed.subList(1, 3).toSet())
            assertTrue(
                h.executor.peakConcurrency.get() >= 2,
                "Expected B and C to execute concurrently, peakConcurrency=${h.executor.peakConcurrency.get()}",
            )

            val dao = h.db.taskDao()
            assertEquals(TaskState.SUCCEEDED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(c.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(d.id)?.state)
        }

    @Test
    fun `InputMerger Overwriting merges parent outputs and lets child taskData take precedence`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d =
                h.request(
                    inputMerger = InputMerger.Overwriting,
                    inputData = taskDataOf("overrideMe" to "fromChild", "dOnly" to true),
                )

            h.executor.script = { entity ->
                when (entity.id) {
                    b.id ->
                        TaskResult.Success(
                            outputData = taskDataOf("shared" to "fromB", "bKey" to 1, "overrideMe" to "fromB"),
                        )

                    c.id ->
                        TaskResult.Success(
                            outputData = taskDataOf("shared" to "fromC", "cKey" to 2, "overrideMe" to "fromC"),
                        )

                    else -> TaskResult.Success()
                }
            }

            val graph =
                TaskContinuation
                    .start(a)
                    .then(listOf(b, c))
                    .then(d)
                    .toTaskGraph()

            h.enqueue(graph)
            h.runPendingTasks()

            val dInput = h.executor.recordedInputs[d.id]
            assertNotNull(dInput)

            // TaskCoordinator sorts dependencies by parentTaskId before merging
            val expectedShared = if (b.id > c.id) "fromB" else "fromC"
            assertEquals(expectedShared, dInput.getString("shared"))
            assertEquals(1, dInput.getInt("bKey", -1))
            assertEquals(2, dInput.getInt("cKey", -1))
            assertEquals("fromChild", dInput.getString("overrideMe"))
            assertTrue(dInput.getBoolean("dOnly", false))
        }

    @Test
    fun `InputMerger ArrayCreating collects colliding parent keys into a list`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d =
                h.request(
                    inputMerger = InputMerger.ArrayCreating,
                    inputData = taskDataOf("dStatic" to 42),
                )

            h.executor.script = { entity ->
                when (entity.id) {
                    b.id -> TaskResult.Success(outputData = taskDataOf("item" to "bVal", "bOnly" to "yes"))
                    c.id -> TaskResult.Success(outputData = taskDataOf("item" to "cVal", "cOnly" to "yes"))
                    else -> TaskResult.Success()
                }
            }

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    add(d, dependsOn = listOf(b, c))
                }

            h.enqueue(graph)
            h.runPendingTasks()

            val dInput = h.executor.recordedInputs[d.id]
            assertNotNull(dInput)

            val expectedOrderedItems =
                listOf(b.id to "bVal", c.id to "cVal")
                    .sortedBy { it.first }
                    .map { it.second }
            assertEquals(expectedOrderedItems, dInput.getStringList("item"))
            assertEquals("yes", dInput.getString("bOnly"))
            assertEquals("yes", dInput.getString("cOnly"))
            assertEquals(42, dInput.getInt("dStatic", -1))
        }

    @Test
    fun `fan-in STOP_ON_FAILURE prevents D from running and marks D FAILED`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d = h.request()

            h.executor.script = { entity ->
                if (entity.id == b.id) {
                    TaskResult.Failure(outputData = taskDataOf("error" to "B failed"))
                } else {
                    TaskResult.Success()
                }
            }

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    add(d, dependsOn = listOf(b, c), onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
                }

            h.enqueue(graph)
            h.runPendingTasks()

            assertFalse(d.id in h.executor.executed)
            val dao = h.db.taskDao()
            assertEquals(TaskState.SUCCEEDED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.FAILED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(c.id)?.state)
            assertEquals(TaskState.FAILED, dao.getTask(d.id)?.state)
        }

    @Test
    fun `fan-in CONTINUE_ON_FAILURE runs D after sibling finishes without merging failed parent output`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d = h.request(inputData = taskDataOf("dOwn" to "keep"))

            h.executor.script = { entity ->
                when (entity.id) {
                    b.id -> TaskResult.Failure(outputData = taskDataOf("error" to "boom", "secret" to "bad"))
                    c.id -> TaskResult.Success(outputData = taskDataOf("ok" to "yes"))
                    else -> TaskResult.Success()
                }
            }

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    add(d, dependsOn = listOf(b, c), onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
                }

            h.enqueue(graph)
            h.runPendingTasks()

            assertTrue(d.id in h.executor.executed)
            val dao = h.db.taskDao()
            assertEquals(TaskState.FAILED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(c.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(d.id)?.state)

            val dInput = h.executor.recordedInputs[d.id]
            assertNotNull(dInput)
            assertNull(dInput.getString("error"))
            assertNull(dInput.getString("secret"))
            assertEquals("yes", dInput.getString("ok"))
            assertEquals("keep", dInput.getString("dOwn"))
        }

    @Test
    fun `fan-in mixed policies stops D when STOP_ON_FAILURE parent fails`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d = h.request()

            h.executor.script = { entity ->
                if (entity.id == b.id) TaskResult.Failure() else TaskResult.Success()
            }

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    addEdge(parent = b, child = d, onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
                    addEdge(parent = c, child = d, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
                }

            h.enqueue(graph)
            h.runPendingTasks()

            assertFalse(d.id in h.executor.executed)
            assertEquals(TaskState.SUCCEEDED, h.db.taskDao().getTask(c.id)?.state)
            assertEquals(TaskState.FAILED, h.db.taskDao().getTask(d.id)?.state)
        }

    @Test
    fun `child initialDelay is preserved after parent completes and sweepChainRecovery runs`() =
        runTest {
            val a = h.request()
            val b = h.request(initialDelay = 10.seconds)

            h.enqueueChain(a, b)
            h.runPendingTasks()

            assertEquals(listOf(a.id), h.executor.executed)
            val dao = h.db.taskDao()
            assertEquals(TaskState.SUCCEEDED, dao.getTask(a.id)?.state)

            val bBeforeDelay = dao.getTask(b.id)
            assertNotNull(bBeforeDelay)
            assertEquals(TaskState.ENQUEUED, bBeforeDelay.state)
            assertEquals(11_000L, bBeforeDelay.scheduledAt)

            // Explicit sweepChainRecovery() at t = 1000ms must not clear B's scheduledAt
            h.coordinator.sweepChainRecovery()
            h.runPendingTasks()
            assertEquals(listOf(a.id), h.executor.executed)
            assertEquals(11_000L, dao.getTask(b.id)?.scheduledAt)

            // Advance virtual clock by 10_000ms -> B becomes due and runs
            h.clock.advance(10_000L)
            h.runPendingTasks()

            assertEquals(listOf(a.id, b.id), h.executor.executed)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(b.id)?.state)
        }

    @Test
    fun `ExistingTaskPolicy APPEND attaches dependencies from all leaves under unique name`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()
            val d = h.request()

            val nowMs = h.clock.nowMs
            val dao = h.db.taskDao()
            dao.insertChain(
                tasks =
                    listOf(
                        a.toEntity(scheduledAt = nowMs, uniqueName = "batch"),
                        b.toEntity(scheduledAt = nowMs, uniqueName = "batch"),
                        c.toEntity(scheduledAt = nowMs, uniqueName = "batch"),
                    ),
                tags = emptyList(),
                dependencies =
                    listOf(
                        TaskDependencyEntity(
                            parentTaskId = a.id,
                            childTaskId = b.id,
                            chainFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                        ),
                        TaskDependencyEntity(
                            parentTaskId = a.id,
                            childTaskId = c.id,
                            chainFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                        ),
                    ),
            )

            var cAttempts = 0
            h.executor.script = { entity ->
                if (entity.id == c.id) {
                    cAttempts++
                    if (cAttempts == 1) TaskResult.Retry else TaskResult.Success()
                } else {
                    TaskResult.Success()
                }
            }

            h.enqueueTask("batch", ExistingTaskPolicy.APPEND, d)

            val dDeps = dao.getDependenciesForChild(d.id)
            assertEquals(setOf(b.id, c.id), dDeps.map { it.parentTaskId }.toSet())

            h.runPendingTasks()

            // A and B succeeded, C is waiting for retry, so D must NOT have run yet
            assertEquals(TaskState.SUCCEEDED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.RETRYING, dao.getTask(c.id)?.state)
            assertEquals(TaskState.ENQUEUED, dao.getTask(d.id)?.state)
            assertFalse(d.id in h.executor.executed)

            // Advance clock past C's backoff delay -> C succeeds -> D runs and succeeds
            h.clock.advance(60_000L)
            h.runPendingTasks()

            assertEquals(TaskState.SUCCEEDED, dao.getTask(c.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(d.id)?.state)
            assertEquals(d.id, h.executor.executed.last())
        }

    @Test
    fun `diamond cancellation on root cascades across converging edges`() =
        runTest {
            val a = h.request(initialDelay = 1.hours)
            val b = h.request()
            val c = h.request()
            val d = h.request()

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    add(d, dependsOn = listOf(b, c))
                }

            h.enqueue(graph)
            h.cancelTaskById(a.id)
            h.clock.advance(3_600_000L)
            h.runPendingTasks()

            assertEquals(emptyList(), h.executor.executed)
            val dao = h.db.taskDao()
            assertEquals(TaskState.CANCELLED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.CANCELLED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.CANCELLED, dao.getTask(c.id)?.state)
            assertEquals(TaskState.CANCELLED, dao.getTask(d.id)?.state)
        }

    @Test
    fun `diamond cancellation on single branch cancels join while sibling branch runs`() =
        runTest {
            val a = h.request(initialDelay = 1.hours)
            val b = h.request()
            val c = h.request()
            val d = h.request()

            val graph =
                buildTaskGraph {
                    add(a)
                    add(b, dependsOn = listOf(a))
                    add(c, dependsOn = listOf(a))
                    add(d, dependsOn = listOf(b, c))
                }

            h.enqueue(graph)
            h.cancelTaskById(b.id)

            val dao = h.db.taskDao()
            assertEquals(TaskState.CANCELLED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.CANCELLED, dao.getTask(d.id)?.state)
            assertEquals(TaskState.ENQUEUED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.ENQUEUED, dao.getTask(c.id)?.state)

            h.clock.advance(3_600_000L)
            h.runPendingTasks()

            assertEquals(listOf(a.id, c.id), h.executor.executed)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.SUCCEEDED, dao.getTask(c.id)?.state)
            assertEquals(TaskState.CANCELLED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.CANCELLED, dao.getTask(d.id)?.state)
        }

    @Test
    fun `multi-hop STOP_ON_FAILURE marks both B and C FAILED in sweepChainRecovery`() =
        runTest {
            val a = h.request()
            val b = h.request()
            val c = h.request()

            h.executor.script = { entity ->
                if (entity.id == a.id) TaskResult.Failure() else TaskResult.Success()
            }

            h.enqueueChain(a, b, c, failurePolicy = DependentTaskPolicy.STOP_ON_FAILURE)
            h.runPendingTasks()

            assertEquals(listOf(a.id), h.executor.executed)
            val dao = h.db.taskDao()
            assertEquals(TaskState.FAILED, dao.getTask(a.id)?.state)
            assertEquals(TaskState.FAILED, dao.getTask(b.id)?.state)
            assertEquals(TaskState.FAILED, dao.getTask(c.id)?.state)

            // Also verify sweepChainRecovery() propagates multi-hop failure when A is FAILED in DB
            val x = h.request()
            val y = h.request()
            val z = h.request()
            val nowMs = h.clock.nowMs
            dao.insertChain(
                tasks =
                    listOf(
                        x.toEntity(scheduledAt = nowMs).copy(state = TaskState.FAILED),
                        y.toEntity(scheduledAt = nowMs),
                        z.toEntity(scheduledAt = nowMs),
                    ),
                tags = emptyList(),
                dependencies =
                    listOf(
                        TaskDependencyEntity(x.id, y.id, DependentTaskPolicy.STOP_ON_FAILURE),
                        TaskDependencyEntity(y.id, z.id, DependentTaskPolicy.STOP_ON_FAILURE),
                    ),
            )

            h.coordinator.sweepChainRecovery()

            assertEquals(TaskState.FAILED, dao.getTask(y.id)?.state)
            assertEquals(TaskState.FAILED, dao.getTask(z.id)?.state)
        }
}
