package io.github.sahilmakkar.chronos.engine

import io.github.sahilmakkar.chronos.storage.ChronosDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Clock

/**
 * JVM background daemon managing the task execution dispatch loop and startup recovery passes.
 */
internal actual class Daemon actual constructor(
    private val coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator,
    private val db: ChronosDatabase,
    private val clock: Clock
) {
    private val dueTimeLoop = DueTimeLoop(db = db, coordinator = coordinator, clock = clock)

    actual fun start() {
        coroutineScope.launch {
            coordinator.sweepOrphans()
            coordinator.sweepChainRecovery()
        }
        dueTimeLoop.start(coroutineScope = coroutineScope)
    }

    actual fun stop() {
        dueTimeLoop.stop()
    }

    actual fun triggerWake() {
        dueTimeLoop.triggerWake()
    }
}
