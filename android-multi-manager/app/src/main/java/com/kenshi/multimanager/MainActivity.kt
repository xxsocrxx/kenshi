package com.kenshi.multimanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.databinding.ActivityMainBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.service.FloatingReturnService
import com.kenshi.multimanager.service.FullShutdownHelper
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.ui.CloneAppAdapter
import com.kenshi.multimanager.ui.FocusZoomDialog
import com.kenshi.multimanager.ui.InstanceAdapter
import com.kenshi.multimanager.ui.UiSwitchStyler
import com.kenshi.multimanager.util.InstalledCloneApp
import com.kenshi.multimanager.util.PackageScanner
import com.kenshi.multimanager.util.RobloxLinkParser
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: InstanceRepository
    private lateinit var instanceAdapter: InstanceAdapter
    private lateinit var cloneAdapter: CloneAppAdapter

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val touchExecutor = Executors.newSingleThreadExecutor()
    private val frameScheduler = Executors.newSingleThreadScheduledExecutor()
    private var frameFuture: ScheduledFuture<*>? = null

    private var instances: MutableList<InstanceConfig> = mutableListOf()
    private var detectedApps: List<InstalledCloneApp> = emptyList()
    private var currentViewMode: LiveViewMode = LiveViewMode.GRID
    private var currentNavTab: NavTab = NavTab.SESSIONS
    private var focusedInstanceId: String? = null
    private var gatewayVisible: Boolean = false
    private var activeZoomDialog: FocusZoomDialog? = null

    private enum class NavTab { SESSIONS, CLONES, SETTINGS }

    private val runtimeListener: () -> Unit = {
        refreshLiveUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = InstanceRepository(this)
        instances = repository.loadInstances()

        instanceAdapter = InstanceAdapter(
            items = instances,
            viewMode = currentViewMode,
            onToggleStart = { inst -> toggleInstanceRun(inst) },
            onRejoin = { inst -> triggerRejoin(inst) },
            onJumpMain = { inst -> jumpToInstance(inst) },
            onConfigure = { inst -> showConfigureDialog(inst) },
            onToggleAutoTapLive = { inst, enabled -> toggleAutoTapLive(inst, enabled) },
            onRotateInstance = { inst -> rotateInstance(inst) },
            onOpenZoom = { inst -> openZoomPopup(inst) },
            onFocusInstance = { inst ->
                focusedInstanceId = inst.id
                switchViewMode(LiveViewMode.FOCUS)
            },
            onTestTap = { inst ->
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_TEST_TAP_ONE, inst.id)
                Toast.makeText(this, "Tes Tap + Jump dikirim ke ${inst.accountLabel}", Toast.LENGTH_SHORT).show()
            },
            onTapRecorded = { inst, tapPoint ->
                repository.updateInstance(inst.id) { cur ->
                    cur.copy(tapPoints = listOf(tapPoint))
                }
                refreshLiveUi()
                Toast.makeText(
                    this,
                    "${inst.accountLabel}: Tap diset di ${(tapPoint.xRatio * 100).toInt()}%, ${(tapPoint.yRatio * 100).toInt()}%",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onInteractiveTouch = { inst, rt, actionStr, rx, ry, downTime ->
                forwardFocusTouch(inst, rt, actionStr, rx, ry, downTime)
            }
        )

        cloneAdapter = CloneAppAdapter(emptyList()) { cloneApp ->
            addInstanceFromClone(cloneApp)
        }

        applyLayoutManager()
        binding.rvInstances.adapter = instanceAdapter
        binding.rvClones.layoutManager = LinearLayoutManager(this)
        binding.rvClones.adapter = cloneAdapter

        UiSwitchStyler.style(
            binding.swGlobalAutoRejoin,
            binding.swGlobalAutoTap,
            binding.swGlobalAntiAfkSwipe,
            binding.swKeepAwake,
            binding.swFloatingBubble,
            binding.swFocusBoost,
            binding.swForceLowGraphicsXml,
            binding.swAutoApplyDisplayTweaks
        )

        val initSettings = repository.loadGlobalSettings()
        applyScreenOrientationMode(initSettings.screenOrientationMode, applyRoot = false)
        applyOrientationLayoutTweaks()
        if (initSettings.autoApplyDisplayTweaks) {
            bgExecutor.execute {
                if (RootShell.isRootAvailable()) {
                    RootShell.applyScreenOrientationLock(initSettings.screenOrientationMode)
                    RootShell.applySmallestWidthDp(initSettings.targetSmallestWidthDp)
                }
            }
        }

        setupGatewayActions()
        setupViewModeTabs()
        setupTopActions()
        setupBottomNav()
        setupClonesTabActions()
        setupSettingsTabActions()

        evaluateInitialGateway()
    }

    override fun onResume() {
        super.onResume()
        stopService(Intent(this, FloatingReturnService::class.java))
        SessionRuntimeState.addListener(runtimeListener)
        instances = repository.loadInstances()
        if (gatewayVisible) {
            refreshGatewayStatus(forceRootRefresh = false)
        } else {
            refreshLiveUi()
            startLiveFramePoller()
        }
    }

    override fun onPause() {
        stopLiveFramePoller()
        SessionRuntimeState.removeListener(runtimeListener)
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { activeZoomDialog?.dismiss() }
        stopLiveFramePoller()
        frameScheduler.shutdownNow()
        touchExecutor.shutdownNow()
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutManager()
        applyOrientationLayoutTweaks()
        refreshFocusChipsAndAdapter()
    }

    // ==================== One-Time Gateway ====================

    private fun evaluateInitialGateway() {
        // Only show Gateway on first setup; once completed, enter dashboard immediately (0ms)
        if (repository.isGatewayCompleted() || instances.any { it.isRunning }) {
            hideGatewayAndStartDashboard()
            return
        }
        showGatewayOverlay()
        refreshGatewayStatus(forceRootRefresh = true)
    }

    private fun showGatewayOverlay() {
        gatewayVisible = true
        stopLiveFramePoller()
        binding.layoutGateway.visibility = View.VISIBLE
    }

    private fun hideGatewayAndStartDashboard() {
        gatewayVisible = false
        binding.layoutGateway.visibility = View.GONE
        InstanceMonitorService.startOrUpdate(this)
        scanInstalledClones(autoImportIfEmpty = !repository.hasSavedInstances())
        refreshLiveUi()
        startLiveFramePoller()
    }

    private fun setupGatewayActions() {
        binding.btnGwRecheck.setOnClickListener {
            binding.tvGwRootStatus.text = "CHECKING..."
            binding.tvGwRootStatus.setTextColor(Color.parseColor("#F59E0B"))
            binding.tvGwVdStatus.text = "CHECKING..."
            binding.tvGwVdStatus.setTextColor(Color.parseColor("#F59E0B"))
            refreshGatewayStatus(forceRootRefresh = true)
        }

        binding.btnGwBatteryFix.setOnClickListener {
            requestBatteryExemption()
        }

        binding.btnGwOverlayFix.setOnClickListener {
            openOverlaySettings()
        }

        binding.btnGwEnterApp.setOnClickListener {
            repository.setGatewayCompleted(true)
            hideGatewayAndStartDashboard()
        }

        binding.btnGwExitApp.setOnClickListener {
            executeFullExit(stopInstances = true)
        }
    }

    private fun refreshGatewayStatus(forceRootRefresh: Boolean) {
        val batteryOk = isIgnoringBatteryOptimizations()
        val overlayOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

        binding.tvGwBatteryStatus.text = if (batteryOk) "OK (Unrestricted)" else "DIBATASI"
        binding.tvGwBatteryStatus.setTextColor(
            Color.parseColor(if (batteryOk) "#10B981" else "#F59E0B")
        )
        binding.btnGwBatteryFix.visibility = if (batteryOk) View.GONE else View.VISIBLE

        binding.tvGwOverlayStatus.text = if (overlayOk) "OK" else "OPSIONAL"
        binding.tvGwOverlayStatus.setTextColor(
            Color.parseColor(if (overlayOk) "#10B981" else "#94A3B8")
        )
        binding.btnGwOverlayFix.visibility = if (overlayOk) View.GONE else View.VISIBLE

        bgExecutor.execute {
            if (forceRootRefresh) {
                RootShell.resetSession()
            }
            val rootOk = RootShell.isRootAvailable(forceRefresh = forceRootRefresh)
            var vdOk = false
            var vdDetail = "Menunggu akses Root..."
            if (rootOk) {
                RootShell.applyMultiInstanceSystemTweaks()
                val (ok, msg) = DaemonClient.testVirtualDisplayCapability(this)
                vdOk = ok
                vdDetail = msg
            }

            runOnUiThread {
                SessionRuntimeState.rootAvailable = rootOk
                SessionRuntimeState.daemonConnected = vdOk

                if (rootOk) {
                    binding.tvGwRootStatus.text = "OK (GRANTED)"
                    binding.tvGwRootStatus.setTextColor(Color.parseColor("#10B981"))
                    binding.tvGwRootDetail.text = "Akses root aktif dan siap menjalankan daemon."
                } else {
                    binding.tvGwRootStatus.text = "BELUM AKTIF"
                    binding.tvGwRootStatus.setTextColor(Color.parseColor("#EF4444"))
                    binding.tvGwRootDetail.text = "Buka Settings Redfinger → Root Permission → izinkan Kenshi Multi-Manager, lalu tekan Cek Ulang Persyaratan."
                }

                binding.tvGwVdStatus.text = if (vdOk) "READY" else if (rootOk) "FALLBACK" else "WAITING"
                binding.tvGwVdStatus.setTextColor(
                    Color.parseColor(if (vdOk) "#10B981" else if (rootOk) "#F59E0B" else "#94A3B8")
                )
                binding.tvGwVdDetail.text = vdDetail

                binding.btnGwEnterApp.isEnabled = rootOk
                binding.btnGwEnterApp.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (rootOk) "#10B981" else "#334155")
                )
                binding.btnGwEnterApp.text = if (rootOk) {
                    "Mulai Masuk Aplikasi →"
                } else {
                    "Aktifkan Root Dulu Lalu Cek Ulang"
                }
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val direct = runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
                true
            }.getOrDefault(false)
            if (!direct) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure {
                    Toast.makeText(this, "Buka Settings > Battery > Unrestricted", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun openOverlaySettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "Open Android Settings > Display over other apps", Toast.LENGTH_SHORT).show()
        }
    }

    // ==================== Live Frame Streaming ====================

    private fun startLiveFramePoller() {
        stopLiveFramePoller()
        val delayMs = if (currentViewMode == LiveViewMode.FOCUS) 140L else 420L
        frameFuture = frameScheduler.scheduleWithFixedDelay({
            runCatching { pollLiveFramesTick() }
        }, 160L, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun stopLiveFramePoller() {
        frameFuture?.cancel(true)
        frameFuture = null
    }

    private fun pollLiveFramesTick() {
        if (gatewayVisible || currentNavTab != NavTab.SESSIONS || currentViewMode == LiveViewMode.LIST) {
            return
        }
        if (activeZoomDialog?.isShowing == true || !SessionRuntimeState.daemonConnected) return

        val visibleItems = instanceAdapter.getCurrentItems()
        if (visibleItems.isEmpty()) return

        for (idx in visibleItems.indices) {
            val inst = visibleItems[idx]
            if (!inst.isRunning) continue
            val rt = SessionRuntimeState.runtimeById[inst.id] ?: continue
            if (rt.displayId <= 0) continue

            val bmp = DaemonClient.fetchFrame(inst.id) ?: continue
            SessionRuntimeState.runtimeById[inst.id] = rt.copy(
                latestFrame = bmp,
                frameWidth = bmp.width,
                frameHeight = bmp.height,
                isPortrait = bmp.height > bmp.width
            )
            runOnUiThread {
                instanceAdapter.notifyFrameAt(idx)
            }
        }
    }

    // ==================== View Mode & Focus Selector ====================

    private fun setupViewModeTabs() {
        binding.tabGrid.setOnClickListener { switchViewMode(LiveViewMode.GRID) }
        binding.tabWall.setOnClickListener { switchViewMode(LiveViewMode.WALL) }
        binding.tabList.setOnClickListener { switchViewMode(LiveViewMode.LIST) }
        binding.tabFocus.setOnClickListener { switchViewMode(LiveViewMode.FOCUS) }
        updateViewModeTabStyles()
    }

    private fun switchViewMode(mode: LiveViewMode) {
        currentViewMode = mode
        updateViewModeTabStyles()
        applyLayoutManager()
        refreshFocusChipsAndAdapter()
        if (!gatewayVisible) {
            startLiveFramePoller()
        }
    }

    private fun updateViewModeTabStyles() {
        val pairs = listOf(
            LiveViewMode.GRID to binding.tabGrid,
            LiveViewMode.WALL to binding.tabWall,
            LiveViewMode.LIST to binding.tabList,
            LiveViewMode.FOCUS to binding.tabFocus
        )
        for ((mode, tv) in pairs) {
            if (mode == currentViewMode) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(Color.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    private fun applyLayoutManager() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val span = when (currentViewMode) {
            LiveViewMode.GRID -> if (isLandscape) 3 else 2
            LiveViewMode.WALL -> if (isLandscape) 4 else 3
            LiveViewMode.LIST, LiveViewMode.FOCUS -> 1
        }
        binding.rvInstances.layoutManager = if (span == 1) {
            LinearLayoutManager(this)
        } else {
            GridLayoutManager(this, span)
        }
    }

    private fun refreshFocusChipsAndAdapter() {
        if (currentViewMode == LiveViewMode.FOCUS && instances.isNotEmpty()) {
            binding.scrollFocusSelector.visibility = View.VISIBLE
            val selectedId = focusedInstanceId?.takeIf { id -> instances.any { it.id == id } }
                ?: instances.firstOrNull { it.isRunning }?.id
                ?: instances.first().id
            focusedInstanceId = selectedId
            SessionRuntimeState.activeFocusedInstanceId = selectedId

            binding.rowFocusChips.removeAllViews()
            val density = resources.displayMetrics.density
            for (inst in instances) {
                val chip = TextView(this).apply {
                    text = inst.accountLabel.take(18)
                    textSize = 11f
                    setPadding((12 * density).toInt(), (5 * density).toInt(), (12 * density).toInt(), (5 * density).toInt())
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.marginEnd = (6 * density).toInt()
                    layoutParams = lp
                    if (inst.id == selectedId) {
                        setBackgroundResource(R.drawable.bg_pill_active)
                        setTextColor(Color.WHITE)
                    } else {
                        setBackgroundResource(R.drawable.bg_pill_segmented)
                        setTextColor(Color.parseColor("#94A3B8"))
                    }
                    setOnClickListener {
                        focusedInstanceId = inst.id
                        refreshFocusChipsAndAdapter()
                    }
                }
                binding.rowFocusChips.addView(chip)
            }

            val focusedOnly = instances.filter { it.id == selectedId }
            instanceAdapter.updateData(focusedOnly, currentViewMode)
            updateFocusViewportMaxHeight()
        } else {
            SessionRuntimeState.activeFocusedInstanceId = null
            binding.scrollFocusSelector.visibility = View.GONE
            instanceAdapter.updateData(instances, currentViewMode)
        }
    }

    private fun updateFocusViewportMaxHeight() {
        binding.rvInstances.post {
            if (currentViewMode != LiveViewMode.FOCUS) return@post
            val density = resources.displayMetrics.density
            val rvH = binding.rvInstances.height
            if (rvH > 0) {
                val reservedPx = (104 * density).toInt()
                val avail = (rvH - reservedPx).coerceIn((130 * density).toInt(), (360 * density).toInt())
                instanceAdapter.setFocusPreviewMaxHeight(avail)
            }
        }
    }

    private fun applyOrientationLayoutTweaks() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        binding.cardTelemetry.visibility = if (isLandscape) View.GONE else View.VISIBLE
        if (currentViewMode == LiveViewMode.FOCUS) {
            updateFocusViewportMaxHeight()
        }
    }

    private fun applyScreenOrientationMode(mode: Int, applyRoot: Boolean) {
        requestedOrientation = when (mode) {
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        binding.btnScreenRotateLock.text = when (mode) {
            2 -> "📱 Horiz"
            1 -> "📱 Vert"
            else -> "📱 Auto"
        }
        if (applyRoot) {
            bgExecutor.execute {
                if (RootShell.isRootAvailable()) {
                    RootShell.applyScreenOrientationLock(mode)
                }
            }
        }
    }

    // ==================== Top Actions & Deterministic Total Exit ====================

    private fun setupTopActions() {
        binding.btnAddInstance.setOnClickListener { showConfigureDialog(null) }
        binding.btnEmptyScanClones.setOnClickListener {
            switchNavTab(NavTab.CLONES)
            scanInstalledClones(autoImportIfEmpty = false)
        }

        binding.btnScreenRotateLock.setOnClickListener {
            val s = repository.loadGlobalSettings()
            val nextMode = when (s.screenOrientationMode) {
                2 -> 1
                1 -> 0
                else -> 2
            }
            repository.saveGlobalSettings(s.copy(screenOrientationMode = nextMode))
            applyScreenOrientationMode(nextMode, applyRoot = true)
            val label = when (nextMode) {
                2 -> "Lock Horizontal Aktif"
                1 -> "Lock Vertical Aktif"
                else -> "Sensor Auto Aktif"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }

        binding.btnStartAll.setOnClickListener {
            if (instances.isEmpty()) {
                Toast.makeText(this, "Tambahkan atau Import APK clone dulu", Toast.LENGTH_SHORT).show()
                switchNavTab(NavTab.CLONES)
                return@setOnClickListener
            }
            if (instances.size == 1) {
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_START_ALL)
                Toast.makeText(this, "Starting instance...", Toast.LENGTH_SHORT).show()
            } else {
                showSelectiveStartDialog()
            }
        }

        binding.btnRejoinAll.setOnClickListener {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_REJOIN_ALL)
            Toast.makeText(this, "Rejoining active instances...", Toast.LENGTH_SHORT).show()
        }

        binding.btnStopAll.setOnClickListener {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ALL)
            Toast.makeText(this, "Stopping all instances...", Toast.LENGTH_SHORT).show()
        }

        binding.btnExitApp.setOnClickListener {
            showExitDialog()
        }
    }

    private fun showSelectiveStartDialog() {
        val currentList = repository.loadInstances()
        if (currentList.isEmpty()) return
        val labels = currentList.map {
            val user = if (it.robloxUsername.isNotBlank()) " (@${it.robloxUsername})" else ""
            "${it.accountLabel}$user"
        }.toTypedArray()
        val checked = BooleanArray(currentList.size) { true }

        AlertDialog.Builder(this)
            .setTitle("Pilih Instance untuk Start")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("▶ Start Terpilih") { _, _ ->
                val chosenIds = ArrayList<String>()
                for (i in currentList.indices) {
                    if (checked[i]) chosenIds.add(currentList[i].id)
                }
                if (chosenIds.isEmpty()) {
                    Toast.makeText(this, "Tidak ada instance yang dipilih", Toast.LENGTH_SHORT).show()
                } else {
                    InstanceMonitorService.sendStartSelected(this, chosenIds)
                    Toast.makeText(this, "Starting ${chosenIds.size} selected instance(s)...", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("▶ Start Semua") { _, _ ->
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_START_ALL)
                Toast.makeText(this, "Starting all instances sequentially...", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showExitDialog() {
        AlertDialog.Builder(this)
            .setTitle("Tutup Aplikasi Total")
            .setMessage("Pilih cara menutup Kenshi Multi-Manager agar proses background langsung berhenti:")
            .setPositiveButton("Stop Semua Roblox & Tutup Total") { _, _ ->
                executeFullExit(stopInstances = true)
            }
            .setNeutralButton("Tutup Manager Saja") { _, _ ->
                executeFullExit(stopInstances = false)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun executeFullExit(stopInstances: Boolean) {
        runCatching { activeZoomDialog?.dismiss() }
        stopLiveFramePoller()
        frameScheduler.shutdownNow()
        touchExecutor.shutdownNow()
        bgExecutor.shutdownNow()
        Toast.makeText(this, "Menutup aplikasi secara total...", Toast.LENGTH_SHORT).show()
        FullShutdownHelper.shutdownAndExit(this, stopInstances)
    }

    // ==================== Bottom Nav & Tabs ====================

    private fun setupBottomNav() {
        binding.navSessions.setOnClickListener { switchNavTab(NavTab.SESSIONS) }
        binding.navClones.setOnClickListener {
            switchNavTab(NavTab.CLONES)
            if (detectedApps.isEmpty()) scanInstalledClones(autoImportIfEmpty = false)
        }
        binding.navSettings.setOnClickListener {
            switchNavTab(NavTab.SETTINGS)
            loadSettingsIntoUi()
        }
        switchNavTab(NavTab.SESSIONS)
    }

    private fun switchNavTab(tab: NavTab) {
        currentNavTab = tab
        binding.layoutTabSessions.visibility = if (tab == NavTab.SESSIONS) View.VISIBLE else View.GONE
        binding.layoutTabClones.visibility = if (tab == NavTab.CLONES) View.VISIBLE else View.GONE
        binding.layoutTabSettings.visibility = if (tab == NavTab.SETTINGS) View.VISIBLE else View.GONE

        binding.tvHeaderTitle.text = when (tab) {
            NavTab.SESSIONS -> "Kenshi • Sessions"
            NavTab.CLONES -> "Kenshi • Clones"
            NavTab.SETTINGS -> "Kenshi • Settings"
        }

        val navItems = listOf(
            NavTab.SESSIONS to binding.navSessions,
            NavTab.CLONES to binding.navClones,
            NavTab.SETTINGS to binding.navSettings
        )
        for ((t, tv) in navItems) {
            if (t == tab) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(Color.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    private fun setupClonesTabActions() {
        binding.btnRescanClones.setOnClickListener {
            scanInstalledClones(autoImportIfEmpty = false)
        }
        binding.btnImportAllClones.setOnClickListener {
            val robloxOnly = detectedApps.filter { it.isLikelyRoblox }
            if (robloxOnly.isEmpty()) {
                Toast.makeText(this, "Tidak ada APK Roblox ditemukan. Tambah manual pakai '+ Add'.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val added = importRobloxClones(robloxOnly)
            Toast.makeText(this, "Imported $added new Roblox clone(s)", Toast.LENGTH_SHORT).show()
            switchNavTab(NavTab.SESSIONS)
        }
    }

    // ==================== Shared Performance & RAM Limit Helper ====================

    private fun ramMbToProgress(mb: Int): Int =
        if (mb <= 0) 0 else (((mb - 1024 + 256) / 512) + 1).coerceIn(1, 15)

    private fun progressToRamMb(progress: Int): Int =
        if (progress <= 0) 0 else (1024 + (progress - 1) * 512).coerceIn(1024, 8192)

    private fun formatRamMb(mb: Int): String =
        if (mb <= 0) "OFF (Unlimited)" else String.format(Locale.US, "%.1f GB (%d MB)", mb / 1024f, mb)

    private fun bindSyncedPerformanceControls(
        spProfile: Spinner,
        sbCpuCap: SeekBar,
        tvCpuValue: TextView,
        sbRamLimit: SeekBar,
        tvRamValue: TextView,
        initialProfile: PerformanceProfile,
        initialCpuCap: Int,
        initialRamMb: Int,
        labelPrefix: String
    ) {
        val profiles = PerformanceProfile.values()
        spProfile.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            profiles.map {
                when (it) {
                    PerformanceProfile.OFF -> "Off (Unlimited • 100% CPU & RAM)"
                    PerformanceProfile.CUSTOM -> "Custom (Atur Slider CPU & RAM)"
                    else -> "${it.label} (${it.defaultCpuCapPercent}% CPU • ${String.format(Locale.US, "%.1f", it.defaultRamLimitMb / 1024f)} GB RAM)"
                }
            }
        )

        sbCpuCap.max = 90
        sbRamLimit.max = 15
        var updating = false

        fun updateLabels(profile: PerformanceProfile, cpuCap: Int, ramMb: Int) {
            tvCpuValue.text = when (profile) {
                PerformanceProfile.OFF -> "${labelPrefix}CPU Limit: OFF (100%)"
                PerformanceProfile.CUSTOM -> "${labelPrefix}CPU Limit: $cpuCap% (Custom)"
                else -> "${labelPrefix}CPU Limit: $cpuCap% (${profile.label})"
            }
            tvRamValue.text = when (profile) {
                PerformanceProfile.OFF -> "${labelPrefix}RAM Limit: OFF (Unlimited)"
                PerformanceProfile.CUSTOM -> "${labelPrefix}RAM Limit: ${formatRamMb(ramMb)} (Custom)"
                else -> "${labelPrefix}RAM Limit: ${formatRamMb(ramMb)} (${profile.label})"
            }
        }

        spProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (updating) return
                updating = true
                val chosen = profiles[pos.coerceIn(0, profiles.lastIndex)]
                when (chosen) {
                    PerformanceProfile.OFF -> {
                        sbCpuCap.progress = 90
                        sbCpuCap.isEnabled = false
                        sbRamLimit.progress = 0
                        sbRamLimit.isEnabled = false
                        updateLabels(chosen, 100, 0)
                    }
                    PerformanceProfile.CUSTOM -> {
                        sbCpuCap.isEnabled = true
                        sbRamLimit.isEnabled = true
                        val c = (sbCpuCap.progress + 10).coerceIn(10, 100)
                        val r = progressToRamMb(sbRamLimit.progress)
                        updateLabels(chosen, c, r)
                    }
                    else -> {
                        sbCpuCap.isEnabled = true
                        sbRamLimit.isEnabled = true
                        sbCpuCap.progress = (chosen.defaultCpuCapPercent - 10).coerceIn(0, 90)
                        sbRamLimit.progress = ramMbToProgress(chosen.defaultRamLimitMb)
                        updateLabels(chosen, chosen.defaultCpuCapPercent, chosen.defaultRamLimitMb)
                    }
                }
                updating = false
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        sbCpuCap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updating || !fromUser) return
                updating = true
                val c = (progress + 10).coerceIn(10, 100)
                val r = progressToRamMb(sbRamLimit.progress)
                spProfile.setSelection(PerformanceProfile.CUSTOM.ordinal)
                updateLabels(PerformanceProfile.CUSTOM, c, r)
                updating = false
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        sbRamLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updating || !fromUser) return
                updating = true
                val c = (sbCpuCap.progress + 10).coerceIn(10, 100)
                val r = progressToRamMb(progress)
                spProfile.setSelection(PerformanceProfile.CUSTOM.ordinal)
                updateLabels(PerformanceProfile.CUSTOM, c, r)
                updating = false
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        updating = true
        spProfile.setSelection(initialProfile.ordinal)
        val effCpu = if (initialProfile == PerformanceProfile.OFF) 100 else initialCpuCap
        val effRam = if (initialProfile == PerformanceProfile.OFF) 0 else initialRamMb
        sbCpuCap.progress = (effCpu - 10).coerceIn(0, 90)
        sbCpuCap.isEnabled = initialProfile != PerformanceProfile.OFF
        sbRamLimit.progress = ramMbToProgress(effRam)
        sbRamLimit.isEnabled = initialProfile != PerformanceProfile.OFF
        updateLabels(initialProfile, effCpu, effRam)
        updating = false
    }

    // ==================== Global Settings Tab ====================

    private fun setupSettingsTabActions() {
        val scheduleLabels = listOf("Scheduled Refresh: Off", "Scheduled Refresh: 60 min", "Scheduled Refresh: 120 min", "Scheduled Refresh: 240 min")
        val scheduleValues = listOf(0, 60, 120, 240)
        binding.spGlobalScheduledRejoin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, scheduleLabels)

        loadSettingsIntoUi()

        binding.btnApplyGlobalToAllInstances.setOnClickListener {
            val settings = captureGlobalSettingsFromUi(scheduleValues)
            repository.saveGlobalSettings(settings)

            val updated = repository.loadInstances().map { cur ->
                cur.copy(
                    placeIdOrLink = settings.defaultTargetLink,
                    performanceProfile = settings.globalProfile,
                    cpuCapPercent = settings.globalCpuCapPercent,
                    ramLimitMb = settings.globalRamLimitMb,
                    autoRejoin = settings.globalAutoRejoin,
                    scheduledRejoinMinutes = settings.globalScheduledRejoinMin,
                    autoTapEnabled = settings.globalAutoTap,
                    tapIntervalSec = settings.globalTapIntervalSec,
                    antiAfkJumpSwipe = settings.globalAntiAfkSwipe
                )
            }
            repository.saveInstances(updated)
            instances = updated.toMutableList()
            refreshFocusChipsAndAdapter()
            Toast.makeText(this, "Applied global settings to ${updated.size} instances!", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveGlobalSettings.setOnClickListener {
            val settings = captureGlobalSettingsFromUi(scheduleValues)
            repository.saveGlobalSettings(settings)
            Toast.makeText(this, "Global settings saved", Toast.LENGTH_SHORT).show()
        }

        fun applyDpiTarget(targetDp: Int, isReset: Boolean = false) {
            val cur = repository.loadGlobalSettings()
            val savedTarget = if (isReset) 360 else targetDp
            repository.saveGlobalSettings(cur.copy(targetSmallestWidthDp = savedTarget))
            updateDisplayTweaksLabels(cur.screenOrientationMode, savedTarget)
            bgExecutor.execute {
                val okRoot = RootShell.isRootAvailable()
                val (_, msg) = if (okRoot) {
                    RootShell.applySmallestWidthDp(if (isReset) 0 else targetDp)
                } else {
                    false to "Root belum aktif"
                }
                runOnUiThread {
                    binding.tvDisplayTweaksStatus.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun applyOriFromSettings(mode: Int) {
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(screenOrientationMode = mode))
            applyScreenOrientationMode(mode, applyRoot = true)
            updateDisplayTweaksLabels(mode, cur.targetSmallestWidthDp)
        }

        binding.btnOriLandscape.setOnClickListener { applyOriFromSettings(2) }
        binding.btnOriPortrait.setOnClickListener { applyOriFromSettings(1) }
        binding.btnOriAuto.setOnClickListener { applyOriFromSettings(0) }
        binding.btnDpi540.setOnClickListener { applyDpiTarget(540) }
        binding.btnDpi560.setOnClickListener { applyDpiTarget(560) }
        binding.btnDpi360.setOnClickListener { applyDpiTarget(360, isReset = true) }

        binding.btnOverlaySettings.setOnClickListener { openOverlaySettings() }

        binding.btnOpenGateway.setOnClickListener {
            showGatewayOverlay()
            refreshGatewayStatus(forceRootRefresh = true)
        }

        binding.btnTestRoot.setOnClickListener {
            binding.tvRootDiagResult.text = "Testing root (su) & UID-1000 VirtualDisplay..."
            bgExecutor.execute {
                val rootOk = RootShell.isRootAvailable(forceRefresh = true)
                val (vdOk, vdMsg) = if (rootOk) {
                    DaemonClient.testVirtualDisplayCapability(this)
                } else {
                    false to "Root belum aktif"
                }
                val msg = if (rootOk) {
                    "Root: GRANTED (uid=0) | $vdMsg"
                } else {
                    "Root: DENIED — Aktifkan izin Root di pengaturan Redfinger."
                }
                runOnUiThread {
                    SessionRuntimeState.rootAvailable = rootOk
                    SessionRuntimeState.daemonConnected = vdOk
                    binding.tvRootDiagResult.text = msg
                    refreshLiveUi()
                }
            }
        }
    }

    private fun captureGlobalSettingsFromUi(scheduleValues: List<Int>): com.kenshi.multimanager.model.GlobalSettings {
        val currentSaved = repository.loadGlobalSettings()
        val profiles = PerformanceProfile.values()
        val chosenProfile = profiles[binding.spGlobalProfile.selectedItemPosition.coerceIn(0, profiles.lastIndex)]
        val cpu = if (chosenProfile == PerformanceProfile.OFF) 100 else (binding.sbGlobalCpuCap.progress + 10).coerceIn(10, 100)
        val ram = if (chosenProfile == PerformanceProfile.OFF) 0 else progressToRamMb(binding.sbGlobalRamLimit.progress)
        val schedMin = scheduleValues[binding.spGlobalScheduledRejoin.selectedItemPosition.coerceIn(0, scheduleValues.lastIndex)]
        val tapSec = binding.etGlobalTapIntervalSec.text.toString().toIntOrNull()?.coerceIn(1, 900) ?: 180
        val stagger = binding.etStaggerDelaySec.text.toString().toIntOrNull()?.coerceIn(3, 60) ?: 10

        return com.kenshi.multimanager.model.GlobalSettings(
            staggerDelaySec = stagger,
            keepScreenAwake = binding.swKeepAwake.isChecked,
            defaultTargetLink = binding.etGlobalTargetLink.text.toString().trim(),
            showFloatingBubble = binding.swFloatingBubble.isChecked,
            globalProfile = chosenProfile,
            globalCpuCapPercent = cpu,
            globalRamLimitMb = ram,
            globalAutoRejoin = binding.swGlobalAutoRejoin.isChecked,
            globalScheduledRejoinMin = schedMin,
            globalAutoTap = binding.swGlobalAutoTap.isChecked,
            globalTapIntervalSec = tapSec,
            globalAntiAfkSwipe = binding.swGlobalAntiAfkSwipe.isChecked,
            screenOrientationMode = currentSaved.screenOrientationMode,
            targetSmallestWidthDp = currentSaved.targetSmallestWidthDp,
            autoApplyDisplayTweaks = binding.swAutoApplyDisplayTweaks.isChecked,
            focusBoostEnabled = binding.swFocusBoost.isChecked,
            forceLowGraphicsXml = binding.swForceLowGraphicsXml.isChecked
        )
    }

    private fun updateDisplayTweaksLabels(oriMode: Int, swDp: Int) {
        val oriLabel = when (oriMode) {
            2 -> "Lock Horizontal"
            1 -> "Lock Vertical"
            else -> "Auto Sensor"
        }
        binding.tvDisplayTweaksStatus.text = "Aktif: $oriLabel • Target Smallest Width: ${swDp}dp"

        val activeBg = Color.parseColor("#0F766E")
        val inactiveBg = Color.parseColor("#1E293B")
        binding.btnOriLandscape.backgroundTintList = ColorStateList.valueOf(if (oriMode == 2) activeBg else inactiveBg)
        binding.btnOriPortrait.backgroundTintList = ColorStateList.valueOf(if (oriMode == 1) activeBg else inactiveBg)
        binding.btnOriAuto.backgroundTintList = ColorStateList.valueOf(if (oriMode == 0) activeBg else inactiveBg)

        val dpiActive = Color.parseColor("#4F46E5")
        binding.btnDpi540.backgroundTintList = ColorStateList.valueOf(if (swDp == 540) dpiActive else inactiveBg)
        binding.btnDpi560.backgroundTintList = ColorStateList.valueOf(if (swDp == 560) dpiActive else inactiveBg)
        binding.btnDpi360.backgroundTintList = ColorStateList.valueOf(if (swDp == 360) Color.parseColor("#0F766E") else Color.parseColor("#334155"))
    }

    private fun loadSettingsIntoUi() {
        val s = repository.loadGlobalSettings()
        binding.etGlobalTargetLink.setText(s.defaultTargetLink)
        binding.etStaggerDelaySec.setText(s.staggerDelaySec.toString())
        binding.swKeepAwake.isChecked = s.keepScreenAwake
        binding.swFloatingBubble.isChecked = s.showFloatingBubble
        binding.swGlobalAutoRejoin.isChecked = s.globalAutoRejoin
        binding.swGlobalAutoTap.isChecked = s.globalAutoTap
        binding.etGlobalTapIntervalSec.setText(s.globalTapIntervalSec.toString())
        binding.swGlobalAntiAfkSwipe.isChecked = s.globalAntiAfkSwipe
        binding.swFocusBoost.isChecked = s.focusBoostEnabled
        binding.swForceLowGraphicsXml.isChecked = s.forceLowGraphicsXml
        binding.swAutoApplyDisplayTweaks.isChecked = s.autoApplyDisplayTweaks
        updateDisplayTweaksLabels(s.screenOrientationMode, s.targetSmallestWidthDp)

        val scheduleValues = listOf(0, 60, 120, 240)
        binding.spGlobalScheduledRejoin.setSelection(scheduleValues.indexOf(s.globalScheduledRejoinMin).coerceAtLeast(0))

        bindSyncedPerformanceControls(
            spProfile = binding.spGlobalProfile,
            sbCpuCap = binding.sbGlobalCpuCap,
            tvCpuValue = binding.tvGlobalCpuValue,
            sbRamLimit = binding.sbGlobalRamLimit,
            tvRamValue = binding.tvGlobalRamValue,
            initialProfile = s.globalProfile,
            initialCpuCap = s.globalCpuCapPercent,
            initialRamMb = s.globalRamLimitMb,
            labelPrefix = "Global "
        )
    }

    // ==================== Clones & Instance Actions ====================

    private fun scanInstalledClones(autoImportIfEmpty: Boolean) {
        bgExecutor.execute {
            val scanned = PackageScanner.scanInstalledApps(this, onlyThirdParty = true)
            runOnUiThread {
                detectedApps = scanned
                cloneAdapter.updateData(scanned)
                val robloxCount = scanned.count { it.isLikelyRoblox }
                binding.tvClonesSummary.text = "Found $robloxCount Roblox APK(s) • ${scanned.size} user apps"

                if (autoImportIfEmpty && robloxCount > 0) {
                    val added = importRobloxClones(scanned.filter { it.isLikelyRoblox })
                    if (added > 0) {
                        Toast.makeText(this, "Auto-imported $added Roblox APK(s)", Toast.LENGTH_SHORT).show()
                    }
                }
                refreshLiveUi()
            }
        }
    }

    private fun importRobloxClones(clones: List<InstalledCloneApp>): Int {
        val current = repository.loadInstances().toMutableList()
        val existingPkgs = current.map { it.packageName }.toSet()
        val s = repository.loadGlobalSettings()
        var added = 0
        for (app in clones) {
            if (existingPkgs.contains(app.packageName)) continue
            val idx = current.size + 1
            current.add(
                InstanceConfig(
                    id = "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = "Instance $idx (${app.appLabel})",
                    packageName = app.packageName,
                    placeIdOrLink = s.defaultTargetLink,
                    autoRejoin = s.globalAutoRejoin,
                    scheduledRejoinMinutes = s.globalScheduledRejoinMin,
                    autoTapEnabled = s.globalAutoTap,
                    tapIntervalSec = s.globalTapIntervalSec,
                    antiAfkJumpSwipe = s.globalAntiAfkSwipe,
                    cpuCapPercent = s.globalCpuCapPercent,
                    ramLimitMb = s.globalRamLimitMb,
                    performanceProfile = s.globalProfile
                )
            )
            added += 1
        }
        if (added > 0) {
            repository.saveInstances(current)
            instances = current
            refreshLiveUi()
        }
        return added
    }

    private fun addInstanceFromClone(app: InstalledCloneApp) {
        val current = repository.loadInstances().toMutableList()
        val idx = current.size + 1
        val s = repository.loadGlobalSettings()
        val item = InstanceConfig(
            id = "inst_${UUID.randomUUID().toString().take(8)}",
            accountLabel = "Instance $idx (${app.appLabel})",
            packageName = app.packageName,
            placeIdOrLink = s.defaultTargetLink,
            autoRejoin = s.globalAutoRejoin,
            scheduledRejoinMinutes = s.globalScheduledRejoinMin,
            autoTapEnabled = s.globalAutoTap,
            tapIntervalSec = s.globalTapIntervalSec,
            antiAfkJumpSwipe = s.globalAntiAfkSwipe,
            cpuCapPercent = s.globalCpuCapPercent,
            ramLimitMb = s.globalRamLimitMb,
            performanceProfile = s.globalProfile
        )
        current.add(item)
        repository.saveInstances(current)
        instances = current
        refreshLiveUi()
        switchNavTab(NavTab.SESSIONS)
        Toast.makeText(this, "Added ${app.packageName}", Toast.LENGTH_SHORT).show()
    }

    private fun toggleInstanceRun(target: InstanceConfig) {
        val action = if (target.isRunning) {
            InstanceMonitorService.ACTION_STOP_ONE
        } else {
            InstanceMonitorService.ACTION_START_ONE
        }
        InstanceMonitorService.sendCommand(this, action, target.id)
    }

    private fun triggerRejoin(target: InstanceConfig) {
        InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_REJOIN_ONE, target.id)
        Toast.makeText(this, "Rejoining ${target.accountLabel}...", Toast.LENGTH_SHORT).show()
    }

    private fun jumpToInstance(target: InstanceConfig) {
        InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_JUMP_MAIN, target.id)
    }

    private fun toggleAutoTapLive(target: InstanceConfig, enabled: Boolean) {
        repository.updateInstance(target.id) { cur -> cur.copy(autoTapEnabled = enabled) }
        SessionRuntimeState.runtimeById[target.id]?.let { rt ->
            SessionRuntimeState.runtimeById[target.id] = rt.copy(isAutoTapping = enabled)
        }
        refreshLiveUi()
        Toast.makeText(
            this,
            "${target.accountLabel}: Auto-Tap ${if (enabled) "ON" else "OFF"}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun rotateInstance(target: InstanceConfig) {
        InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_ROTATE_ONE, target.id)
    }

    private fun openZoomPopup(target: InstanceConfig) {
        runCatching { activeZoomDialog?.dismiss() }
        val dialog = FocusZoomDialog(
            context = this,
            instanceId = target.id,
            repository = repository,
            onTapToggled = { refreshLiveUi() }
        )
        activeZoomDialog = dialog
        dialog.show()
    }

    private fun forwardFocusTouch(
        inst: InstanceConfig,
        rt: InstanceRuntime,
        actionStr: String,
        rx: Float,
        ry: Float,
        downTime: Long
    ) {
        if (rt.displayId <= 0) return
        val x = (rx * rt.frameWidth.coerceAtLeast(1)).coerceAtLeast(1f)
        val y = (ry * rt.frameHeight.coerceAtLeast(1)).coerceAtLeast(1f)
        touchExecutor.execute {
            DaemonClient.injectTouch(rt.displayId, actionStr, x, y, downTime)
        }
    }

    private fun refreshLiveUi() {
        instances = repository.loadInstances()
        val tel = SessionRuntimeState.telemetry
        val inGameCount = instances.count { inst ->
            inst.isRunning && SessionRuntimeState.runtimeById[inst.id]?.state == InstanceState.IN_GAME
        }
        val activeCount = instances.count { it.isRunning }
        val rootTag = if (SessionRuntimeState.rootAvailable) "ROOT OK" else "NO ROOT"
        val daemonTag = if (SessionRuntimeState.daemonConnected) "LIVE OK" else "FALLBACK"

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        binding.tvHeaderSubtitle.text = if (isLandscape) {
            String.format(
                Locale.US,
                "● %d/%d in game • RAM %.1f/%.1fG • CPU %d%% • %s",
                inGameCount,
                activeCount,
                tel.ramUsedGb,
                tel.ramTotalGb,
                tel.totalCpuPercent,
                rootTag
            )
        } else {
            "● $inGameCount/$activeCount in game • $rootTag • $daemonTag"
        }
        binding.tvRamStats.text = String.format(
            Locale.US,
            "%.1f GB of %.1f GB • %d%%",
            tel.ramUsedGb,
            tel.ramTotalGb,
            tel.ramPercent
        )
        binding.tvCpuStats.text = "${tel.totalCpuPercent}% all instances"
        binding.gaugeTelemetry.setTelemetry(tel.ramPercent, tel.totalCpuPercent)

        binding.layoutEmptySessions.visibility = if (instances.isEmpty()) View.VISIBLE else View.GONE
        binding.rvInstances.visibility = if (instances.isEmpty()) View.GONE else View.VISIBLE

        refreshFocusChipsAndAdapter()
    }

    // ==================== Specific-Instance Configure Dialog ====================

    private fun showConfigureDialog(existing: InstanceConfig?) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_configure_instance, null)
        val etAccount = dialogView.findViewById<EditText>(R.id.etAccountLabel)
        val spPackage = dialogView.findViewById<Spinner>(R.id.spPackagePicker)
        val etCustomPkg = dialogView.findViewById<EditText>(R.id.etCustomPackage)
        val etTarget = dialogView.findViewById<EditText>(R.id.etPlaceIdOrLink)
        val tvParsedPreview = dialogView.findViewById<TextView>(R.id.tvParsedLinkPreview)
        val spProfile = dialogView.findViewById<Spinner>(R.id.spPerformanceProfile)
        val sbCpuCap = dialogView.findViewById<SeekBar>(R.id.sbCpuCap)
        val tvCpuCapValue = dialogView.findViewById<TextView>(R.id.tvCpuCapValue)
        val sbRamLimit = dialogView.findViewById<SeekBar>(R.id.sbRamLimit)
        val tvRamLimitValue = dialogView.findViewById<TextView>(R.id.tvRamLimitValue)
        val swAutoRejoin = dialogView.findViewById<SwitchCompat>(R.id.swAutoRejoin)
        val spScheduled = dialogView.findViewById<Spinner>(R.id.spScheduledRejoin)
        val swAutoTap = dialogView.findViewById<SwitchCompat>(R.id.swAutoTap)
        val etTapIntervalSec = dialogView.findViewById<EditText>(R.id.etTapIntervalSec)
        val swAntiAfkSwipe = dialogView.findViewById<SwitchCompat>(R.id.swAntiAfkSwipe)
        val btn3s = dialogView.findViewById<Button>(R.id.btnPreset3s)
        val btn60s = dialogView.findViewById<Button>(R.id.btnPreset60s)
        val btn180s = dialogView.findViewById<Button>(R.id.btnPreset180s)
        val tvTapSummary = dialogView.findViewById<TextView>(R.id.tvTapPointsSummary)
        val btnCopyTapToAll = dialogView.findViewById<Button>(R.id.btnCopyTapToAll)
        val btnResetTapPoints = dialogView.findViewById<Button>(R.id.btnResetTapPoints)
        val etCookieInput = dialogView.findViewById<EditText>(R.id.etCookieInput)
        val btnInjectCookie = dialogView.findViewById<Button>(R.id.btnInjectCookie)

        UiSwitchStyler.style(swAutoRejoin, swAutoTap, swAntiAfkSwipe)

        var workingTapPoints = existing?.tapPoints ?: listOf(TapPoint(0.88f, 0.76f))
        fun renderTapSummary() {
            val first = workingTapPoints.firstOrNull() ?: TapPoint(0.88f, 0.76f)
            tvTapSummary.text = "Tap points: ${workingTapPoints.size} titik (${(first.xRatio * 100).toInt()}%, ${(first.yRatio * 100).toInt()}%)"
        }
        renderTapSummary()

        btnCopyTapToAll.setOnClickListener {
            val updated = repository.loadInstances().map { cur ->
                cur.copy(tapPoints = workingTapPoints)
            }
            repository.saveInstances(updated)
            Toast.makeText(this, "Titik tap disalin ke ${updated.size} instance", Toast.LENGTH_SHORT).show()
        }

        btnResetTapPoints.setOnClickListener {
            workingTapPoints = listOf(TapPoint(0.88f, 0.76f))
            renderTapSummary()
            Toast.makeText(this, "Tap point direset ke tombol Jump default (88%, 76%)", Toast.LENGTH_SHORT).show()
        }

        btnInjectCookie.setOnClickListener {
            val raw = etCookieInput.text.toString().trim()
            val targetPkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
            if (raw.isBlank()) {
                Toast.makeText(this, "Tempel cookie .ROBLOSECURITY dulu", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val idx = raw.indexOf("_|WARNING:")
            val cleanCookie = if (idx >= 0) raw.substring(idx).trim() else raw
            val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("ROBLOSECURITY", cleanCookie))
            bgExecutor.execute {
                val (ok, msg) = RootShell.injectRobloxCookie(targetPkg, cleanCookie)
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        val pkgList = detectedApps.map { it.packageName }.ifEmpty { listOf("com.roblox.client") }
        val pickerOptions = listOf("-- Custom package below --") + pkgList
        spPackage.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, pickerOptions)

        spPackage.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (pos > 0) {
                    etCustomPkg.setText(pickerOptions[pos])
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val scheduleLabels = listOf("Off", "Every 60 min", "Every 120 min", "Every 240 min")
        val scheduleValues = listOf(0, 60, 120, 240)
        spScheduled.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, scheduleLabels)

        etTarget.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val parsed = RobloxLinkParser.parse(s?.toString())
                tvParsedPreview.text = "Detected: ${parsed.displaySummary}"
            }
        })

        btn3s.setOnClickListener { etTapIntervalSec.setText("3") }
        btn60s.setOnClickListener { etTapIntervalSec.setText("60") }
        btn180s.setOnClickListener { etTapIntervalSec.setText("180") }

        val g = repository.loadGlobalSettings()
        val initProfile = existing?.performanceProfile ?: g.globalProfile
        val initCpu = existing?.cpuCapPercent ?: g.globalCpuCapPercent
        val initRam = existing?.ramLimitMb ?: g.globalRamLimitMb

        bindSyncedPerformanceControls(
            spProfile = spProfile,
            sbCpuCap = sbCpuCap,
            tvCpuValue = tvCpuCapValue,
            sbRamLimit = sbRamLimit,
            tvRamValue = tvRamLimitValue,
            initialProfile = initProfile,
            initialCpuCap = initCpu,
            initialRamMb = initRam,
            labelPrefix = ""
        )

        if (existing != null) {
            etAccount.setText(existing.accountLabel)
            etCustomPkg.setText(existing.packageName)
            val matchIdx = pickerOptions.indexOf(existing.packageName)
            if (matchIdx > 0) spPackage.setSelection(matchIdx)
            etTarget.setText(existing.placeIdOrLink)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(existing.placeIdOrLink).displaySummary}"
            swAutoRejoin.isChecked = existing.autoRejoin
            spScheduled.setSelection(scheduleValues.indexOf(existing.scheduledRejoinMinutes).coerceAtLeast(0))
            swAutoTap.isChecked = existing.autoTapEnabled
            etTapIntervalSec.setText(existing.tapIntervalSec.toString())
            swAntiAfkSwipe.isChecked = existing.antiAfkJumpSwipe
        } else {
            etAccount.setText("Instance ${instances.size + 1}")
            etCustomPkg.setText(pkgList.firstOrNull() ?: "com.roblox.client")
            etTarget.setText(g.defaultTargetLink)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(g.defaultTargetLink).displaySummary}"
            swAutoRejoin.isChecked = g.globalAutoRejoin
            spScheduled.setSelection(scheduleValues.indexOf(g.globalScheduledRejoinMin).coerceAtLeast(0))
            swAutoTap.isChecked = g.globalAutoTap
            etTapIntervalSec.setText(g.globalTapIntervalSec.toString())
            swAntiAfkSwipe.isChecked = g.globalAntiAfkSwipe
        }

        val profiles = PerformanceProfile.values()
        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Instance" else "Configure ${existing.accountLabel}")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val label = etAccount.text.toString().trim().ifEmpty { "Instance ${instances.size + 1}" }
                val pkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
                val target = etTarget.text.toString().trim()
                val chosenProfile = profiles[spProfile.selectedItemPosition.coerceIn(0, profiles.lastIndex)]
                val cap = if (chosenProfile == PerformanceProfile.OFF) 100 else (sbCpuCap.progress + 10).coerceIn(10, 100)
                val ramMb = if (chosenProfile == PerformanceProfile.OFF) 0 else progressToRamMb(sbRamLimit.progress)
                val intervalSec = etTapIntervalSec.text.toString().toIntOrNull()?.coerceIn(1, 900) ?: 180
                val schedMin = scheduleValues[spScheduled.selectedItemPosition.coerceIn(0, scheduleValues.lastIndex)]

                val updatedItem = InstanceConfig(
                    id = existing?.id ?: "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = label,
                    packageName = pkg,
                    robloxUsername = existing?.robloxUsername.orEmpty(),
                    placeIdOrLink = target,
                    autoRejoin = swAutoRejoin.isChecked,
                    scheduledRejoinMinutes = schedMin,
                    autoTapEnabled = swAutoTap.isChecked,
                    tapIntervalSec = intervalSec,
                    antiAfkJumpSwipe = swAntiAfkSwipe.isChecked,
                    tapPoints = workingTapPoints,
                    cpuCapPercent = cap,
                    ramLimitMb = ramMb,
                    performanceProfile = chosenProfile,
                    orientationMode = existing?.orientationMode ?: 0,
                    isRunning = existing?.isRunning ?: false,
                    virtualDisplayId = existing?.virtualDisplayId ?: -1,
                    rejoinCount = existing?.rejoinCount ?: 0,
                    startedAtEpochMs = existing?.startedAtEpochMs ?: 0L,
                    statusText = existing?.statusText ?: "Stopped"
                )

                val current = repository.loadInstances().toMutableList()
                val replaceIdx = current.indexOfFirst { it.id == updatedItem.id }
                if (replaceIdx >= 0) {
                    current[replaceIdx] = updatedItem
                } else {
                    current.add(updatedItem)
                }
                repository.saveInstances(current)
                refreshLiveUi()
            }
            .setNegativeButton("Cancel", null)

        if (existing != null) {
            builder.setNeutralButton("Delete") { _, _ ->
                if (existing.isRunning) {
                    InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ONE, existing.id)
                }
                val current = repository.loadInstances().filterNot { it.id == existing.id }
                repository.saveInstances(current)
                SessionRuntimeState.runtimeById.remove(existing.id)
                refreshLiveUi()
            }
        }

        builder.show()
    }
}
