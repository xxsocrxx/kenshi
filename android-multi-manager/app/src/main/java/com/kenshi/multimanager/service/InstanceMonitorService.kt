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
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.SystemTelemetry
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class InstanceMonitorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val actionExecutor = Executors.newSingleThreadExecutor()

    private lateinit var repository: InstanceRepository
    private var wakeLock: PowerManager.WakeLock? = null
    private var monitorFuture: ScheduledFuture<*>? = null

    @Volatile
    private var cancelStaggerFlag = false

    @Volatile
    private var shuttingDown = false

    override fun onCreate() {
        super.onCreate()
        repository = InstanceRepository(this)
        ensureChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KenshiMultiManager::MonitorLock").apply {
            setReferenceCounted(false)
        }

        actionExecutor.execute {
            val hasRoot = RootShell.isRootAvailable(forceRefresh = true)
            SessionRuntimeState.rootAvailable = hasRoot
            if (hasRoot) {
                RootShell.applyMultiInstanceSystemTweaks()
                SessionRuntimeState.daemonConnected = DaemonClient.ensureRunning(this)
            }
            SessionRuntimeState.telemetry = SystemTelemetry.readSystemSnapshot()
            postUiRefresh()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val list = repository.loadInstances()
        val activeCount = list.count { it.isRunning }
        startForeground(NOTIFICATION_ID, buildNotification(activeCount, list.size))

        when (intent?.action) {
            ACTION_START_ALL -> actionExecutor.execute { handleStartAll() }
            ACTION_STOP_ALL -> actionExecutor.execute { handleStopAll() }
            ACTION_REJOIN_ALL -> actionExecutor.execute { handleRejoinAll() }
            ACTION_START_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleStartOne(id, isRejoin = false) }
            }
            ACTION_STOP_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleStopOne(id) }
            }
            ACTION_REJOIN_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleStartOne(id, isRejoin = true) }
            }
            ACTION_JUMP_MAIN -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleJumpMain(id) }
            }
            ACTION_SHUTDOWN_APP -> {
                val stopInstances = intent.getBooleanExtra(EXTRA_STOP_INSTANCES, true)
                actionExecutor.execute { handleFullShutdown(stopInstances) }
            }
        }

        ensureMonitorLoopRunning()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val anyRunning = runCatching { repository.loadInstances().any { it.isRunning } }.getOrDefault(false)
        if (!anyRunning) {
            actionExecutor.execute { handleFullShutdown(stopInstances = false) }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        shuttingDown = true
        monitorFuture?.cancel(true)
        worker.shutdownNow()
        actionExecutor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureMonitorLoopRunning() {
        if (monitorFuture != null && !monitorFuture!!.isCancelled) return
        monitorFuture = worker.scheduleWithFixedDelay({
            if (!shuttingDown) {
                runCatching { tickMonitor() }
            }
        }, 1000L, 2000L, TimeUnit.MILLISECONDS)
    }

    private fun tickMonitor() {
        val list = repository.loadInstances()
        val settings = repository.loadGlobalSettings()
        val now = System.currentTimeMillis()
        val anyRunning = list.any { it.isRunning }

        if (anyRunning && settings.keepScreenAwake) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }

        val hasRoot = RootShell.isRootAvailable()
        SessionRuntimeState.rootAvailable = hasRoot
        SessionRuntimeState.telemetry = SystemTelemetry.readSystemSnapshot()
        if (hasRoot && anyRunning && !DaemonClient.ping()) {
            SessionRuntimeState.daemonConnected = DaemonClient.ensureRunning(this)
        }

        var repoDirty = false
        val updatedConfigs = list.toMutableList()
        var inGameCount = 0

        for (idx in updatedConfigs.indices) {
            val inst = updatedConfigs[idx]
            val prevRt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)

            if (!inst.isRunning) {
                if (prevRt.state != InstanceState.STOPPED) {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        cpuPercent = 0,
                        state = InstanceState.STOPPED,
                        isAutoTapping = false,
                        statusNote = "Stopped"
                    )
                }
                continue
            }

            if (prevRt.state == InstanceState.QUEUED) {
                continue
            }

            val pid = if (hasRoot) RootShell.getMainPid(inst.packageName) else -1
            if (pid > 0) {
                inGameCount += 1
                val procCpu = SystemTelemetry.readProcessCpuPercent(pid)
                SystemTelemetry.applyPerformanceControls(
                    pid = pid,
                    profile = inst.performanceProfile,
                    cpuCapPercent = inst.cpuCapPercent
                )

                var displayId = prevRt.displayId.takeIf { it > 0 } ?: inst.virtualDisplayId
                if (displayId <= 0 && SessionRuntimeState.daemonConnected) {
                    displayId = DaemonClient.ensureVirtualDisplay(
                        context = this,
                        instanceId = inst.id,
                        width = inst.performanceProfile.virtualWidth,
                        height = inst.performanceProfile.virtualHeight,
                        dpi = inst.performanceProfile.virtualDpi
                    )
                }

                // Scheduled memory-refresh rejoin check
                if (inst.scheduledRejoinMinutes > 0 && prevRt.startedAtEpochMs > 0L) {
                    val elapsedMs = now - prevRt.startedAtEpochMs
                    if (elapsedMs >= inst.scheduledRejoinMinutes * 60_000L &&
                        (now - prevRt.lastRejoinEpochMs) > 20_000L
                    ) {
                        handleStartOne(inst.id, isRejoin = true)
                        continue
                    }
                }

                // Anti-20-min AFK auto-tapper check
                var nextLastTap = prevRt.lastTapEpochMs
                var nextTapIndex = prevRt.tapCycleIndex
                if (inst.autoTapEnabled) {
                    val intervalMs = inst.tapIntervalSec.coerceIn(1, 900) * 1000L
                    val effectiveLastTap = if (prevRt.lastTapEpochMs == 0L) prevRt.lastLaunchEpochMs else prevRt.lastTapEpochMs
                    if (now - effectiveLastTap >= intervalMs) {
                        val points = inst.tapPoints
                        if (points.isNotEmpty()) {
                            val tp = points[nextTapIndex % points.size]
                            nextTapIndex += 1
                            val targetW = inst.performanceProfile.virtualWidth
                            val targetH = inst.performanceProfile.virtualHeight
                            val jitterX = Random.nextInt(-5, 6)
                            val jitterY = Random.nextInt(-5, 6)
                            val tapX = (tp.xRatio * targetW).toInt() + jitterX
                            val tapY = (tp.yRatio * targetH).toInt() + jitterY
                            RootShell.sendAntiAfkInput(displayId, tapX, tapY, inst.antiAfkJumpSwipe)
                            nextLastTap = now
                        }
                    }
                }

                // Ensure at least a fallback frame is populated if UI poller is inactive
                val frame = if (prevRt.latestFrame == null && displayId > 0 && SessionRuntimeState.daemonConnected) {
                    DaemonClient.fetchFrame(inst.id)
                } else {
                    prevRt.latestFrame
                }

                SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                    pid = pid,
                    displayId = displayId,
                    cpuPercent = procCpu,
                    state = InstanceState.IN_GAME,
                    isAutoTapping = inst.autoTapEnabled,
                    lastTapEpochMs = nextLastTap,
                    tapCycleIndex = nextTapIndex,
                    latestFrame = frame,
                    statusNote = "In game • CPU $procCpu%"
                )

                val desiredStatus = "In game • CPU $procCpu%"
                if (inst.statusText != desiredStatus || inst.virtualDisplayId != displayId) {
                    updatedConfigs[idx] = inst.copy(
                        virtualDisplayId = displayId,
                        statusText = desiredStatus
                    )
                    repoDirty = true
                }
            } else {
                val sinceLaunch = now - prevRt.lastLaunchEpochMs
                if (prevRt.lastLaunchEpochMs > 0L && sinceLaunch < 16_000L) {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        state = InstanceState.STARTING,
                        statusNote = "Starting (${sinceLaunch / 1000L}s)"
                    )
                } else if (inst.autoRejoin && hasRoot && (now - prevRt.lastRejoinEpochMs) > 12_000L) {
                    val nextRejoins = inst.rejoinCount + 1
                    updatedConfigs[idx] = inst.copy(
                        rejoinCount = nextRejoins,
                        statusText = "Rejoining (#$nextRejoins)..."
                    )
                    repoDirty = true
                    repository.saveInstances(updatedConfigs)
                    handleStartOne(inst.id, isRejoin = true)
                    return
                } else {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        cpuPercent = 0,
                        state = if (hasRoot) InstanceState.ERROR else InstanceState.STARTING,
                        statusNote = if (hasRoot) "Not running (Rejoin paused)" else "Root needed"
                    )
                }
            }
        }

        if (repoDirty) {
            repository.saveInstances(updatedConfigs)
        }
        updateNotification(inGameCount, updatedConfigs.size)
        postUiRefresh()
    }

    private fun handleStartAll() {
        cancelStaggerFlag = false
        val list = repository.loadInstances()
        val settings = repository.loadGlobalSettings()
        if (list.isEmpty()) return

        val queued = list.map {
            if (!it.isRunning) it.copy(isRunning = true, statusText = "Queued...") else it
        }
        repository.saveInstances(queued)
        for (item in queued) {
            val curState = SessionRuntimeState.runtimeById[item.id]?.state
            if (curState == null || curState == InstanceState.STOPPED) {
                SessionRuntimeState.runtimeById[item.id] = InstanceRuntime(
                    instanceId = item.id,
                    state = InstanceState.QUEUED,
                    statusNote = "Queued..."
                )
            }
        }
        postUiRefresh()

        for ((index, item) in queued.withIndex()) {
            if (cancelStaggerFlag || shuttingDown) break
            val latest = repository.loadInstances().find { it.id == item.id } ?: continue
            if (!latest.isRunning) continue
            val existingPid = if (RootShell.isRootAvailable()) RootShell.getMainPid(latest.packageName) else -1
            if (existingPid <= 0) {
                handleStartOne(latest.id, isRejoin = false)
                if (index < queued.lastIndex && !cancelStaggerFlag && !shuttingDown) {
                    Thread.sleep(settings.staggerDelaySec.coerceIn(3, 60) * 1000L)
                }
            }
        }
    }

    private fun handleRejoinAll() {
        cancelStaggerFlag = false
        val list = repository.loadInstances().filter { it.isRunning }
        val settings = repository.loadGlobalSettings()
        for ((index, item) in list.withIndex()) {
            if (cancelStaggerFlag || shuttingDown) break
            handleStartOne(item.id, isRejoin = true)
            if (index < list.lastIndex && !cancelStaggerFlag && !shuttingDown) {
                Thread.sleep(settings.staggerDelaySec.coerceIn(3, 60) * 1000L)
            }
        }
    }

    private fun handleStopAll() {
        cancelStaggerFlag = true
        val list = repository.loadInstances()
        val hasRoot = RootShell.isRootAvailable()
        val updated = list.map { inst ->
            if (hasRoot) {
                for (pid in RootShell.getAllPids(inst.packageName)) {
                    SystemTelemetry.ensureResumed(pid)
                }
                RootShell.forceStop(inst.packageName)
                DaemonClient.releaseVirtualDisplay(inst.id)
            }
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                state = InstanceState.STOPPED,
                statusNote = "Stopped"
            )
            inst.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
        }
        repository.saveInstances(updated)
        releaseWakeLock()
        updateNotification(0, updated.size)
        postUiRefresh()
    }

    private fun handleStartOne(instanceId: String, isRejoin: Boolean) {
        val list = repository.loadInstances().toMutableList()
        val idx = list.indexOfFirst { it.id == instanceId }
        if (idx < 0) return

        val inst = list[idx]
        val now = System.currentTimeMillis()
        val hasRoot = RootShell.isRootAvailable(forceRefresh = true)
        SessionRuntimeState.rootAvailable = hasRoot

        if (!hasRoot) {
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                state = InstanceState.ERROR,
                statusNote = "Root (su) access denied"
            )
            list[idx] = inst.copy(isRunning = false, statusText = "Root access required")
            repository.saveInstances(list)
            postUiRefresh()
            return
        }

        RootShell.applyMultiInstanceSystemTweaks()
        RootShell.whitelistDoze(inst.packageName)
        if (isRejoin) {
            for (oldPid in RootShell.getAllPids(inst.packageName)) {
                SystemTelemetry.ensureResumed(oldPid)
            }
            RootShell.forceStop(inst.packageName)
            Thread.sleep(450L)
        }

        SessionRuntimeState.daemonConnected = DaemonClient.ensureRunning(this)
        val displayId = if (SessionRuntimeState.daemonConnected) {
            DaemonClient.ensureVirtualDisplay(
                context = this,
                instanceId = inst.id,
                width = inst.performanceProfile.virtualWidth,
                height = inst.performanceProfile.virtualHeight,
                dpi = inst.performanceProfile.virtualDpi
            )
        } else {
            -1
        }

        val settings = repository.loadGlobalSettings()
        val targetLink = inst.placeIdOrLink.ifBlank { settings.defaultTargetLink }
        val launched = RootShell.launchOnDisplay(
            context = this,
            packageName = inst.packageName,
            targetInput = targetLink,
            displayId = displayId
        )

        val prevRt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)
        val newRejoinCount = if (isRejoin) inst.rejoinCount + 1 else inst.rejoinCount
        val state = if (launched) {
            if (isRejoin) InstanceState.REJOINING else InstanceState.STARTING
        } else {
            InstanceState.ERROR
        }

        SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
            displayId = displayId,
            state = state,
            lastLaunchEpochMs = now,
            lastRejoinEpochMs = if (isRejoin) now else prevRt.lastRejoinEpochMs,
            startedAtEpochMs = now,
            lastTapEpochMs = now,
            rejoinCount = newRejoinCount,
            statusNote = if (launched) {
                if (displayId > 0) "Starting (VD #$displayId)" else "Starting (Main Display)"
            } else {
                "Failed to launch ${inst.packageName}"
            }
        )

        list[idx] = inst.copy(
            isRunning = launched,
            virtualDisplayId = displayId,
            rejoinCount = newRejoinCount,
            startedAtEpochMs = now,
            statusText = SessionRuntimeState.runtimeById[inst.id]?.statusNote ?: "Starting"
        )
        repository.saveInstances(list)
        postUiRefresh()
    }

    private fun handleStopOne(instanceId: String) {
        val list = repository.loadInstances().toMutableList()
        val idx = list.indexOfFirst { it.id == instanceId }
        if (idx < 0) return

        val inst = list[idx]
        if (RootShell.isRootAvailable()) {
            for (pid in RootShell.getAllPids(inst.packageName)) {
                SystemTelemetry.ensureResumed(pid)
            }
            RootShell.forceStop(inst.packageName)
            DaemonClient.releaseVirtualDisplay(inst.id)
        }

        SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
            instanceId = inst.id,
            state = InstanceState.STOPPED,
            statusNote = "Stopped"
        )
        list[idx] = inst.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
        repository.saveInstances(list)
        postUiRefresh()
    }

    private fun handleJumpMain(instanceId: String) {
        val list = repository.loadInstances()
        val inst = list.find { it.id == instanceId } ?: return
        val settings = repository.loadGlobalSettings()

        if (RootShell.isRootAvailable()) {
            RootShell.launchOnDisplay(
                context = this,
                packageName = inst.packageName,
                targetInput = "",
                displayId = 0
            )
        } else {
            runCatching {
                packageManager.getLaunchIntentForPackage(inst.packageName)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(it)
                }
            }
        }

        if (settings.showFloatingBubble && canDrawOverlay()) {
            mainHandler.post {
                runCatching {
                    startService(Intent(this, FloatingReturnService::class.java))
                }
            }
        }
    }

    private fun handleFullShutdown(stopInstances: Boolean) {
        shuttingDown = true
        cancelStaggerFlag = true
        if (stopInstances) {
            handleStopAll()
        } else {
            // Ensure any CPU-throttled processes are resumed before daemon stops
            if (RootShell.isRootAvailable()) {
                for (inst in repository.loadInstances()) {
                    for (pid in RootShell.getAllPids(inst.packageName)) {
                        SystemTelemetry.ensureResumed(pid)
                    }
                }
            }
        }
        runCatching { DaemonClient.shutdownDaemon() }
        runCatching { RootShell.shutdown() }
        SessionRuntimeState.daemonConnected = false
        mainHandler.post {
            runCatching { stopService(Intent(this, FloatingReturnService::class.java)) }
            releaseWakeLock()
            stopForeground(true)
            stopSelf()
        }
    }

    private fun canDrawOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun postUiRefresh() {
        mainHandler.post { SessionRuntimeState.notifyChanged() }
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Kenshi Instance Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors active Roblox instances, auto-rejoin, and anti-AFK tapper"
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
            .setContentText("$activeCount/$totalCount active • Anti-AFK & Auto-Rejoin running")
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

        const val ACTION_START_ALL = "com.kenshi.multimanager.ACTION_START_ALL"
        const val ACTION_STOP_ALL = "com.kenshi.multimanager.ACTION_STOP_ALL"
        const val ACTION_REJOIN_ALL = "com.kenshi.multimanager.ACTION_REJOIN_ALL"
        const val ACTION_START_ONE = "com.kenshi.multimanager.ACTION_START_ONE"
        const val ACTION_STOP_ONE = "com.kenshi.multimanager.ACTION_STOP_ONE"
        const val ACTION_REJOIN_ONE = "com.kenshi.multimanager.ACTION_REJOIN_ONE"
        const val ACTION_JUMP_MAIN = "com.kenshi.multimanager.ACTION_JUMP_MAIN"
        const val ACTION_SHUTDOWN_APP = "com.kenshi.multimanager.ACTION_SHUTDOWN_APP"
        const val EXTRA_INSTANCE_ID = "extra_instance_id"
        const val EXTRA_STOP_INSTANCES = "extra_stop_instances"

        fun sendCommand(context: Context, action: String, instanceId: String? = null) {
            val intent = Intent(context, InstanceMonitorService::class.java).apply {
                this.action = action
                if (instanceId != null) putExtra(EXTRA_INSTANCE_ID, instanceId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun shutdownApp(context: Context, stopInstances: Boolean) {
            val intent = Intent(context, InstanceMonitorService::class.java).apply {
                action = ACTION_SHUTDOWN_APP
                putExtra(EXTRA_STOP_INSTANCES, stopInstances)
            }
            runCatching {
                context.startService(intent)
            }
        }

        fun startOrUpdate(context: Context) {
            sendCommand(context, "SYNC", null)
        }
    }
}
