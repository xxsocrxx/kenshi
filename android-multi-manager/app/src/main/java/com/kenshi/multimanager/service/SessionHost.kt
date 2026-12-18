package com.kenshi.multimanager.service

import android.app.Activity
import android.app.ActivityManager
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
import android.os.Process
import androidx.core.app.NotificationCompat
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.R
import com.kenshi.multimanager.adb.AdbRootBridge
import com.kenshi.multimanager.data.AccountRepository
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.GlobalSettings
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.root.DisplaySurfaceBridge
import com.kenshi.multimanager.root.LogEventType
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.SystemTelemetry
import com.kenshi.multimanager.session.InstanceScreenController
import com.kenshi.multimanager.session.RobloxStateParser
import com.kenshi.multimanager.util.DiscordWebhookSender
import com.kenshi.multimanager.util.RobloxApiHelper
import com.kenshi.multimanager.util.SessionLogger
import com.kenshi.multimanager.vault.CryptoVault
import org.json.JSONObject
import top.niunaijun.blackbox.BlackBoxCore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.system.exitProcess

/**
 * Unified foreground session orchestrator modeled after Midnight's SessionHost + BlackBox controller:
 * - Launches isolated BlackBox virtual slots onto per-instance VirtualDisplays
 * - Memory Guard (/proc/meminfo MemAvailable check + up to 45s wait + pageOutAnon / trimNativeHeap)
 * - Focus Boost & native eglSwapBuffers Frame Limiter + hidden CPU priority
 * - Triple-source RobloxStateParser + Presence API cross-check
 * - Auto-Rejoin, Timed Restart, Stall Watch, In-Game Auto-Clicker, & Discord Webhook alerts
 */
class SessionHost : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val actionExecutor = Executors.newSingleThreadExecutor()

    private lateinit var repository: InstanceRepository
    private lateinit var accountRepository: AccountRepository
    private var wakeLock: PowerManager.WakeLock? = null
    private var monitorFuture: ScheduledFuture<*>? = null

    @Volatile
    private var staggerThread: Thread? = null

    @Volatile
    private var cancelStaggerFlag = false

    @Volatile
    private var shuttingDown = false

    private var tickSeq = 0
    private val trimSeqCounter = AtomicLong(1L)
    private var lastPeriodicTrimMs = 0L
    private var lastPresenceCheckMs = 0L
    private val prevProcTicks = ConcurrentHashMap<Int, Pair<Long, Long>>()
    private var prevSysTotal = 0L
    private var prevSysIdle = 0L

    override fun onCreate() {
        super.onCreate()
        SessionLogger.init(this)
        DiscordWebhookSender.init(this)
        repository = InstanceRepository(this)
        accountRepository = AccountRepository(this)
        ensureChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kenshi::SessionHostLock").apply {
            setReferenceCounted(false)
        }

        actionExecutor.execute {
            val settings = repository.loadGlobalSettings()
            val hasRoot = RootShell.isRootAvailable(forceRefresh = true)
            SessionRuntimeState.rootAvailable = hasRoot
            SessionRuntimeState.screenBridgeStatus = AdbRootBridge.probeConnectionStatus(settings.screenConnectionMode, settings.adbPort)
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
                val ids = intent.getStringArrayListExtra(EXTRA_SELECTED_IDS)?.toSet().orEmpty()
                if (ids.isNotEmpty()) launchStaggerWorker { handleStartAll(ids) }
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
            ACTION_ROTATE_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleRotateOne(id) }
            }
            ACTION_TEST_TAP_ONE -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) actionExecutor.execute { handleTestTapOne(id) }
            }
            ACTION_TRIM_RAM_NOW -> {
                actionExecutor.execute { triggerRamTrimAcrossAll(swapOut = true) }
            }
            ACTION_INSTANT_FOCUS -> {
                val id = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
                if (id.isNotBlank()) {
                    actionExecutor.execute { updateVirtualControlFiles(repository.loadInstances(), repository.loadGlobalSettings(), trimNow = false) }
                }
            }
        }

        ensureMonitorLoopRunning()
        return START_NOT_STICKY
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
        staggerThread = Thread({ runCatching { block() } }, "KenshiStaggerWorker").apply { start() }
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
        }, 900L, 2500L, TimeUnit.MILLISECONDS)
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

        if (anyRunning) acquireWakeLock() else releaseWakeLock()

        val hasRoot = RootShell.isRootAvailable()
        SessionRuntimeState.rootAvailable = hasRoot
        if (hasRoot && anyRunning && !DaemonClient.pingDisplay()) {
            SessionRuntimeState.daemonConnected = DaemonClient.ensureRunning(this)
        }

        // Probe BlackBox sandbox processes running under our own UID (:p0..:p49) cleanly via ActivityManager
        val pidByUser = scanVirtualProcessMetrics()

        // Sync control files (Focus Boost, Frame Limiter, Priority, Periodic 5-min RAM Trim)
        val shouldTrim5Min = settings.periodicRamTrim5Min && (now - lastPeriodicTrimMs >= 300_000L)
        if (shouldTrim5Min && anyRunning) {
            lastPeriodicTrimMs = now
        }
        updateVirtualControlFiles(list, settings, trimNow = shouldTrim5Min)

        // Update global CPU/RAM telemetry
        if (tickSeq % 2 == 0) {
            SessionRuntimeState.telemetry = SystemTelemetry.readSystemSnapshot()
        }

        // Check rotated cookies from BlackBox CryptoVault
        syncRotatedCookiesFromVault(list)

        var inGameCount = 0
        val idlePaused = SessionRuntimeState.isIdleDrawPaused(settings.idleDrawStop3Min)

        for (inst in list) {
            if (!inst.isRunning) {
                if (SessionRuntimeState.runtimeById[inst.id]?.state != InstanceState.STOPPED) {
                    SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                        instanceId = inst.id,
                        userId = inst.userId,
                        state = InstanceState.STOPPED,
                        statusNote = "Stopped"
                    )
                }
                continue
            }

            val procInfo = pidByUser[inst.userId]
            val prevRt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id, userId = inst.userId)
            val isFocused = SessionRuntimeState.activeFocusedInstanceId == inst.id
            InstanceScreenController.setIdleDrawPaused(inst.id, idlePaused && !isFocused)

            if (procInfo != null && procInfo.pid > 0) {
                val pid = procInfo.pid
                val procCpu = procInfo.cpuPct
                val procRamMb = procInfo.ramMb
                val logResult = RobloxStateParser.poll(inst.packageName, inst.userId, pid, hasRoot)

                var nextState = prevRt.state
                var nextReason = prevRt.lastLogReason
                var nextTeleportSince = prevRt.teleportingSinceMs
                var nextHasTeleported = prevRt.hasTeleportedYet
                var nextPlaceEnteredAtMs = prevRt.placeEnteredAtMs

                val discoveredPlace = logResult.placeId.ifBlank { prevRt.currentPlaceId }
                if (discoveredPlace.isNotBlank() && discoveredPlace != inst.lastKnownPlaceId) {
                    repository.updateInstance(inst.id) { cur -> cur.copy(lastKnownPlaceId = discoveredPlace) }
                }

                when (logResult.event) {
                    LogEventType.UPDATE_REQUIRED -> {
                        nextState = InstanceState.UPDATE_REQUIRED
                        nextReason = logResult.reason
                    }
                    LogEventType.DISCONNECTED -> {
                        nextState = InstanceState.DISCONNECTED
                        nextReason = logResult.reason
                        SessionLogger.log(inst.accountLabel, "Disconnect: ${logResult.reason}")
                        if (settings.discordWebhookUrl.isNotBlank()) {
                            DiscordWebhookSender.sendEventAsync(
                                settings.discordWebhookUrl,
                                "${inst.accountLabel} Disconnected",
                                "Reason: ${logResult.reason}\nSlot: #${inst.userId}",
                                0xEF4444
                            )
                        }
                        if (inst.autoRejoin && (now - prevRt.lastRejoinEpochMs) > 15_000L) {
                            val overridePlace = if (inst.rejoinLastPlace && discoveredPlace.isNotBlank()) discoveredPlace else null
                            SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                                state = InstanceState.REJOINING,
                                lastLogReason = nextReason,
                                statusNote = "Rejoining (${logResult.reason})"
                            )
                            repository.updateInstance(inst.id) { cur ->
                                cur.copy(rejoinCount = cur.rejoinCount + 1, statusText = "Rejoining...")
                            }
                            handleStartOne(inst.id, isRejoin = true, rejoinOverridePlaceId = overridePlace)
                            continue
                        }
                    }
                    LogEventType.TELEPORTING -> {
                        nextState = InstanceState.TELEPORTING
                        nextTeleportSince = now
                        nextHasTeleported = true
                        nextPlaceEnteredAtMs = now
                        nextReason = "Teleporting"
                    }
                    LogEventType.JOINED_GAME -> {
                        nextState = InstanceState.IN_GAME
                        nextPlaceEnteredAtMs = now
                        nextReason = "In game"
                    }
                    LogEventType.NONE -> {
                        val sinceLaunch = now - prevRt.lastLaunchEpochMs
                        if (nextState == InstanceState.TELEPORTING && now - nextTeleportSince > 15_000L) {
                            nextState = InstanceState.IN_GAME
                        } else if ((nextState == InstanceState.STARTING || nextState == InstanceState.REJOINING || nextState == InstanceState.QUEUED) &&
                            sinceLaunch > 14_000L && procRamMb > 180
                        ) {
                            nextState = if (inst.placeIdOrLink.isBlank() && discoveredPlace.isBlank()) {
                                InstanceState.ON_HOME
                            } else {
                                InstanceState.JOINING
                            }
                        } else if (nextState == InstanceState.JOINING && sinceLaunch > 28_000L && procRamMb > 260) {
                            nextState = InstanceState.IN_GAME
                        }
                    }
                }

                if (nextState == InstanceState.IN_GAME) inGameCount += 1

                var displayId = InstanceScreenController.getDisplayId(inst.id)
                var curW = prevRt.frameWidth
                var curH = prevRt.frameHeight
                var curPortrait = inst.orientationMode == 1
                if (displayId <= 0) {
                    val (dw, dh, ddpi) = computeDimensions(inst, curPortrait)
                    displayId = InstanceScreenController.ensureVirtualDisplay(this, inst.id, inst.userId, dw, dh, ddpi)
                    if (displayId > 0) {
                        curW = dw
                        curH = dh
                        repository.updateInstance(inst.id) { cur -> cur.copy(virtualDisplayId = displayId) }
                    }
                }

                val isUserActiveHere = isFocused || (now - prevRt.lastUserTouchEpochMs) < 30_000L

                // Scheduled Timed Restart
                if (inst.scheduledRejoinMinutes > 0 && prevRt.startedAtEpochMs > 0L && !isUserActiveHere) {
                    if ((now - prevRt.startedAtEpochMs) >= inst.scheduledRejoinMinutes * 60_000L &&
                        (now - prevRt.lastRejoinEpochMs) > 25_000L
                    ) {
                        SessionLogger.log(inst.accountLabel, "Timed restart (${inst.scheduledRejoinMinutes}m)")
                        handleStartOne(inst.id, isRejoin = true)
                        continue
                    }
                }

                // Stall Watch
                if (inst.stallWatchMinutes > 0 && nextHasTeleported && !isUserActiveHere && nextPlaceEnteredAtMs > 0L) {
                    if ((now - nextPlaceEnteredAtMs) >= inst.stallWatchMinutes * 60_000L &&
                        (now - prevRt.lastRejoinEpochMs) > 25_000L
                    ) {
                        SessionLogger.log(inst.accountLabel, "Stall watch triggered (${inst.stallWatchMinutes}m)")
                        handleStartOne(inst.id, isRejoin = true)
                        continue
                    }
                }

                // Safe Auto-Clicker
                val freshConfig = repository.loadInstances().find { it.id == inst.id } ?: inst
                var nextLastTap = prevRt.lastTapEpochMs
                var nextLastAutoTap = prevRt.lastAutoTapAtMs
                var nextTapIndex = prevRt.tapCycleIndex
                var nextTapCount = prevRt.tapCount
                val intervalMs = freshConfig.tapIntervalMs.coerceIn(100L, 900_000L)
                val effectiveLastTap = if (prevRt.lastTapEpochMs == 0L) prevRt.lastLaunchEpochMs else prevRt.lastTapEpochMs
                var remainingSec = (((intervalMs - (now - effectiveLastTap)).coerceAtLeast(0L) + 999L) / 1000L).toInt()
                val userTouchCooldown = (now - prevRt.lastUserTouchEpochMs) < 8000L

                val stateAllowsTap = if (freshConfig.tapOnlyInGame) {
                    nextState == InstanceState.IN_GAME
                } else {
                    nextState != InstanceState.STOPPED && nextState != InstanceState.DISCONNECTED && nextState != InstanceState.UPDATE_REQUIRED
                }
                val placeMatchesLock = !settings.globalTapPlaceLock ||
                    freshConfig.tapRecordedPlaceId.isBlank() ||
                    discoveredPlace.isBlank() ||
                    freshConfig.tapRecordedPlaceId == discoveredPlace

                if (freshConfig.autoTapEnabled &&
                    stateAllowsTap &&
                    placeMatchesLock &&
                    !userTouchCooldown &&
                    displayId > 0 &&
                    (now - effectiveLastTap >= intervalMs)
                ) {
                    val points = freshConfig.tapPoints
                    if (points.isNotEmpty()) {
                        val tp = points[nextTapIndex % points.size]
                        nextTapIndex += 1
                        val tapX = (tp.xRatio * curW).toInt()
                        val tapY = (tp.yRatio * curH).toInt()
                        DisplaySurfaceBridge.injectTouch(displayId, "tap", tapX.toFloat(), tapY.toFloat(), 0L)
                        nextTapCount += 1
                        nextLastTap = now
                        nextLastAutoTap = now
                        remainingSec = ((intervalMs + 999L) / 1000L).toInt()
                    }
                }

                val uiFps = DisplaySurfaceBridge.getMeasuredUiFps(inst.id)
                val parkedFps = InstanceScreenController.getParkedFps(inst.id)
                val liveFps = if (uiFps > 0) uiFps else parkedFps

                SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                    userId = inst.userId,
                    pid = pid,
                    displayId = displayId,
                    cpuPercent = procCpu,
                    ramUsedMb = procRamMb,
                    fps = liveFps,
                    frameWidth = curW,
                    frameHeight = curH,
                    isPortrait = curPortrait,
                    currentPlaceId = discoveredPlace,
                    placeEnteredAtMs = nextPlaceEnteredAtMs,
                    hasTeleportedYet = nextHasTeleported,
                    state = nextState,
                    isAutoTapping = freshConfig.autoTapEnabled,
                    lastTapEpochMs = nextLastTap,
                    tapCycleIndex = nextTapIndex,
                    tapCount = nextTapCount,
                    nextTapInSec = if (freshConfig.autoTapEnabled && stateAllowsTap) remainingSec else 0,
                    lastAutoTapAtMs = nextLastAutoTap,
                    teleportingSinceMs = nextTeleportSince,
                    lastLogReason = nextReason,
                    statusNote = nextState.label
                )
            } else {
                val sinceLaunch = now - prevRt.lastLaunchEpochMs
                if (prevRt.lastLaunchEpochMs > 0L && sinceLaunch < 30_000L) {
                    SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
                        pid = -1,
                        cpuPercent = 0,
                        ramUsedMb = 0,
                        fps = 0,
                        state = InstanceState.STARTING,
                        statusNote = "Starting (${sinceLaunch / 1000L}s)"
                    )
                } else if (inst.autoRejoin && (now - prevRt.lastRejoinEpochMs) > 20_000L) {
                    SessionLogger.log(inst.accountLabel, "Process missing -> Auto-rejoining")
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
                        fps = 0,
                        state = InstanceState.DISCONNECTED,
                        statusNote = "Process exited"
                    )
                }
            }
        }

        // Cross-check online presence every 45 seconds when accounts are assigned
        if (now - lastPresenceCheckMs >= 45_000L) {
            lastPresenceCheckMs = now
            refreshPresenceAsync(list)
        }

        updateNotification(inGameCount, list.size)
        postUiRefresh()
    }

    private fun refreshPresenceAsync(list: List<InstanceConfig>) {
        val accounts = accountRepository.loadAccounts()
        val assignedAccs = list.filter { it.isRunning && it.assignedAccountId.isNotBlank() }
            .mapNotNull { inst -> accounts.find { it.id == inst.assignedAccountId } }
        val userIds = assignedAccs.map { it.robloxUserId }.filter { it > 0L }
        if (userIds.isEmpty()) return
        actionExecutor.execute {
            val pres = RobloxApiHelper.fetchPresence(userIds, assignedAccs.firstOrNull()?.cookie)
            if (pres.isEmpty()) return@execute
            var changed = false
            val updatedAccounts = accounts.map { acc ->
                val p = pres[acc.robloxUserId]
                if (p != null) {
                    changed = true
                    acc.copy(
                        presenceText = when (p.presenceType) {
                            2 -> "In game"
                            1 -> "Online"
                            else -> "Offline"
                        },
                        presencePlaceId = if (p.placeId > 0L) p.placeId.toString() else acc.presencePlaceId
                    )
                } else acc
            }
            if (changed) accountRepository.saveAccounts(updatedAccounts)
        }
    }

    private fun syncRotatedCookiesFromVault(list: List<InstanceConfig>) {
        val accs = accountRepository.loadAccounts()
        var dirty = false
        val updated = accs.map { acc ->
            val inst = list.find { it.assignedAccountId == acc.id } ?: return@map acc
            val vaultPair = CryptoVault.readInstanceCookie(this, inst.userId) ?: return@map acc
            if (vaultPair.first != acc.cookie && vaultPair.first.startsWith("_|WARNING:")) {
                dirty = true
                acc.copy(cookie = vaultPair.first)
            } else acc
        }
        if (dirty) accountRepository.saveAccounts(updated)
    }

    private fun updateVirtualControlFiles(
        instances: List<InstanceConfig>,
        settings: GlobalSettings,
        trimNow: Boolean
    ) {
        val dir = File(filesDir, "kenshi_ctrl").apply { mkdirs() }
        val trimSeq = if (trimNow) trimSeqCounter.incrementAndGet() else trimSeqCounter.get()
        val focusedId = SessionRuntimeState.activeFocusedInstanceId

        for (inst in instances) {
            val isFocused = focusedId == inst.id
            val boostHere = settings.focusBoostEnabled && isFocused
            val fpsLimit = when {
                boostHere -> 0
                !settings.frameLimiterBg -> 0
                else -> inst.performanceProfile.bgFpsLimit
            }
            val nice = when {
                boostHere -> 0
                settings.lowerHiddenCpu -> inst.performanceProfile.niceLevel
                else -> 0
            }
            val obj = JSONObject()
                .put("frameLimiter", settings.frameLimiterBg && !boostHere)
                .put("fpsLimit", fpsLimit)
                .put("nice", nice)
                .put("lowGfx", settings.forceLowGraphicsXml)
                .put("muteAudio", settings.muteBackgroundAudio)
                .put("trimSeq", trimSeq)
                .put("swapOut", settings.swapOutUnwatched && !isFocused)
            runCatching {
                File(dir, "u_${inst.userId}.json").writeText(obj.toString(), Charsets.UTF_8)
            }
        }
    }

    private fun triggerRamTrimAcrossAll(swapOut: Boolean) {
        val dir = File(filesDir, "kenshi_ctrl").apply { mkdirs() }
        val seq = trimSeqCounter.incrementAndGet()
        val settings = repository.loadGlobalSettings()
        for (inst in repository.loadInstances()) {
            val isFocused = SessionRuntimeState.activeFocusedInstanceId == inst.id
            val obj = JSONObject()
                .put("frameLimiter", settings.frameLimiterBg && !isFocused)
                .put("fpsLimit", if (isFocused) 0 else inst.performanceProfile.bgFpsLimit)
                .put("nice", if (isFocused) 0 else inst.performanceProfile.niceLevel)
                .put("lowGfx", settings.forceLowGraphicsXml)
                .put("muteAudio", settings.muteBackgroundAudio)
                .put("trimSeq", seq)
                .put("swapOut", swapOut && !isFocused)
            runCatching {
                File(dir, "u_${inst.userId}.json").writeText(obj.toString(), Charsets.UTF_8)
            }
        }
        SessionLogger.log("MEM", "Triggered RAM trim & swap-out across instances")
    }

    private data class VProcMetrics(val pid: Int, val cpuPct: Int, val ramMb: Int)

    private fun scanVirtualProcessMetrics(): Map<Int, VProcMetrics> {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val livePids = HashSet<Int>()
        am.runningAppProcesses.orEmpty().forEach { livePids.add(it.pid) }

        var sysTotal = 0L
        runCatching {
            val line = File("/proc/stat").bufferedReader().use { it.readLine() }.orEmpty()
            if (line.startsWith("cpu ")) {
                val nums = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
                if (nums.size >= 4) sysTotal = nums.sum()
            }
        }

        val pidDir = File(filesDir, "kenshi_pids")
        val found = HashMap<Int, Int>() // userId -> pid
        for (inst in repository.loadInstances()) {
            if (!inst.isRunning) continue
            val f = File(pidDir, "u_${inst.userId}.json")
            if (!f.exists()) continue
            val pid = runCatching { JSONObject(f.readText(Charsets.UTF_8)).optInt("pid", -1) }.getOrDefault(-1)
            if (pid > 0 && (pid in livePids || File("/proc/$pid").exists())) {
                found[inst.userId] = pid
            }
        }
        if (found.isEmpty()) return emptyMap()

        val pids = found.values.toIntArray()
        val memInfos = runCatching { am.getProcessMemoryInfo(pids) }.getOrNull()
        val out = HashMap<Int, VProcMetrics>()
        for ((userId, pid) in found) {
            var cpuPct = 0
            if (sysTotal > 0L) {
                runCatching {
                    val raw = File("/proc/$pid/stat").readText()
                    val rp = raw.lastIndexOf(')')
                    if (rp > 0 && rp + 2 < raw.length) {
                        val fields = raw.substring(rp + 2).trim().split(Regex("\\s+"))
                        val ticks = (fields.getOrNull(11)?.toLongOrNull() ?: 0L) + (fields.getOrNull(12)?.toLongOrNull() ?: 0L)
                        val prev = prevProcTicks.put(pid, ticks to sysTotal)
                        if (prev != null && sysTotal > prev.second) {
                            val dSys = (sysTotal - prev.second).coerceAtLeast(1L)
                            val dProc = (ticks - prev.first).coerceAtLeast(0L)
                            cpuPct = ((dProc * 100.0) / dSys.toDouble()).toInt().coerceIn(0, 100)
                        }
                    }
                }
            }
            val idx = pids.indexOf(pid)
            val ramMb = if (memInfos != null && idx in memInfos.indices) (memInfos[idx].totalPss / 1024).coerceAtLeast(0) else 0
            out[userId] = VProcMetrics(pid, cpuPct, ramMb)
        }
        return out
    }

    /**
     * Memory Guard: waits up to 45s while asking background instances to trim RAM if MemAvailable is tight.
     */
    private fun waitForMemoryHeadroom() {
        val deadline = System.currentTimeMillis() + 45_000L
        while (!cancelStaggerFlag && !shuttingDown && System.currentTimeMillis() < deadline) {
            val snap = SystemTelemetry.readSystemSnapshot()
            val freeMb = ((snap.ramTotalGb - snap.ramUsedGb) * 1024f).toInt()
            if (freeMb >= 750 || snap.ramTotalGb <= 0f) return
            triggerRamTrimAcrossAll(swapOut = true)
            try {
                Thread.sleep(2500L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun handleStartAll(targetIds: Set<String>?) {
        val all = repository.loadInstances()
        val list = if (targetIds == null) all else all.filter { it.id in targetIds }
        val settings = repository.loadGlobalSettings()
        if (list.isEmpty()) return

        for (item in list) {
            if (!item.isRunning) {
                repository.updateInstance(item.id) { cur -> cur.copy(isRunning = true, statusText = "Queued...") }
            }
            val curState = SessionRuntimeState.runtimeById[item.id]?.state
            if (curState == null || curState == InstanceState.STOPPED) {
                SessionRuntimeState.runtimeById[item.id] = InstanceRuntime(
                    instanceId = item.id,
                    userId = item.userId,
                    state = InstanceState.QUEUED,
                    statusNote = "Queued..."
                )
            }
        }
        postUiRefresh()

        val staggerMs = settings.staggerDelaySec.coerceIn(5, 60) * 1000L
        for ((index, item) in list.withIndex()) {
            if (cancelStaggerFlag || shuttingDown || Thread.currentThread().isInterrupted) break
            val latest = repository.loadInstances().find { it.id == item.id } ?: continue
            if (!latest.isRunning) continue
            if (index > 0) waitForMemoryHeadroom()
            if (!BlackBoxCore.get().isPackageRunning(latest.packageName, latest.userId)) {
                handleStartOne(latest.id, isRejoin = false)
                if (index < list.lastIndex && !cancelStaggerFlag && !shuttingDown) {
                    val waitAt = System.currentTimeMillis()
                    while (!cancelStaggerFlag && !shuttingDown) {
                        val elapsed = System.currentTimeMillis() - waitAt
                        val st = SessionRuntimeState.runtimeById[latest.id]?.state
                        if ((st == InstanceState.IN_GAME && elapsed >= 6000L) || elapsed >= staggerMs) break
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
                    Thread.sleep(settings.staggerDelaySec.coerceIn(5, 60) * 1000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun handleStopAll() {
        val list = repository.loadInstances()
        for (inst in list) {
            DisplaySurfaceBridge.detachSurface(inst.id)
            DisplaySurfaceBridge.clearUiFps(inst.id)
            InstanceScreenController.stopVirtualizedPackage(inst.packageName, inst.userId)
            InstanceScreenController.releaseDisplay(inst.id, inst.userId)
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                userId = inst.userId,
                state = InstanceState.STOPPED,
                statusNote = "Stopped"
            )
            repository.updateInstance(inst.id) { cur ->
                cur.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
            }
        }
        SessionLogger.log("SYS", "Stopped all instances (${list.size})")
        releaseWakeLock()
        updateNotification(0, list.size)
        postUiRefresh()
    }

    private fun handleStartOne(
        instanceId: String,
        isRejoin: Boolean,
        rejoinOverridePlaceId: String? = null
    ) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        val now = System.currentTimeMillis()

        // Ensure package is cloned into this BlackBox userId before launching
        val (installedOk, installMsg) = InstanceScreenController.ensurePackageInstalled(this, inst.packageName, inst.userId)
        if (!installedOk) {
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                userId = inst.userId,
                state = InstanceState.ERROR,
                statusNote = installMsg
            )
            repository.updateInstance(inst.id) { cur ->
                cur.copy(isRunning = false, statusText = installMsg)
            }
            postUiRefresh()
            return
        }

        if (isRejoin) {
            InstanceScreenController.stopVirtualizedPackage(inst.packageName, inst.userId)
            Thread.sleep(450L)
        }

        // Write assigned account cookie into encrypted CryptoVault before BlackBox launches the app
        if (inst.assignedAccountId.isNotBlank()) {
            val acc = accountRepository.loadAccounts().find { it.id == inst.assignedAccountId }
            if (acc != null) {
                CryptoVault.writeInstanceCookie(this, inst.userId, acc.cookie)
                val cHash = AccountRepository.cookieHash(acc.cookie)
                if (cHash != inst.lastInjectedCookieHash || inst.robloxUsername.isBlank()) {
                    repository.updateInstance(inst.id) { cur ->
                        cur.copy(lastInjectedCookieHash = cHash, robloxUsername = acc.username.ifBlank { cur.robloxUsername })
                    }
                }
            }
        }

        val settings = repository.loadGlobalSettings()
        updateVirtualControlFiles(repository.loadInstances(), settings, trimNow = false)
        RobloxStateParser.clearSlot(inst.userId, inst.packageName)

        val initialPortrait = inst.orientationMode == 1
        val (dw, dh, ddpi) = computeDimensions(inst, initialPortrait)
        val displayId = InstanceScreenController.ensureVirtualDisplay(this, inst.id, inst.userId, dw, dh, ddpi)
        if (displayId <= 0) {
            SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                instanceId = inst.id,
                userId = inst.userId,
                state = InstanceState.ERROR,
                statusNote = "VirtualDisplay unavailable"
            )
            postUiRefresh()
            return
        }

        val launched = InstanceScreenController.launchVirtualizedApp(inst.packageName, inst.userId, displayId)

        val rawDefault = inst.placeIdOrLink.ifBlank { settings.defaultTargetLink }
        val targetLink = if (!rejoinOverridePlaceId.isNullOrBlank()) rejoinOverridePlaceId else rawDefault
        if (launched && targetLink.isNotBlank()) {
            worker.schedule({
                if (!shuttingDown) {
                    val fresh = repository.loadInstances().find { it.id == inst.id }
                    if (fresh?.isRunning == true) {
                        val delivered = InstanceScreenController.deliverDeepLink(
                            fresh.packageName,
                            fresh.userId,
                            displayId,
                            targetLink
                        )
                        if (!delivered && !rejoinOverridePlaceId.isNullOrBlank() && rawDefault.isNotBlank()) {
                            InstanceScreenController.deliverDeepLink(
                                fresh.packageName,
                                fresh.userId,
                                displayId,
                                rawDefault
                            )
                        }
                    }
                }
            }, 6500L, TimeUnit.MILLISECONDS)
        }

        val prevRt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id, userId = inst.userId)
        val newRejoinCount = if (isRejoin) inst.rejoinCount + 1 else inst.rejoinCount
        SessionRuntimeState.runtimeById[inst.id] = prevRt.copy(
            userId = inst.userId,
            displayId = displayId,
            frameWidth = dw,
            frameHeight = dh,
            isPortrait = initialPortrait,
            detectedUsername = inst.robloxUsername,
            currentPlaceId = "",
            placeEnteredAtMs = now,
            hasTeleportedYet = false,
            state = if (launched) (if (isRejoin) InstanceState.REJOINING else InstanceState.STARTING) else InstanceState.ERROR,
            isAutoTapping = inst.autoTapEnabled,
            lastLaunchEpochMs = now,
            lastRejoinEpochMs = if (isRejoin) now else prevRt.lastRejoinEpochMs,
            startedAtEpochMs = now,
            lastTapEpochMs = now,
            rejoinCount = newRejoinCount,
            statusNote = if (launched) "Starting" else "Failed to launch"
        )

        repository.updateInstance(inst.id) { cur ->
            cur.copy(
                isRunning = launched,
                virtualDisplayId = displayId,
                rejoinCount = newRejoinCount,
                startedAtEpochMs = now,
                statusText = if (launched) "Starting" else "Launch failed"
            )
        }
        postUiRefresh()
    }

    private fun handleStopOne(instanceId: String) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        DisplaySurfaceBridge.detachSurface(inst.id)
        DisplaySurfaceBridge.clearUiFps(inst.id)
        InstanceScreenController.stopVirtualizedPackage(inst.packageName, inst.userId)
        InstanceScreenController.releaseDisplay(inst.id, inst.userId)
        SessionLogger.log(inst.accountLabel, "Stopped instance")
        SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
            instanceId = inst.id,
            userId = inst.userId,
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
        val rt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id, userId = inst.userId)
        val nextPortrait = !rt.isPortrait
        val nextOriMode = if (nextPortrait) 1 else 0
        val updated = repository.updateInstance(inst.id) { cur ->
            cur.copy(orientationMode = nextOriMode)
        } ?: inst
        val (rw, rh, rdpi) = computeDimensions(updated, nextPortrait)
        if (InstanceScreenController.resizeVirtualDisplay(inst.id, rw, rh, rdpi)) {
            SessionRuntimeState.runtimeById[inst.id] = rt.copy(
                frameWidth = rw,
                frameHeight = rh,
                isPortrait = nextPortrait
            )
        }
        postUiRefresh()
    }

    private fun handleTestTapOne(instanceId: String) {
        val inst = repository.loadInstances().find { it.id == instanceId } ?: return
        val rt = SessionRuntimeState.runtimeById[instanceId] ?: return
        val displayId = rt.displayId.takeIf { it > 0 } ?: InstanceScreenController.getDisplayId(inst.id)
        if (displayId <= 0) return
        val points = inst.tapPoints.ifEmpty { return }
        val tp = points[rt.tapCycleIndex % points.size]
        val w = rt.frameWidth.coerceAtLeast(320)
        val h = rt.frameHeight.coerceAtLeast(240)
        val tapX = (tp.xRatio * w).toInt().coerceAtLeast(1)
        val tapY = (tp.yRatio * h).toInt().coerceAtLeast(1)
        DisplaySurfaceBridge.injectTouch(displayId, "tap", tapX.toFloat(), tapY.toFloat(), 0L)
        val now = System.currentTimeMillis()
        SessionRuntimeState.runtimeById[instanceId] = rt.copy(
            tapCycleIndex = rt.tapCycleIndex + 1,
            tapCount = rt.tapCount + 1,
            lastTapEpochMs = now,
            lastAutoTapAtMs = now,
            nextTapInSec = inst.tapIntervalSec,
            statusNote = "Tap #${rt.tapCount + 1}"
        )
        postUiRefresh()
    }

    private fun acquireWakeLock() {
        runCatching {
            val wl = wakeLock ?: return
            if (!wl.isHeld) wl.acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            val wl = wakeLock ?: return
            if (wl.isHeld) wl.release()
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "Kenshi Session Host", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(inGameCount: Int, totalCount: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_kenshi_logo)
            .setContentTitle("Watching instances")
            .setContentText("$inGameCount / $totalCount active • Kenshi Cloner")
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(inGameCount: Int, totalCount: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(inGameCount, totalCount))
    }

    private fun postUiRefresh() {
        mainHandler.post { SessionRuntimeState.notifyChanged() }
    }

    companion object {
        const val CHANNEL_ID = "kenshi_session_host"
        const val NOTIFICATION_ID = 2001

        const val ACTION_MONITOR_ONLY = "com.kenshi.cloner.ACTION_MONITOR_ONLY"
        const val ACTION_START_ALL = "com.kenshi.cloner.ACTION_START_ALL"
        const val ACTION_START_SELECTED = "com.kenshi.cloner.ACTION_START_SELECTED"
        const val ACTION_REJOIN_ALL = "com.kenshi.cloner.ACTION_REJOIN_ALL"
        const val ACTION_STOP_ALL = "com.kenshi.cloner.ACTION_STOP_ALL"
        const val ACTION_START_ONE = "com.kenshi.cloner.ACTION_START_ONE"
        const val ACTION_STOP_ONE = "com.kenshi.cloner.ACTION_STOP_ONE"
        const val ACTION_REJOIN_ONE = "com.kenshi.cloner.ACTION_REJOIN_ONE"
        const val ACTION_ROTATE_ONE = "com.kenshi.cloner.ACTION_ROTATE_ONE"
        const val ACTION_TEST_TAP_ONE = "com.kenshi.cloner.ACTION_TEST_TAP_ONE"
        const val ACTION_INSTANT_FOCUS = "com.kenshi.cloner.ACTION_INSTANT_FOCUS"
        const val ACTION_TRIM_RAM_NOW = "com.kenshi.cloner.ACTION_TRIM_RAM_NOW"

        const val EXTRA_INSTANCE_ID = "extra_instance_id"
        const val EXTRA_SELECTED_IDS = "extra_selected_ids"

        fun startMonitorOnly(context: Context) {
            dispatchAction(context, ACTION_MONITOR_ONLY)
        }

        fun dispatchAction(
            context: Context,
            action: String,
            instanceId: String? = null,
            selectedIds: ArrayList<String>? = null
        ) {
            val intent = Intent(context, SessionHost::class.java).apply {
                this.action = action
                if (!instanceId.isNullOrBlank()) putExtra(EXTRA_INSTANCE_ID, instanceId)
                if (!selectedIds.isNullOrEmpty()) putStringArrayListExtra(EXTRA_SELECTED_IDS, selectedIds)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun shutdownCompletely(activity: Activity) {
            val appCtx = activity.applicationContext
            val repo = InstanceRepository(appCtx)
            val list = repo.loadInstances()
            repo.markAllStoppedSync()

            runCatching { appCtx.stopService(Intent(appCtx, FloatingReturnService::class.java)) }
            runCatching { appCtx.stopService(Intent(appCtx, SessionHost::class.java)) }
            runCatching {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIFICATION_ID)
            }

            Thread {
                for (inst in list) {
                    InstanceScreenController.stopVirtualizedPackage(inst.packageName, inst.userId)
                    InstanceScreenController.releaseDisplay(inst.id, inst.userId)
                }
                runCatching { DaemonClient.shutdownDaemon() }
                runCatching { RootShell.shutdown() }
                activity.runOnUiThread {
                    runCatching { activity.finishAndRemoveTask() }
                    Thread {
                        Thread.sleep(150L)
                        Process.killProcess(Process.myPid())
                        exitProcess(0)
                    }.start()
                }
            }.start()
        }
    }
}
