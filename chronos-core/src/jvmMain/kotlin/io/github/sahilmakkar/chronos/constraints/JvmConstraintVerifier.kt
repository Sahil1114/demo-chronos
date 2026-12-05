package io.github.sahilmakkar.chronos.constraints

import io.github.sahilmakkar.chronos.port.ConstraintVerifier
import io.github.sahilmakkar.chronos.port.NetworkChecker
import io.github.sahilmakkar.chronos.storage.TaskEntity
import java.io.File

import kotlin.time.Clock

/**
 * JVM implementation of [ConstraintVerifier] evaluating network and execution window constraints.
 */
internal class JvmConstraintVerifier(
    private val networkChecker: NetworkChecker,
    clock: Clock = Clock.System
) : BaseConstraintVerifier(networkChecker, clock) {

    override suspend fun isSatisfied(entity: TaskEntity): Boolean =
        evaluate(entity = entity, cache = null, state = null)

    override fun newPassVerifier(): ConstraintVerifier {
        val passCache = PassCache(networkChecker = networkChecker)
        val state = JvmPassState()
        return ConstraintVerifier { entity ->
            evaluate(entity = entity, cache = passCache, state = state)
        }
    }

    private class JvmPassState {
        var storageNotLow: Boolean? = null
    }

    private fun evaluate(
        entity: TaskEntity,
        cache: PassCache?,
        state: JvmPassState?,
    ): Boolean {
        if (!verifyTimeWindow(entity)) return false
        if (!verifyNetwork(entity, cache = cache)) return false
        if (entity.requiresStorageNotLow) {
            val storageOk = state?.storageNotLow ?: isStorageNotLow().also { state?.storageNotLow = it }
            if (!storageOk) return false
        }
        return true
    }

    /**
     * Verifies whether usable disk space on the user home volume exceeds 100MB.
     *
     * @return `true` if free usable space is greater than 100MB; `false` otherwise.
     */
    private fun isStorageNotLow(): Boolean =
        File(System.getProperty("user.home")).usableSpace > 100_000_000L
}
