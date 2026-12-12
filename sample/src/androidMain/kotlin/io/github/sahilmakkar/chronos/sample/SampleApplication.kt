package io.github.sahilmakkar.chronos.sample

import android.app.Application
import io.github.sahilmakkar.chronos.Chronos
import io.github.sahilmakkar.chronos.ChronosConfig
import io.github.sahilmakkar.chronos.ChronosConfigProvider
import io.github.sahilmakkar.chronos.PlatformSupport
import io.github.sahilmakkar.chronos.initialize
import kotlin.time.Duration.Companion.days

class SampleApplication :
    Application(),
    ChronosConfigProvider {
    override val chronosConfig: ChronosConfig =
        ChronosConfig(
            maxConcurrentTasks = 4,
            autoPruneFinishedAfter = 7.days,
        )

    override fun onCreate() {
        super.onCreate()
        registerSampleWorkers()
        Chronos.initialize(
            support = PlatformSupport(context = this),
            config = chronosConfig,
        )
    }
}
