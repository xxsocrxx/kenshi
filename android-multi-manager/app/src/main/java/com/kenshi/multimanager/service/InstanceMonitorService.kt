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
import com.kenshi.multimanager.R
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.root.LogEventType
import com.kenshi.multimanager.root.RobloxLogWatcher
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.SystemTelemetry
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

class InstanceMonitorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val actionExecutor = Executors.newSingleThreadExecutor()

    private lateinit var repository: InstanceRepository
    private var wakeLock: PowerManager.WakeLock? = null
    private var monitorFuture: ScheduledFuture<*>? = null

    @Volatile
    private var staggerThread: Thread? = null

    @Volatile
    private var cancelStaggerFlag = false

    @Volatile
    private var shuttingDown = false

    private var tickSeq = 0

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
            ACTION_START_ALL -> launchStaggerWorker { handleStartAll(null) }
            ACTION_START_SELECTED -> {
                val selectedIds = intent.getStringArrayListExtra(EXTRA_SELECTED_IDS)?.toSet().orEmpty()
                if (selectedIds.isNotEmpty()) {
                    launchStaggerWorker { handleStartAll(selectedIds) }
                }
            }
            ACTION_REJOIN_ALL -> launchStaggerWorker { handleRejoinAll() }
            ACTION_STOP_ALL -> {
                cancelStaggerWorker()
                actionExecutor.execute { handleStopAll() }
            }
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
            ACTION_ROTATE_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleRotateOne(id) }
            }
            ACTION_TEST_TAP_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleTestTapOne(id) }
            }
        }

        ensureMonitorLoopRunning()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val anyRunning = runCatching { repository.loadInstances().any { it.isRunning } }.getOrDefault(false)
        if (!anyRunning) {
            shuttingDown = true
            cancelStaggerWorker()
            actionExecutor.execute {
                runCatching { DaemonClient.shutdownDaemon() }
                runCatching { RootShell.shutdown() }
                mainHandler.post {
                    releaseWakeLock()
                    stopForeground(true)
                    stopSelf()
                }
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        shuttingDown = true
        cancelStaggerWorker()
        monitorFuture?.cancel(true)
        worker.shutdownNow()
        actionExecutor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun launchStaggerWorker(block: () -> Unit) {
        cancelStaggerWorker()
        cancelStaggerFlag = false
        staggerThread = Thread({
            runCatching { block() }
        }, "KenshiStaggerWorker").apply { start() }
    }

    private fun cancelStaggerWorker() {
        cancelStaggerFlag = true
        staggerThread?.interrupt()
    }

    private fun ensureMonitorLoopRunning() {
        if (monitorFuture != null && !monitorFuture!!.isCancelled) return
        monitorFuture = worker.scheduleWithFixedDelay({
            if (!shuttingDown) {
                runCatching { tickMonitor() }
            }
        }, 800L, 3500L, TimeUnit.MILLISECONDS)
    }

    private fun computeDimensions(inst: InstanceConfig, portrait: Boolean): Triple<Int, Int, Int> {
        val longSide = max(inst.performanceProfile.virtualWidth, inst.performanceProfile.virtualHeight)
        val shortSide = min(inst.performanceProfile.virtualWidth, inst.performanceProfile.virtualHeight)
        val w = if (portrait) shortSide else longSide
        val h = if (portrait) longSide else shortSide
        return Triple(w, h, inst.performanceProfile.virtualDpi)
    }

    private fun tickMonitor() {
        tickSeq += 1
        val list = repository.loadInstances()
        val settings = repository.loadGlobalSettings()
        val now = System.currentTimeMillis()
        val anyRunning = list.any { it.isRunning }

        if (anyRunning) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }

        val hasRoot = RootShell.isRootAvailable()
        SessionRuntimeState.rootAvailable = hasRoot
        if (hasRoot && anyRunning && !DaemonClient.ping()) {
            SessionRuntimeState.daemonConnected = DaemonClient.ensureRunning(this)
        }

        val runningKeys = list.filter { it.isRunning }.map { "${it.userId}:${it.packageName}" }
        val procScan = if (hasRoot && SessionRuntimeState.daemonConnected) {
            DaemonClient.scanProcesses(runningKeys)
        } else {
            null
        }
        SessionRuntimeState.telemetry = procScan?.telemetry ?: SystemTelemetry.readSystemSnapshot()

        var inGameCount = 0
        val focusedId = SessionRuntimeState.activeFocusedInstanceId
        val focusedIsRunning = focusedId != null && list.any { it.id == focusedId && it.isRunning }
        val anyBooting = list.any { instItem ->
            if (!instItem.isRunning) return@any false
            val rt = SessionRuntimeState.runtimeById[instItem.id]
            val st = rt?.state
            val inGrace = rt != null && rt.lastLaunchEpochMs > 0L && (now - rt.lastLaunchEpochMs) < 40_000L
            inGrace || st == InstanceState.STARTING ||
                st == InstanceState.JOINING ||
                st == InstanceState.REJOINING ||
                st == InstanceState.TELEPORTING
        }

        for (inst in list) {
            val prevRt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)

            if (!inst.isRunning) {
                if (prevRt.state != InstanceState.STOPPED) {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        cpuPercent = 0,
                        ramUsedMb = 0,
                        state = InstanceState.STOPPED,
                        isAutoTapping = false,
                        nextTapInSec = 0,
                        statusNote = "Stopped"
                    )
                }
                continue
            }

            if (prevRt.state == InstanceState.QUEUED) {
                continue
            }

            val procKey = "${inst.userId}:${inst.packageName}"
            val scannedEntry = procScan?.byPkg?.get(procKey)
            val pid = scannedEntry?.pid ?: if (hasRoot && procScan == null) RootShell.getMainPid(inst.packageName, inst.userId) else -1
            if (pid > 0) {
                // Read-only log watcher on even ticks or while connecting (~7s interval in steady AFK)
                val shouldPollLogs = hasRoot && (tickSeq % 2 == 0 || prevRt.state != InstanceState.IN_GAME)
                val logRes = if (shouldPollLogs) {
                    RobloxLogWatcher.pollLogEvent(inst.packageName, pid, inst.userId)
                } else {
                    com.kenshi.multimanager.root.LogPollResult(LogEventType.NONE)
                }

                if (logRes.event == LogEventType.DISCONNECTED &&
                    inst.autoRejoin &&
                    (now - prevRt.lastRejoinEpochMs) > 15_000L
                ) {
                    repository.updateInstance(inst.id) { cur ->
                        cur.copy(rejoinCount = cur.rejoinCount + 1, statusText = "${logRes.reason} -> Rejoin")
                    }
                    handleStartOne(inst.id, isRejoin = true)
                    continue
                }

                var nextTeleportSince = prevRt.teleportingSinceMs
                val nextLogReason = logRes.reason.ifBlank { prevRt.lastLogReason }
                val nextState = when (logRes.event) {
                    LogEventType.JOINED_GAME -> {
                        nextTeleportSince = 0L
                        InstanceState.IN_GAME
                    }
                    LogEventType.TELEPORTING -> {
                        if (nextTeleportSince == 0L) nextTeleportSince = now
                        InstanceState.TELEPORTING
                    }
                    LogEventType.DISCONNECTED -> {
                        InstanceState.DISCONNECTED
                    }
                    LogEventType.NONE -> when (prevRt.state) {
                        InstanceState.IN_GAME -> InstanceState.IN_GAME
                        InstanceState.TELEPORTING -> {
                            if (nextTeleportSince > 0L && (now - nextTeleportSince) > 20_000L) {
                                nextTeleportSince = 0L
                                InstanceState.IN_GAME
                            } else {
                                InstanceState.TELEPORTING
                            }
                        }
                        else -> {
                            val sinceLaunch = now - prevRt.lastLaunchEpochMs
                            when {
                                prevRt.lastLaunchEpochMs > 0L && sinceLaunch > 22_000L -> InstanceState.IN_GAME
                                prevRt.lastLaunchEpochMs > 0L && sinceLaunch > 4_000L -> InstanceState.JOINING
                                else -> InstanceState.STARTING
                            }
                        }
                    }
                }

                if (nextState == InstanceState.IN_GAME) {
                    inGameCount += 1
                }

                val procCpu = scannedEntry?.cpuPercent ?: SystemTelemetry.readProcessCpuPercent(pid)
                val procRamMb = scannedEntry?.ramMb ?: SystemTelemetry.readProcessRamMb(pid)

                // Always-on Focus Boost + 40s Startup Grace Period
                val inStartupGrace = prevRt.lastLaunchEpochMs > 0L && (now - prevRt.lastLaunchEpochMs) < 40_000L
                val isBootingNow = inStartupGrace ||
                    nextState == InstanceState.STARTING ||
                    nextState == InstanceState.JOINING ||
                    nextState == InstanceState.REJOINING ||
                    nextState == InstanceState.TELEPORTING
                val isFocused = focusedId == inst.id
                val shouldThrottleBg = nextState == InstanceState.IN_GAME &&
                    !isFocused &&
                    (anyBooting || focusedIsRunning)

                val effectiveProfile = if (isBootingNow || isFocused) {
                    PerformanceProfile.OFF
                } else {
                    inst.performanceProfile
                }
                val effectiveCpuCap = when {
                    isBootingNow || isFocused -> 100
                    shouldThrottleBg -> min(inst.cpuCapPercent, 30)
                    else -> inst.cpuCapPercent
                }
                val effectiveRamLimitMb = if (isBootingNow) 0 else inst.ramLimitMb

                val hardOomTriggered = SystemTelemetry.applyPerformanceControls(
                    pid = pid,
                    packageName = inst.packageName,
                    profile = effectiveProfile,
                    cpuCapPercent = effectiveCpuCap,
                    ramLimitMb = effectiveRamLimitMb,
                    measuredRamMb = procRamMb
                )

                if (hardOomTriggered && inst.autoRejoin && (now - prevRt.lastRejoinEpochMs) > 25_000L) {
                    handleStartOne(inst.id, isRejoin = true)
                    continue
                }

                var detectedUser = prevRt.detectedUsername.ifBlank { inst.robloxUsername }
                if (detectedUser.isBlank() && (tickSeq % 4 == 1)) {
                    val foundUser = RootShell.detectRobloxUsername(inst.packageName, inst.userId)
                    if (!foundUser.isNullOrBlank()) {
                        detectedUser = foundUser
                        repository.updateInstance(inst.id) { cur -> cur.copy(robloxUsername = foundUser) }
                    }
                }

                var displayId = prevRt.displayId.takeIf { it > 0 } ?: inst.virtualDisplayId
                var curW = prevRt.frameWidth
                var curH = prevRt.frameHeight
                var curPortrait = prevRt.isPortrait

                if (displayId <= 0 && SessionRuntimeState.daemonConnected) {
                    val targetPortrait = inst.orientationMode == 1
                    val (dw, dh, ddpi) = computeDimensions(inst, targetPortrait)
                    displayId = DaemonClient.ensureVirtualDisplay(this, inst.id, dw, dh, ddpi)
                    if (displayId > 0) {
                        curW = dw
                        curH = dh
                        curPortrait = targetPortrait
                        repository.updateInstance(inst.id) { cur -> cur.copy(virtualDisplayId = displayId) }
                    }
                } else if (displayId > 0 && SessionRuntimeState.daemonConnected && (inst.orientationMode == 1 || inst.orientationMode == 2)) {
                    val desiredPortrait = inst.orientationMode == 1
                    if (desiredPortrait != curPortrait) {
                        val (rw, rh, rdpi) = computeDimensions(inst, desiredPortrait)
                        if (DaemonClient.resizeVirtualDisplay(inst.id, rw, rh, rdpi)) {
                            curW = rw
                            curH = rh
                            curPortrait = desiredPortrait
                        }
                    }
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

                // Pure exact target tapper (no jitter, no swipe, no Space jump)
                val freshConfig = repository.loadInstances().find { it.id == inst.id } ?: inst
                var nextLastTap = prevRt.lastTapEpochMs
                var nextLastAutoTap = prevRt.lastAutoTapAtMs
                var nextTapIndex = prevRt.tapCycleIndex
                var nextTapCount = prevRt.tapCount
                val intervalMs = freshConfig.tapIntervalSec.coerceIn(1, 900) * 1000L
                val effectiveLastTap = if (prevRt.lastTapEpochMs == 0L) prevRt.lastLaunchEpochMs else prevRt.lastTapEpochMs
                var remainingSec = (((intervalMs - (now - effectiveLastTap)).coerceAtLeast(0L) + 999L) / 1000L).toInt()
                val userTouchCooldown = (now - prevRt.lastUserTouchEpochMs) < 8000L

                if (freshConfig.autoTapEnabled &&
                    nextState == InstanceState.IN_GAME &&
                    !userTouchCooldown &&
                    (now - effectiveLastTap >= intervalMs)
                ) {
                    val points = freshConfig.tapPoints
                    if (points.isNotEmpty()) {
                        val tp = points[nextTapIndex % points.size]
                        nextTapIndex += 1
                        val tapX = (tp.xRatio * curW).toInt()
                        val tapY = (tp.yRatio * curH).toInt()
                        val sent = RootShell.sendExactTap(displayId, tapX, tapY)
                        if (sent) {
                            nextTapCount += 1
                            nextLastTap = now
                            nextLastAutoTap = now
                            remainingSec = freshConfig.tapIntervalSec
                        }
                    }
                }

                val frame = if (!SessionRuntimeState.ecoPreviewPaused &&
                    prevRt.latestFrame == null &&
                    displayId > 0 &&
                    SessionRuntimeState.daemonConnected
                ) {
                    DaemonClient.fetchFrame(inst.id, thumbnail = true)
                } else {
                    prevRt.latestFrame
                }

                val boostBadge = if (isFocused) " • FOCUS 100%" else if (isBootingNow) " • BOOT 100%" else ""
                SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                    pid = pid,
                    displayId = displayId,
                    cpuPercent = procCpu,
                    ramUsedMb = procRamMb,
                    frameWidth = frame?.width ?: curW,
                    frameHeight = frame?.height ?: curH,
                    isPortrait = curPortrait,
                    detectedUsername = detectedUser,
                    state = nextState,
                    isAutoTapping = freshConfig.autoTapEnabled,
                    lastTapEpochMs = nextLastTap,
                    tapCycleIndex = nextTapIndex,
                    tapCount = nextTapCount,
                    nextTapInSec = if (freshConfig.autoTapEnabled && nextState == InstanceState.IN_GAME) remainingSec else 0,
                    lastAutoTapAtMs = nextLastAutoTap,
                    teleportingSinceMs = nextTeleportSince,
                    lastLogReason = nextLogReason,
                    latestFrame = frame,
                    statusNote = "${nextState.label} • CPU $procCpu%$boostBadge"
                )
            } else {
                val sinceLaunch = now - prevRt.lastLaunchEpochMs
                if (prevRt.lastLaunchEpochMs > 0L && sinceLaunch < 16_000L) {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        cpuPercent = 0,
                        ramUsedMb = 0,
                        state = InstanceState.STARTING,
                        statusNote = "Starting (${sinceLaunch / 1000L}s)"
                    )
                } else if (inst.autoRejoin && hasRoot && (now - prevRt.lastRejoinEpochMs) > 12_000L) {
                    repository.updateInstance(inst.id) { cur ->
                        cur.copy(rejoinCount = cur.rejoinCount + 1, statusText = "Rejoining...")
                    }
                    handleStartOne(inst.id, isRejoin = true)
                    return
                } else {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        cpuPercent = 0,
                        ramUsedMb = 0,
                        state = if (hasRoot) InstanceState.ERROR else InstanceState.STARTING,
                        statusNote = if (hasRoot) "Not running (Rejoin paused)" else "Root needed"
                    )
                }
            }
        }

        updateNotification(inGameCount, list.size)
        postUiRefresh()
    }

    private fun handleStartAll(targetIds: Set<String>?) {
        val all = repository.loadInstances()
        val list = if (targetIds == null) all else all.filter { it.id in targetIds }
        val settings = repository.loadGlobalSettings()
        if (list.isEmpty()) return

        for (item in list) {
            if (!item.isRunning) {
                repository.updateInstance(item.id) { cur ->
                    cur.copy(isRunning = true, statusText = "Queued...")
                }
            }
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

        val minWaitMs = 4000L
        val maxWaitMs = max(settings.staggerDelaySec.coerceIn(3, 60), 25) * 1000L

        for ((index, item) in list.withIndex()) {
            if (cancelStaggerFlag || shuttingDown || Thread.currentThread().isInterrupted) break
            val latest = repository.loadInstances().find { it.id == item.id } ?: continue
            if (!latest.isRunning) continue
            val existingPid = if (RootShell.isRootAvailable()) RootShell.getMainPid(latest.packageName, latest.userId) else -1
            if (existingPid <= 0) {
                handleStartOne(latest.id, isRejoin = false)
                if (index < list.lastIndex && !cancelStaggerFlag && !shuttingDown) {
                    val startWaitAt = System.currentTimeMillis()
                    while (!cancelStaggerFlag && !shuttingDown) {
                        val elapsed = System.currentTimeMillis() - startWaitAt
                        val st = SessionRuntimeState.runtimeById[latest.id]?.state
                        if ((st == InstanceState.IN_GAME && elapsed >= minWaitMs) || elapsed >= maxWaitMs) {
                            break
                        }
                        try {
                            Thread.sleep(1000L)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
            }
        }
    }

    private fun handleRejoinAll() {
        val list = repository.loadInstances().filter { it.isRunning }
        val settings = repository.loadGlobalSettings()
        for ((index, item) in list.withIndex()) {
            if (cancelStaggerFlag || shuttingDown || Thread.currentThread().isInterrupted) break
            handleStartOne(item.id, isRejoin = true)
            if (index < list.lastIndex && !cancelStaggerFlag && !shuttingDown) {
                try {
                    Thread.sleep(settings.staggerDelaySec.coerceIn(3, 60) * 1000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun handleStopAll() {
        val list = repository.loadInstances()
        val hasRoot = RootShell.isRootAvailable()
        for (inst in list) {
            if (hasRoot) {
                for (pid in RootShell.getAllPids(inst.packageName, inst.userId)) {
                    SystemTelemetry.ensureResumed(pid)
                }
                RootShell.forceStop(inst.packageName, inst.userId)
                DaemonClient.releaseVirtualDisplay(inst.id)
            }
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                state = InstanceState.STOPPED,
                statusNote = "Stopped"
            )
            repository.updateInstance(inst.id) { cur ->
                cur.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
            }
        }
        releaseWakeLock()
        updateNotification(0, list.size)
        postUiRefresh()
    }

    private fun handleStartOne(instanceId: String, isRejoin: Boolean) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        val now = System.currentTimeMillis()
        val hasRoot = RootShell.isRootAvailable(forceRefresh = true)
        SessionRuntimeState.rootAvailable = hasRoot

        if (!hasRoot) {
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                state = InstanceState.ERROR,
                statusNote = "Root (su) access denied"
            )
            repository.updateInstance(inst.id) { cur ->
                cur.copy(isRunning = false, statusText = "Root access required")
            }
            postUiRefresh()
            return
        }

        RootShell.applyMultiInstanceSystemTweaks()
        RootShell.whitelistDoze(inst.packageName, inst.userId)
        if (isRejoin) {
            for (oldPid in RootShell.getAllPids(inst.packageName, inst.userId)) {
                SystemTelemetry.ensureResumed(oldPid)
            }
            RootShell.forceStop(inst.packageName, inst.userId)
            Thread.sleep(400L)
        }

        val settings = repository.loadGlobalSettings()
        RobloxLogWatcher.clearPackage(inst.packageName, inst.userId)
        if (settings.forceLowGraphicsXml) {
            RootShell.patchLowGraphicsXml(inst.packageName, inst.userId)
        }
        SessionRuntimeState.daemonConnected = DaemonClient.ensureRunning(this)
        val targetLink = inst.placeIdOrLink.ifBlank { settings.defaultTargetLink }
        // Default to Landscape (16:9) so MainGameActivity never bounces on rotation pause
        val initialPortrait = inst.orientationMode == 1
        val (dw, dh, ddpi) = computeDimensions(inst, initialPortrait)

        val displayId = if (SessionRuntimeState.daemonConnected) {
            DaemonClient.ensureVirtualDisplay(this, inst.id, dw, dh, ddpi)
        } else {
            -1
        }

        if (displayId <= 0) {
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                state = InstanceState.ERROR,
                statusNote = "VirtualDisplay unavailable"
            )
            repository.updateInstance(inst.id) { cur ->
                cur.copy(isRunning = false, virtualDisplayId = -1, statusText = "VirtualDisplay unavailable")
            }
            postUiRefresh()
            return
        }

        // Stage 1: Cold-launch Roblox launcher strictly onto VirtualDisplay
        val launched = RootShell.launchOnDisplay(
            context = this,
            packageName = inst.packageName,
            userId = inst.userId,
            displayId = displayId
        )

        // Stage 2: Warm deep-link delivery (6.5s later) without CLEAR_TASK so game join doesn't bounce
        if (launched && targetLink.isNotBlank()) {
            worker.schedule({
                if (!shuttingDown) {
                    val fresh = repository.loadInstances().find { it.id == inst.id }
                    if (fresh?.isRunning == true) {
                        RootShell.deliverDeepLinkOnDisplay(
                            context = this,
                            packageName = fresh.packageName,
                            userId = fresh.userId,
                            targetInput = targetLink,
                            displayId = displayId
                        )
                    }
                }
            }, 6500L, TimeUnit.MILLISECONDS)
        }

        val prevRt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)
        val newRejoinCount = if (isRejoin) inst.rejoinCount + 1 else inst.rejoinCount
        val state = if (launched) {
            if (isRejoin) InstanceState.REJOINING else InstanceState.STARTING
        } else {
            InstanceState.ERROR
        }
        val username = inst.robloxUsername.ifBlank { RootShell.detectRobloxUsername(inst.packageName, inst.userId).orEmpty() }

        SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
            displayId = displayId,
            frameWidth = dw,
            frameHeight = dh,
            isPortrait = initialPortrait,
            detectedUsername = username,
            state = state,
            isAutoTapping = inst.autoTapEnabled,
            lastLaunchEpochMs = now,
            lastRejoinEpochMs = if (isRejoin) now else prevRt.lastRejoinEpochMs,
            startedAtEpochMs = now,
            lastTapEpochMs = now,
            rejoinCount = newRejoinCount,
            statusNote = if (launched) {
                "Starting (VD #$displayId)"
            } else {
                "Failed to launch ${inst.packageName}"
            }
        )

        repository.updateInstance(inst.id) { cur ->
            cur.copy(
                isRunning = launched,
                virtualDisplayId = displayId,
                rejoinCount = newRejoinCount,
                robloxUsername = username.ifBlank { cur.robloxUsername },
                startedAtEpochMs = now,
                statusText = SessionRuntimeState.runtimeById[inst.id]?.statusNote ?: "Starting"
            )
        }
        postUiRefresh()
    }

    private fun handleStopOne(instanceId: String) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        if (RootShell.isRootAvailable()) {
            for (pid in RootShell.getAllPids(inst.packageName, inst.userId)) {
                SystemTelemetry.ensureResumed(pid)
            }
            RootShell.forceStop(inst.packageName, inst.userId)
            DaemonClient.releaseVirtualDisplay(inst.id)
        }

        SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
            instanceId = inst.id,
            state = InstanceState.STOPPED,
            statusNote = "Stopped"
        )
        repository.updateInstance(inst.id) { cur ->
            cur.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
        }
        postUiRefresh()
    }

    private fun handleRotateOne(instanceId: String) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        val rt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)
        val nextPortrait = !rt.isPortrait
        val nextOriMode = if (nextPortrait) 1 else 2

        val updated = repository.updateInstance(inst.id) { cur ->
            cur.copy(orientationMode = nextOriMode)
        } ?: inst

        val (rw, rh, rdpi) = computeDimensions(updated, nextPortrait)
        if (rt.displayId > 0 && SessionRuntimeState.daemonConnected) {
            if (DaemonClient.resizeVirtualDisplay(inst.id, rw, rh, rdpi)) {
                SessionRuntimeState.runtimeById[inst.id] = rt.copy(
                    frameWidth = rw,
                    frameHeight = rh,
                    isPortrait = nextPortrait,
                    latestFrame = null
                )
            }
        }
        postUiRefresh()
    }

    private fun handleTestTapOne(instanceId: String) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        val rt = SessionRuntimeState.runtimeById[instanceId] ?: return
        val displayId = rt.displayId.takeIf { it > 0 } ?: inst.virtualDisplayId
        if (displayId <= 0 && !RootShell.isRootAvailable()) return
        val points = inst.tapPoints.ifEmpty { return }
        val tp = points[rt.tapCycleIndex % points.size]
        val w = rt.frameWidth.coerceAtLeast(320)
        val h = rt.frameHeight.coerceAtLeast(240)
        val tapX = (tp.xRatio * w).toInt().coerceAtLeast(1)
        val tapY = (tp.yRatio * h).toInt().coerceAtLeast(1)
        val sent = RootShell.sendExactTap(displayId, tapX, tapY)
        if (sent) {
            val now = System.currentTimeMillis()
            SessionRuntimeState.runtimeById[instanceId] = rt.copy(
                tapCycleIndex = rt.tapCycleIndex + 1,
                tapCount = rt.tapCount + 1,
                lastTapEpochMs = now,
                lastAutoTapAtMs = now,
                nextTapInSec = inst.tapIntervalSec,
                statusNote = "Tap OK (#${rt.tapCount + 1})"
            )
            postUiRefresh()
        }
    }

    private fun handleJumpMain(instanceId: String) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return

        if (RootShell.isRootAvailable()) {
            RootShell.launchOnMainDisplayExplicit(inst.packageName, inst.userId)
        } else {
            runCatching {
                packageManager.getLaunchIntentForPackage(inst.packageName)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(it)
                }
            }
        }

        if (canDrawOverlay()) {
            mainHandler.post {
                runCatching {
                    startService(Intent(this, FloatingReturnService::class.java))
                }
            }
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
            .setContentTitle(getString(R.string.app_name))
            .setContentText("$activeCount/$totalCount active • Monitor running")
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
        const val ACTION_START_SELECTED = "com.kenshi.multimanager.ACTION_START_SELECTED"
        const val ACTION_STOP_ALL = "com.kenshi.multimanager.ACTION_STOP_ALL"
        const val ACTION_REJOIN_ALL = "com.kenshi.multimanager.ACTION_REJOIN_ALL"
        const val ACTION_START_ONE = "com.kenshi.multimanager.ACTION_START_ONE"
        const val ACTION_STOP_ONE = "com.kenshi.multimanager.ACTION_STOP_ONE"
        const val ACTION_REJOIN_ONE = "com.kenshi.multimanager.ACTION_REJOIN_ONE"
        const val ACTION_JUMP_MAIN = "com.kenshi.multimanager.ACTION_JUMP_MAIN"
        const val ACTION_ROTATE_ONE = "com.kenshi.multimanager.ACTION_ROTATE_ONE"
        const val ACTION_TEST_TAP_ONE = "com.kenshi.multimanager.ACTION_TEST_TAP_ONE"
        const val EXTRA_INSTANCE_ID = "extra_instance_id"
        const val EXTRA_SELECTED_IDS = "extra_selected_ids"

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

        fun sendStartSelected(context: Context, selectedIds: ArrayList<String>) {
            val intent = Intent(context, InstanceMonitorService::class.java).apply {
                this.action = ACTION_START_SELECTED
                putStringArrayListExtra(EXTRA_SELECTED_IDS, selectedIds)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startOrUpdate(context: Context) {
            sendCommand(context, "SYNC", null)
        }
    }
}
