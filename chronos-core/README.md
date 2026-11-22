# Chronos Core (`chronos-core`)

[![Kotlin Multiplatform](https://img.shields.io/badge/Kotlin-Multiplatform-blue.svg?logo=kotlin)](https://kotlinlang.org/docs/multiplatform.html)
[![Android](https://img.shields.io/badge/Platform-Android-green.svg?logo=android)](https://developer.android.com/)
[![iOS](https://img.shields.io/badge/Platform-iOS-lightgrey.svg?logo=apple)](https://developer.apple.com/ios/)
[![Desktop](https://img.shields.io/badge/Platform-JVM%20Desktop-orange.svg?logo=openjdk)](https://openjdk.org/)

**Chronos Core** is a robust, persistence-backed background task scheduling and execution library for **Kotlin Multiplatform (KMP)** supporting **Android**, **iOS (Apple)**, and **JVM Desktop**.

Modeled after modern declarative work scheduling principles, Chronos gives you a unified, type-safe API for one-time, periodic, unique, and chained tasks while ensuring persistence across app launches, device reboots, and operating system process deaths.

---

## Features

- 🔄 **Unified API**: Write your background workers and scheduling once in `commonMain`.
- 💾 **Authoritative Room 3 Persistence**: Powered by AndroidX Room 3 KMP with SQLite driver. Guarantees persistence of task queues, states, attempts, and dependencies.
- ⚡ **Self-Healing Coordination**:
  - **Orphan Sweeper**: Automatically recovers running tasks interrupted by app crashes or process kills.
  - **DAG Chain Recovery**: Cascades state transitions across task chains upon parent success/failure.
- 🔗 **Task Chaining (DAG)**: Sequence tasks (`A -> B -> C`) with customizable failure policies (`STOP_ON_FAILURE` vs `CONTINUE_ON_FAILURE`).
- ⏱️ **Flexible Retries & Backoff**: Exponential or linear backoff retry schedules with maximum retry limits.
- 🎯 **Unique Work Policies**: Prevent duplicate background work using `KEEP`, `REPLACE`, or `APPEND`.
- 📡 **Hardware & Environmental Constraints**:
  - Network constraints (`CONNECTED`, `UNMETERED`).
  - Battery constraints (`requiresCharging`, `requiresBatteryNotLow`).
  - Storage constraint (`requiresStorageNotLow`).
  - Time window constraint (`TimeWindow` with timezone support and overnight ranges).
- 👁️ **Reactive Observability**: Observe task status, live progress, and outputs in real-time via Kotlin Coroutines `Flow<TaskInfo?>`.

---

## Platform Execution Matrix

| Subsystem | Android | iOS / Apple | JVM Desktop |
| :--- | :--- | :--- | :--- |
| **Persistence** | Room 3 KMP (`SQLite`) | Room 3 KMP (`SQLite`) | Room 3 KMP (`SQLite`) |
| **Task Execution** | In-process coroutines (`InProcessTaskExecutor`) | In-process coroutines (`InProcessTaskExecutor`) | In-process coroutines (`InProcessTaskExecutor`) |
| **Background Trigger** | `ChronosWakeWorker` (WorkManager) & `DueTimeLoop` | Apple `BGTaskScheduler` (`BGAppRefreshTask`) & `DueTimeLoop` | `DueTimeLoop` Coroutine Daemon |
| **Network Checker** | `ConnectivityManager` | `NWPathMonitor` | Java `NetworkInterface` |

---

## Architecture & Singleton Pattern

Chronos maintains a process-wide singleton accessed via `Chronos.instance`:
- **`Chronos.initialize(support, registry)`**: Configures and starts the process singleton. On Android, call this in `Application.onCreate()`.
- **`Chronos.instance`**: Provides global access to enqueue tasks, observe task statuses, and cancel work. This is essential on Android because background triggers like `ChronosWakeWorker` run when the process is woken by `WorkManager` and need to access the engine without dependency injection frameworks.
- **`Chronos.shutdown()`**: Shuts down the active daemon, closes database connections, and cancels active coroutine scopes.
- **`Chronos.setForTesting(instance)`**: Replaces the singleton instance with a test harness (e.g. `TestChronos`) for unit and integration testing.

---

## Getting Started

### 1. Worker Registration and Initialization

Workers must be registered in the process-wide `ChronosWorkers` registry at application startup before any background tasks execute. On Android, register workers in `Application.onCreate`. On iOS, register workers in your app entry point (`App.init`) before launch finishes, because a background wake by the OS (`BGTaskScheduler` or `WorkManager`) can start the process without launching any UI.

Registration is independent of `Chronos.initialize(support)`, but must complete before tasks are executed.

```kotlin
// 1. Register generated workers (via KSP) or manual workers
ChronosWorkers.registerGeneratedWorkers()
ChronosWorkers.register(className = "com.example.SyncWorker") { input -> SyncWorker(input) }

// 2. Initialize Chronos
Chronos.initialize(support = PlatformSupport(context = applicationContext))
```

#### Android
```kotlin
// In your Application class (e.g. Application.onCreate):
ChronosWorkers.registerGeneratedWorkers()
ChronosWorkers.register(className = "com.example.SyncWorker") { inputData -> SyncWorker(inputData) }
Chronos.initialize(support = PlatformSupport(context = this))
```

#### Apple (iOS)
In your Swift application initialization:
```swift
import ComposeApp

@main
struct iOSApp: App {
    init() {
        MainViewControllerKt.initChronos()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
```

In your Kotlin iOS setup (`initChronos`):
```kotlin
ChronosWorkers.registerGeneratedWorkers()
ChronosWorkers.register(className = "com.example.SyncWorker") { inputData -> SyncWorker(inputData) }
Chronos.initialize(support = PlatformSupport())
```

In your iOS `Info.plist`, configure `BGTaskSchedulerPermittedIdentifiers` and background execution modes:
```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>io.github.sahilmakkar.chronos.bg_task</string>
</array>
<key>UIBackgroundModes</key>
<array>
    <string>fetch</string>
    <string>processing</string>
</array>
```

#### JVM Desktop
```kotlin
ChronosWorkers.registerGeneratedWorkers()
ChronosWorkers.register(className = "com.example.SyncWorker") { inputData -> SyncWorker(inputData) }
Chronos.initialize(support = PlatformSupport())
```

> **Tip:** You can use the compile-time `chronos-processor` (KSP) to automatically generate worker registrations via `@RegisterWorker` and call `ChronosWorkers.registerGeneratedWorkers()`.

---

### 2. Implementing a Worker

Extend `TaskWorker` and implement the `suspend fun doWork()` function:

```kotlin
import io.github.sahilmakkar.chronos.worker.TaskWorker
import io.github.sahilmakkar.chronos.task.TaskResult
import io.github.sahilmakkar.chronos.task.model.TaskData
import io.github.sahilmakkar.chronos.task.model.taskDataOf

class SyncWorker(inputData: TaskData) : TaskWorker(inputData) {

    override suspend fun doWork(): TaskResult {
        val syncType = inputData.getString("sync_type") ?: "incremental"

        // Report live progress to observers
        setProgress(taskDataOf("percent" to 25))

        return try {
            // Perform background work...
            setProgress(taskDataOf("percent" to 100))

            TaskResult.Success(
                outputData = taskDataOf("synced_items" to 42)
            )
        } catch (e: Exception) {
            // Mark permanent failure or return TaskResult.Retry
            TaskResult.Failure(
                outputData = taskDataOf("error" to (e.message ?: "Unknown error"))
            )
        }
    }
}
```

---

### 3. Scheduling Work

#### One-Time Task Request
```kotlin
import io.github.sahilmakkar.chronos.Chronos
import io.github.sahilmakkar.chronos.instance
import io.github.sahilmakkar.chronos.task.request.OneTimeTaskRequestBuilder
import io.github.sahilmakkar.chronos.task.constraints.EnvironmentConstraints
import io.github.sahilmakkar.chronos.task.constraints.NetworkType
import io.github.sahilmakkar.chronos.task.policy.BackoffPolicy
import io.github.sahilmakkar.chronos.task.model.taskDataOf
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.minutes

val request = OneTimeTaskRequestBuilder<SyncWorker>()
    .setInputData(taskDataOf("sync_type" to "full"))
    .setInitialDelay(10.seconds)
    .setTimeout(5.minutes)
    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15.seconds)
    .setMaxRetries(3)
    .setConstraints(
        EnvironmentConstraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresCharging(true)
            .build()
    )
    .addTag("sync_jobs")
    .build()

#### Enqueue Task
Enqueue a one-time task with a unique identifier and collision policy:
```kotlin
import io.github.sahilmakkar.chronos.task.policy.UniqueTaskPolicy

Chronos.instance.enqueueTask(
    name = "nightly_data_sync",
    policy = UniqueTaskPolicy.KEEP, // Options: KEEP, REPLACE, APPEND
    request = request
)
```

#### Periodic Task Request
```kotlin
import io.github.sahilmakkar.chronos.task.request.PeriodicTaskRequestBuilder
import kotlin.time.Duration.Companion.hours

val periodicRequest = PeriodicTaskRequestBuilder<SyncWorker>(repeatInterval = 1.hours)
    .setInputData(taskDataOf("sync_type" to "hourly"))
    .build()

Chronos.instance.enqueuePeriodicTask(
    name = "hourly_sync",
    policy = UniqueTaskPolicy.REPLACE,
    request = periodicRequest
)
```

#### Task Chaining (DAG)
Sequence interdependent operations:
```kotlin
import io.github.sahilmakkar.chronos.beginWith
import io.github.sahilmakkar.chronos.task.policy.DependentTaskPolicy

val fetchTask = OneTimeTaskRequestBuilder<FetchWorker>().build()
val processTask = OneTimeTaskRequestBuilder<ProcessWorker>().build()
val uploadTask = OneTimeTaskRequestBuilder<UploadWorker>().build()

Chronos.instance
    .beginWith(fetchTask)
    .then(processTask, onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
    .then(uploadTask, onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
    .let { chain -> Chronos.instance.enqueue(chain) }
```

---

### 4. Observing Work Status & Progress

Observe task progress and terminal states reactively using Kotlin Coroutines `Flow`:

```kotlin
coroutineScope.launch {
    Chronos.instance.observeTask(request.id).collect { info ->
        when (info?.state) {
            TaskState.ENQUEUED -> println("Waiting for constraints...")
            TaskState.RUNNING  -> {
                val percent = info.progress.getInt("percent", 0)
                println("Running: $percent%")
            }
            TaskState.SUCCEEDED -> println("Completed! Output: ${info.outputData.toMap()}")
            TaskState.FAILED    -> println("Failed on attempt ${info.runAttemptCount}")
            TaskState.RETRYING  -> println("Retrying...")
            TaskState.CANCELLED -> println("Cancelled")
            null                -> println("Task not found")
        }
    }
}
```

Observe all tasks matching a specific tag:
```kotlin
Chronos.instance.observeTasksByTag("sync_jobs").collect { tasks ->
    println("Active sync jobs: ${tasks.size}")
}
```

---

### 5. Cancelling Work

```kotlin
// Cancel by ID
Chronos.instance.cancelTaskById(request.id)

// Cancel all tasks matching a tag
Chronos.instance.cancelTaskByTag("sync_jobs")

// Cancel all scheduled and active work
Chronos.instance.cancelAllTasks()
```

---

## Testing

### Unit and Integration Tests
Use `Chronos.setForTesting(...)` with `TestChronos` from `:chronos-testing` to verify application scheduling logic in unit tests:
```kotlin
val testHarness = TestChronos()
Chronos.setForTesting(testHarness)
```

### Manual Process-Death Verification (Android)
To verify surviving Android process death:
1. In the sample app, enqueue a Retry or delayed task with a 30-second backoff or delay.
2. Force-stop the application process via adb:
   ```shell
   adb shell am force-stop io.github.sahilmakkar.chronos.sample
   ```
3. Wait 30 seconds for the WorkManager `ChronosWakeWorker` trigger.
4. Check logcat or reopen the sample app to confirm that the scheduled task ran successfully to completion.

---

## Architectural Documentation

For comprehensive design documents and implementation deep dives, refer to the [`docs/`](../docs) directory:
- [**High-Level Design & System Design (HLD & DFD)**](../docs/SYSTEM_DESIGN_HLD_DFD.md)
- [**Detailed HLD Deep Dives**](../docs/HLD_DEEP_DIVES.md)
- [**Low-Level Design (LLD)**](../docs/LLD.md)
- [**Technical Project Plan**](../docs/project_plan.md)
