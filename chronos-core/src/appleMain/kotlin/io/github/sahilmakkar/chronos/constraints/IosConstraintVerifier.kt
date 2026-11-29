package io.github.sahilmakkar.chronos.constraints

import io.github.sahilmakkar.chronos.port.NetworkChecker
import io.github.sahilmakkar.chronos.storage.TaskEntity
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSNumber
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState
import kotlin.time.Clock

/**
 * Apple/iOS implementation of [ConstraintVerifier] evaluating device state and network connectivity.
 *
 * Utilizes Apple frameworks:
 * - [UIDevice] for battery level, battery state, and power source monitoring.
 * - [NSFileManager] filesystem attributes for checking available sandbox disk space (> 100MB).
 * - [NetworkChecker] (via Network framework `nw_path_monitor_t`) for network connectivity and cost.
 *
 * @param networkChecker Network connectivity verifier.
 * @param clock Time provider for evaluating time windows. Defaults to [Clock.System].
 */
internal class IosConstraintVerifier(
    networkChecker: NetworkChecker,
    clock: Clock = Clock.System,
) : BaseConstraintVerifier(networkChecker = networkChecker, clock = clock) {
    /**
     * Checks if all constraints defined on [entity] are met on iOS.
     *
     * @param entity The task record containing constraints to verify.
     * @return `true` if all constraints pass; `false` otherwise.
     */
    override suspend fun isSatisfied(entity: TaskEntity): Boolean {
        if (!verifyNetwork(entity = entity)) return false
        if (entity.requiresCharging || entity.requiresBatteryNotLow) {
            val battery = readBattery()
            if (entity.requiresCharging && !battery.isCharging) return false
            if (entity.requiresBatteryNotLow && !battery.isNotLow) return false
        }
        if (entity.requiresStorageNotLow && !isStorageNotLow()) return false
        if (!verifyTimeWindow(entity = entity)) return false
        return true
    }

    private suspend fun readBattery(): BatterySnapshot =
        withContext(Dispatchers.Main) {
            val device = UIDevice.currentDevice
            if (!device.batteryMonitoringEnabled) {
                device.batteryMonitoringEnabled = true
            }
            BatterySnapshot(state = device.batteryState, level = device.batteryLevel)
        }

    private data class BatterySnapshot(
        val state: UIDeviceBatteryState,
        val level: Float,
    ) {
        val isCharging: Boolean
            get() =
                state == UIDeviceBatteryState.UIDeviceBatteryStateCharging ||
                    state == UIDeviceBatteryState.UIDeviceBatteryStateFull

        val isNotLow: Boolean
            get() = level !in 0.0f..<LOW_BATTERY_THRESHOLD
    }

    /**
     * Checks whether available filesystem disk space in the sandbox home directory exceeds 100MB.
     *
     * @return `true` if free disk space exceeds 100MB; `false` otherwise.
     */
    @OptIn(ExperimentalForeignApi::class)
    private fun isStorageNotLow(): Boolean {
        val attributes =
            NSFileManager.defaultManager.attributesOfFileSystemForPath(
                NSHomeDirectory(),
                error = null,
            )
        val freeSize =
            (attributes?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue ?: return true
        return freeSize > MIN_FREE_STORAGE_BYTES
    }

    private companion object {
        const val LOW_BATTERY_THRESHOLD = 0.20f
        const val MIN_FREE_STORAGE_BYTES = 100_000_000L
    }
}
