package io.github.sahilmakkar.chronos.worker

import io.github.sahilmakkar.chronos.task.model.TaskData
import kotlin.concurrent.Volatile

/**
 * Registry that maps fully-qualified worker class names to factory lambdas.
 *
 * In Kotlin Multiplatform environments (such as Kotlin/Native on iOS), dynamic class reflection
 * is either constrained or unavailable. Chronos avoids runtime reflection by requiring workers
 * to be registered as explicit factory lambdas within a [WorkerRegistry].
 *
 * Registration is expected to occur at application startup (for example, in `Application.onCreate`
 * on Android or during app initialization on iOS/JVM). Reads via [createWorker] and [isRegistered]
 * are lock-free and thread-safe via copy-on-write semantics.
 *
 * ### Automatic Registration with KSP:
 * By annotating worker classes with [io.github.sahilmakkar.chronos.RegisterWorker], the Chronos KSP processor
 * (`chronos-processor`) generates an extension function:
 * ```kotlin
 * ChronosWorkers.registerGeneratedWorkers()
 * ```
 *
 * ### Manual Registration:
 * Workers may also be registered manually:
 * ```kotlin
 * ChronosWorkers.register("com.example.SyncWorker") { input -> SyncWorker(input) }
 * ```
 *
 * @see TaskWorker
 * @see io.github.sahilmakkar.chronos.RegisterWorker
 * @see ChronosWorkers
 */
public class WorkerRegistry {
    @Volatile
    private var factories: Map<String, (TaskData) -> TaskWorker> = emptyMap()

    /**
     * Registers a factory lambda for the given worker class name.
     *
     * @param className Fully-qualified name of the worker class.
     * @param factory Lambda constructing a [TaskWorker] given input [TaskData].
     */
    public fun register(
        className: String,
        factory: (TaskData) -> TaskWorker,
    ) {
        factories = factories + (className to factory)
    }

    /**
     * Returns whether a factory has been registered for the specified worker class name.
     *
     * @param className Fully-qualified name of the worker class to check.
     * @return `true` if registered, `false` otherwise.
     */
    public fun isRegistered(className: String): Boolean = factories.containsKey(key = className)

    /**
     * Creates a worker instance for the registered class name with the provided input data.
     *
     * @param className Fully-qualified name of the worker class.
     * @param inputData Input parameters delivered to the constructed worker.
     * @return The newly instantiated [TaskWorker].
     * @throws IllegalArgumentException If no factory is registered for [className].
     */
    public fun createWorker(
        className: String,
        inputData: TaskData,
    ): TaskWorker {
        val factory =
            factories[className] ?: throw IllegalArgumentException(
                "Worker class $className is not registered. Ensure it is registered (e.g. via ChronosWorkers.register " +
                    "or @RegisterWorker) before tasks execute.",
            )
        return factory(inputData)
    }
}
