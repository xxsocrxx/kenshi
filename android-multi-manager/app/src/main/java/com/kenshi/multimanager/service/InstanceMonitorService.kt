package com.kenshi.multimanager.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.R
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceConfig

class InstanceMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var repository: InstanceRepository
    private var tickCount: Long = 0

    private val monitorRunnable = object : Runnable {
        override fun run() {
            tickCount += 1
            val list = repository.loadInstances()
            var changed = false
            var activeCount = 0

            val updated = list.map { inst ->
                if (inst.isRunning) {
                    activeCount += 1
                    val nextStatus = if (inst.autoTapEnabled) {
                        "Running • CPU Cap ${inst.cpuCapPercent}% • Tap ${inst.tapIntervalMs}ms (#$tickCount)"
                    } else {
                        "Running • CPU Cap ${inst.cpuCapPercent}% • ${inst.performanceProfile.label}"
                    }
                    if (inst.statusText != nextStatus) {
                        changed = true
                    }
                    inst.copy(statusText = nextStatus)
                } else {
                    inst
                }
            }

            if (changed) {
                repository.saveInstances(updated)
            }
            updateNotification(activeCount, updated.size)
            handler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = InstanceRepository(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val list = repository.loadInstances()
        val activeCount = list.count { it.isRunning }
        startForeground(NOTIFICATION_ID, buildNotification(activeCount, list.size))
        handler.removeCallbacks(monitorRunnable)
        handler.post(monitorRunnable)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(monitorRunnable)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Kenshi Instance Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors active instances, CPU cap settings, and auto-rejoin schedules"
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(activeCount: Int, totalCount: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 1001, openIntent, flags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Kenshi Multi-Manager")
            .setContentText("$activeCount/$totalCount instances active • Auto-rejoin & CPU cap ready")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(activeCount: Int, totalCount: Int) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(activeCount, totalCount))
    }

    companion object {
        const val CHANNEL_ID = "kenshi_monitor_channel"
        const val NOTIFICATION_ID = 2048

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, InstanceMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun markInstanceRunning(context: Context, instanceId: String, running: Boolean): List<InstanceConfig> {
            val repo = InstanceRepository(context)
            val updated = repo.loadInstances().map { item ->
                if (item.id == instanceId) {
                    item.copy(
                        isRunning = running,
                        statusText = if (running) {
                            "Starting • CPU Cap ${item.cpuCapPercent}% • ${item.performanceProfile.label}"
                        } else {
                            "Stopped"
                        }
                    )
                } else {
                    item
                }
            }
            repo.saveInstances(updated)
            startOrUpdate(context)
            return updated
        }
    }
}
