package io.github.sahilmakkar.chronos

import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.TaskState
import io.github.sahilmakkar.chronos.task.model.TaskData
import io.github.sahilmakkar.chronos.task.model.TaskInfo
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.task.policy.ExistingTaskPolicy
import io.github.sahilmakkar.chronos.task.request.OneTimeTaskRequest
import io.github.sahilmakkar.chronos.task.request.oneTimeTaskRequest
import io.github.sahilmakkar.chronos.task.request.withInputData
import io.github.sahilmakkar.chronos.worker.ChronosWorkers
import io.github.sahilmakkar.chronos.worker.TaskWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class JvmChronosTest {
    private lateinit var chronos: Chronos

    class SuccessWorker(
        data: TaskData,
    ) : TaskWorker(inputData = data) {
        override suspend fun doWork(): TaskResult = TaskResult.Success(outputData = taskDataOf("ok" to true))
    }

    @BeforeTest
    fun setUp() {
        ChronosWorkers.reset()
        cleanDbFiles()
        ChronosWorkers.register(className = "io.github.sahilmakkar.chronos.JvmChronosTest.SuccessWorker") {
            SuccessWorker(data = it)
        }
        chronos = Chronos.initialize(support = PlatformSupport())
    }

    @AfterTest
    fun tearDown() {
        Chronos.shutdown()
        ChronosWorkers.reset()
        cleanDbFiles()
    }

    private fun cleanDbFiles() {
        val home = System.getProperty("user.home")
        File(home, ".chronos/chronos_work.db").delete()
        File(home, ".chronos/chronos_work.db-wal").delete()
        File(home, ".chronos/chronos_work.db-shm").delete()
    }

    private suspend fun awaitState(
        id: String,
        state: TaskState,
        timeoutMs: Long = 5000,
    ): TaskInfo {
        val info =
            withTimeoutOrNull(timeoutMs.milliseconds) {
                chronos.observeTask(id).first { it?.state == state }
            }
        if (info == null) {
            val current = chronos.observeTask(id).first()
            fail("Timed out waiting for task $id to reach state $state. Current state: ${current?.state}")
        }
        return info
    }

    @Test
    fun testOneTimeTaskSuccess(): Unit =
        runBlocking {
            val req = OneTimeTaskRequest.Builder(workerClass = SuccessWorker::class).build()
            chronos.enqueueTask(name = "success_test", policy = ExistingTaskPolicy.REPLACE, request = req)

            val info = awaitState(req.id, TaskState.SUCCEEDED)
            assertNotNull(info)
            assertEquals(true, info.outputData.getBoolean("ok", false))
        }

    @Test
    fun testUniqueWorkPolicyKeep(): Unit =
        runBlocking {
            val req1 =
                OneTimeTaskRequest
                    .Builder(workerClass = SuccessWorker::class)
                    .setInitialDelay(10.minutes)
                    .build()
            val req2 = OneTimeTaskRequest.Builder(workerClass = SuccessWorker::class).build()

            chronos.enqueueTask(
                name = "unique_job",
                policy = ExistingTaskPolicy.KEEP,
                request = req1,
            )
            awaitState(id = req1.id, state = TaskState.ENQUEUED)

            chronos.enqueueTask(
                name = "unique_job",
                policy = ExistingTaskPolicy.KEEP,
                request = req2,
            )

            kotlinx.coroutines.delay(200)
            val info2 = chronos.observeTask(req2.id).first()
            assertNull(actual = info2)
        }

    @Test
    fun testWorkChainExecution(): Unit =
        runBlocking {
            val req1 = OneTimeTaskRequest.Builder(SuccessWorker::class).build()
            val req2 = OneTimeTaskRequest.Builder(SuccessWorker::class).build()

            val chain = chronos.beginWith(req1).then(req2)
            chronos.enqueue(chain)

            awaitState(req1.id, TaskState.SUCCEEDED)
            awaitState(req2.id, TaskState.SUCCEEDED)
        }

    @Test
    fun testTagBasedCancellation(): Unit =
        runBlocking {
            val req =
                OneTimeTaskRequest
                    .Builder(SuccessWorker::class)
                    .setInitialDelay(10.minutes)
                    .addTag("smoke-tag")
                    .build()

            chronos.enqueueTask(name = "smoke_tag_test", policy = ExistingTaskPolicy.REPLACE, request = req)
            awaitState(req.id, TaskState.ENQUEUED)

            chronos.cancelTaskByTag("smoke-tag")
            awaitState(req.id, TaskState.CANCELLED)
        }

    class OutputProducerWorker(
        data: TaskData,
    ) : TaskWorker(inputData = data) {
        override suspend fun doWork(): TaskResult =
            TaskResult.Success(outputData = taskDataOf("token" to "abc-123", "count" to 5))
    }

    class OutputConsumerWorker(
        data: TaskData,
    ) : TaskWorker(inputData = data) {
        override suspend fun doWork(): TaskResult {
            val token = inputData.getString("token") ?: "missing"
            val count = inputData.getInt("count", 0)
            val bonus = inputData.getInt("bonus", 0)
            return TaskResult.Success(outputData = taskDataOf("combined" to "$token:${count + bonus}"))
        }
    }

    class ZeroArgCleanupWorker : TaskWorker() {
        override suspend fun doWork(): TaskResult = TaskResult.Success(outputData = taskDataOf("cleaned" to true))
    }

    class TimeoutStopWorker(
        data: TaskData,
    ) : TaskWorker(inputData = data) {
        override suspend fun doWork(): TaskResult {
            kotlinx.coroutines.delay(5000)
            return TaskResult.Success()
        }

        override suspend fun onStopped(reason: io.github.sahilmakkar.chronos.worker.StopReason) {
            lastStopReason = reason
        }

        companion object {
            @Volatile
            var lastStopReason: io.github.sahilmakkar.chronos.worker.StopReason? = null
        }
    }

    @Test
    fun testTaskGraphAndChainOutputMergingAndQueriesAndPruning(): Unit =
        runBlocking {
            ChronosWorkers.register(OutputProducerWorker::class.qualifiedName!!) { OutputProducerWorker(it) }
            ChronosWorkers.register(OutputConsumerWorker::class.qualifiedName!!) { OutputConsumerWorker(it) }
            ChronosWorkers.register(ZeroArgCleanupWorker::class.qualifiedName!!) { ZeroArgCleanupWorker() }

            val p1 = oneTimeTaskRequest<OutputProducerWorker> {
                addTag("dag-tag")
            }
            val c1 = oneTimeTaskRequest<OutputConsumerWorker> {
                withInputData { put("bonus", 10) }
                addTag("dag-tag")
            }
            val cleanup = oneTimeTaskRequest<ZeroArgCleanupWorker> {
                addTag("dag-tag")
            }

            chronos.enqueue(chronos.beginWith(listOf(p1)).then(c1).then(cleanup))

            val terminalC1 = chronos.awaitTask(c1.id)
            assertNotNull(terminalC1)
            assertEquals(TaskState.SUCCEEDED, terminalC1.state)
            assertEquals("abc-123:15", terminalC1.outputData.getString("combined"))
            assertEquals(setOf("dag-tag"), terminalC1.tags)

            val terminalCleanup = chronos.awaitTask(cleanup.id)
            assertEquals(true, terminalCleanup?.outputData?.getBoolean("cleaned", false))

            val byTag = chronos.getTasksByTag("dag-tag")
            assertEquals(3, byTag.size)

            val fetched = chronos.getTask(c1.id)
            assertEquals(TaskState.SUCCEEDED, fetched?.state)

            val pruned = chronos.pruneFinishedTasks()
            assertEquals(3, pruned)
            assertNull(chronos.getTask(c1.id))
        }

    @Test
    fun testCancelAndObserveByNameAndTimeoutOnStopped(): Unit =
        runBlocking {
            TimeoutStopWorker.lastStopReason = null
            ChronosWorkers.register(TimeoutStopWorker::class.qualifiedName!!) { TimeoutStopWorker(it) }

            val delayed =
                io.github.sahilmakkar.chronos.task.request.oneTimeTaskRequest<SuccessWorker> {
                    setInitialDelay(10.minutes)
                }
            chronos.enqueueTask("named_job", ExistingTaskPolicy.REPLACE, delayed)

            withTimeoutOrNull(5000) {
                chronos.observeTasksByName("named_job").first { it.isNotEmpty() }
            } ?: fail("Timed out waiting for named_job")

            assertEquals(1, chronos.getTasksByName("named_job").size)
            chronos.cancelTaskByName("named_job")

            val cancelled = awaitState(delayed.id, TaskState.CANCELLED)
            assertEquals("named_job", cancelled.uniqueName)

            val timeoutReq =
                io.github.sahilmakkar.chronos.task.request.oneTimeTaskRequest<TimeoutStopWorker> {
                    setTimeout(50.milliseconds)
                }
            chronos.enqueueTask("timeout_job", ExistingTaskPolicy.REPLACE, timeoutReq)
            val failed = awaitState(timeoutReq.id, TaskState.FAILED)
            assertEquals("Task timed out after 50ms", failed.errorMessage)
            assertEquals(io.github.sahilmakkar.chronos.worker.StopReason.TIMEOUT, TimeoutStopWorker.lastStopReason)
        }
}
