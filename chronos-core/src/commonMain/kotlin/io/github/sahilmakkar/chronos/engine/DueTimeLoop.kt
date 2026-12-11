package io.github.sahilmakkar.chronos.engine

import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import io.github.sahilmakkar.chronos.task.TaskState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Reactive event loop that observes the earliest scheduled execution time and triggers dispatch passes.
 */
internal class DueTimeLoop(
    private val db: ChronosDatabase,
    private val coordinator: TaskCoordinator,
    private val clock: Clock = Clock.System,
    private val blockedRecheckInterval: Duration = 5.minutes,
    private val onError: (Throwable) -> Unit = {},
) {
    private var loopJob: Job? = null
    private var wakeChannel: Channel<Unit>? = null

    fun triggerWake() {
        wakeChannel?.trySend(Unit)
    }

    fun start(coroutineScope: CoroutineScope) {
        val channel = Channel<Unit>(capacity = Channel.CONFLATED)
        wakeChannel = channel

        loopJob = coroutineScope.launch {
            val states = listOf(TaskState.ENQUEUED, TaskState.RETRYING)

            launch {
                for (unit in channel) {
                    try {
                        coordinator.runPendingTasks()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        onError(e)
                    }
                }
            }

            try {
                db.taskDao().observeNextDueAt(states = states).distinctUntilChanged().collectLatest { nextDueAt ->
                    if (nextDueAt == null) return@collectLatest

                    val nowMs = clock.now().toEpochMilliseconds()
                    val delayMs = nextDueAt - nowMs
                    if (delayMs > 0) {
                        delay(timeMillis = delayMs)
                    }

                    while (isActive) {
                        channel.send(Unit)
                        delay(duration = blockedRecheckInterval)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onError(e)
            }
        }
    }

    fun stop() {
        val job = loopJob
        loopJob = null
        wakeChannel?.close()
        wakeChannel = null
        job?.cancel()
    }

    suspend fun stopAndJoin() {
        val job = loopJob
        loopJob = null
        wakeChannel?.close()
        wakeChannel = null
        job?.cancelAndJoin()
    }
}
