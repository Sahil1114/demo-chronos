package io.github.sahilmakkar.chronos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.sahilmakkar.chronos.worker.ForegroundDispatcher
import io.github.sahilmakkar.chronos.worker.ForegroundInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Android [Service] hosting foreground notifications for long-running [io.github.sahilmakkar.chronos.worker.TaskWorker]s.
 */
public class ChronosForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val current = activeInfos.values.firstOrNull()
        if (current != null) {
            promote(info = current)
        } else {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun promote(info: ForegroundInfo) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(
                    info.channelId,
                    info.channelName,
                    NotificationManager.IMPORTANCE_LOW,
                )
            nm.createNotificationChannel(channel)
        }

        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, info.channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }

        val notification =
            builder
                .setContentTitle(info.title)
                .setContentText(info.message)
                .setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                info.notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(info.notificationId, notification)
        }
    }

    internal companion object {
        val activeInfos: ConcurrentHashMap<String, ForegroundInfo> = ConcurrentHashMap()
        @Volatile
        var runningInstance: ChronosForegroundService? = null
    }

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
    }

    override fun onDestroy() {
        if (runningInstance === this) {
            runningInstance = null
        }
        super.onDestroy()
    }
}

internal class AndroidForegroundDispatcher(
    private val context: Context,
) : ForegroundDispatcher {
    private val mutex = Mutex()

    override suspend fun startForeground(
        taskId: String,
        info: ForegroundInfo,
    ) {
        mutex.withLock {
            ChronosForegroundService.activeInfos[taskId] = info
            val intent = Intent(context, ChronosForegroundService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }

    override suspend fun stopForeground(taskId: String) {
        mutex.withLock {
            ChronosForegroundService.activeInfos.remove(taskId)
            if (ChronosForegroundService.activeInfos.isEmpty()) {
                val service = ChronosForegroundService.runningInstance
                if (service != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                    } else {
                        @Suppress("DEPRECATION")
                        service.stopForeground(true)
                    }
                    service.stopSelf()
                } else {
                    runCatching { context.stopService(Intent(context, ChronosForegroundService::class.java)) }
                }
            }
        }
    }
}
