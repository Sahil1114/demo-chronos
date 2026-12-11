package io.github.sahilmakkar.chronos.sample

import io.github.sahilmakkar.chronos.RegisterWorker
import io.github.sahilmakkar.chronos.registerGeneratedWorkers
import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.model.TaskData
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import io.github.sahilmakkar.chronos.worker.ChronosWorkers
import io.github.sahilmakkar.chronos.worker.StopReason
import io.github.sahilmakkar.chronos.worker.TaskWorker
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds

/**
 * Fetches real data over HTTP(S) and emits payload + HTTP status for downstream DAG tasks.
 */
@RegisterWorker
class NetworkFetchWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        val url = inputData.getString("url") ?: "https://httpbin.org/json"
        setProgress(data = taskDataOf("status" to "Connecting to $url..."))

        return try {
            val response = performHttpGet(url = url)
            currentCoroutineContext().ensureActive()
            when {
                response.statusCode in 200..299 -> {
                    val snippet = response.body.take(180).replace("\n", " ")
                    setProgress(data = taskDataOf("status" to "Fetched ${response.body.length} chars (HTTP ${response.statusCode})"))
                    TaskResult.Success(
                        outputData =
                            taskDataOf(
                                "payload" to response.body.take(4096),
                                "statusCode" to response.statusCode,
                                "bytes" to response.body.length,
                                "message" to "HTTP ${response.statusCode}: $snippet",
                            ),
                    )
                }

                response.statusCode in 500..599 -> TaskResult.Retry

                else -> {
                    TaskResult.Failure(
                        outputData = taskDataOf("error" to "HTTP ${response.statusCode} from $url"),
                    )
                }
            }
        } catch (e: Exception) {
            setProgress(data = taskDataOf("status" to "Network error: ${e.message}; scheduling retry"))
            TaskResult.Retry
        }
    }
}

/**
 * Computes an FNV-1a 64-bit checksum over the input payload and writes a real artifact file to disk.
 */
@RegisterWorker
class FileComputeAndPersistWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        val payload =
            inputData.getString("payload")
                ?: "Chronos default payload @ ${inputData.getString("tag") ?: "local"}"
        val fileName = inputData.getString("fileName") ?: "chronos_artifact_${payload.hashCode()}.txt"

        setProgress(data = taskDataOf("status" to "Hashing ${payload.length} chars..."))
        val checksum = fnv1a64(payload)
        currentCoroutineContext().ensureActive()

        setProgress(data = taskDataOf("status" to "Writing $fileName to disk..."))
        val content = "checksum=$checksum\nlength=${payload.length}\n\n$payload"
        val writeResult = writeWorkArtifact(fileName = fileName, content = content)

        return TaskResult.Success(
            outputData =
                taskDataOf(
                    "filePath" to writeResult.filePath,
                    "bytesWritten" to writeResult.bytesWritten,
                    "checksum" to checksum.toString(),
                    "message" to "Saved ${writeResult.bytesWritten}B (checksum=$checksum)",
                ),
        )
    }

    private fun fnv1a64(text: String): Long {
        var hash = -0x340d631b7bdddcdbL
        for (byte in text.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xffL)
            hash *= 0x100000001b3L
        }
        return hash
    }
}

/**
 * Cleans up persisted sample cache artifacts from disk (ideal for periodic maintenance).
 */
@RegisterWorker
class CacheCleanupWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        val prefix = inputData.getString("prefix") ?: "chronos_artifact_"
        setProgress(data = taskDataOf("status" to "Scanning disk artifacts ($prefix*)..."))
        val result = cleanupWorkArtifacts(prefix = prefix)
        return TaskResult.Success(
            outputData =
                taskDataOf(
                    "deletedFiles" to result.deletedFiles,
                    "freedBytes" to result.freedBytes,
                    "message" to "Cleaned ${result.deletedFiles} file(s), freed ${result.freedBytes}B",
                ),
        )
    }
}

/**
 * Multi-step CPU + file-write worker demonstrating cooperative cancellation and [onStopped] cleanup.
 */
@RegisterWorker
class LongRunningSyncWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    private val totalSteps = inputData.getInt("steps", 8)

    override suspend fun doWork(): TaskResult {
        val report = StringBuilder()
        for (step in 1..totalSteps) {
            currentCoroutineContext().ensureActive()
            setProgress(data = taskDataOf("status" to "Syncing batch $step/$totalSteps..."))
            report.append("batch-$step:ok\n")
            writeWorkArtifact(fileName = "chronos_sync_partial.txt", content = report.toString())
            delay(duration = 750.milliseconds)
        }
        return TaskResult.Success(
            outputData = taskDataOf("message" to "Synced $totalSteps batches to disk"),
        )
    }

    override suspend fun onStopped(reason: StopReason) {
        writeWorkArtifact(
            fileName = "chronos_sync_stopped.txt",
            content = "Stopped due to $reason",
        )
    }
}

@RegisterWorker
class SampleSuccessWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        setProgress(data = taskDataOf("status" to "Working: step 1/2"))
        delay(duration = 1000.milliseconds)
        setProgress(data = taskDataOf("status" to "Working: step 2/2"))
        delay(duration = 1000.milliseconds)
        return TaskResult.Success(outputData = taskDataOf("message" to "Completed successfully!"))
    }
}

@RegisterWorker
class SampleFailureWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        setProgress(data = taskDataOf("status" to "Processing..."))
        delay(duration = 1500.milliseconds)
        return TaskResult.Failure(outputData = taskDataOf("error" to "Simulated task failure"))
    }
}

@RegisterWorker
class SampleRetryWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        setProgress(data = taskDataOf("status" to "Attempting run..."))
        delay(duration = 1000.milliseconds)
        return TaskResult.Retry
    }
}

fun registerSampleWorkers() {
    ChronosWorkers.registerGeneratedWorkers()
}
