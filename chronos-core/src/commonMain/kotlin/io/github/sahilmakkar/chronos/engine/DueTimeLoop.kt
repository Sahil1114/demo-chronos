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
 * Reactive event loop that observes scheduled execution times and triggers dispatch passes.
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
        coordinator.onSlotFreed = { triggerWake() }

        loopJob = coroutineScope.launch {
            val states = listOf(TaskState.ENQUEUED, TaskState.RETRYING)

            launch {
                for (unit in channel) {
                    try {
                        coordinator.dispatchPendingTasks()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        onError(e)
                    }
                }
            }

            try {
                db.taskDao().observePendingScheduledTimes(states = states).distinctUntilChanged().collectLatest { scheduledTimes ->
                    if (scheduledTimes.isEmpty()) return@collectLatest

                    while (isActive) {
                        val nowMs = clock.now().toEpochMilliseconds()
                        val hasDue = scheduledTimes.any { it <= nowMs }
                        if (hasDue) {
                            channel.send(Unit)
                        }
                        val nextFuture = scheduledTimes.firstOrNull { it > nowMs }
                        val waitMs =
                            when {
                                nextFuture != null && hasDue ->
                                    minOf(nextFuture - nowMs, blockedRecheckInterval.inWholeMilliseconds)

                                nextFuture != null -> nextFuture - nowMs

                                else -> blockedRecheckInterval.inWholeMilliseconds
                            }
                        if (waitMs > 0) {
                            delay(timeMillis = waitMs)
                        }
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
        coordinator.onSlotFreed = null
        val job = loopJob
        loopJob = null
        wakeChannel?.close()
        wakeChannel = null
        job?.cancel()
    }

    suspend fun stopAndJoin() {
        coordinator.onSlotFreed = null
        val job = loopJob
        loopJob = null
        wakeChannel?.close()
        wakeChannel = null
        job?.cancelAndJoin()
    }
}
