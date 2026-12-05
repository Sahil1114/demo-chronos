package io.github.sahilmakkar.chronos.sample

import io.github.sahilmakkar.chronos.registerGeneratedWorkers
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.worker.ChronosWorkers
import io.github.sahilmakkar.chronos.worker.WorkerRegistry
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkerProcessorSampleTest {
    @Test
    fun testGeneratedWorkersContainsAllAnnotatedWorkersAcrossFiles() {
        registerSampleWorkers()
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.sahilmakkar.chronos.sample.SampleSuccessWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.sahilmakkar.chronos.sample.SampleFailureWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.sahilmakkar.chronos.sample.SampleRetryWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.sahilmakkar.chronos.sample.SampleAdditionalWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.sahilmakkar.chronos.sample.SampleZeroArgWorker"))

        val registry =
            WorkerRegistry().apply {
                registerGeneratedWorkers()
            }
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.sahilmakkar.chronos.sample.SampleZeroArgWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.sahilmakkar.chronos.sample.SampleSuccessWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.sahilmakkar.chronos.sample.SampleFailureWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.sahilmakkar.chronos.sample.SampleRetryWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.sahilmakkar.chronos.sample.SampleAdditionalWorker",
                    inputData = taskDataOf(),
                ),
        )
    }
}
