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
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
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
import com.kenshi.multimanager.root.RobloxCookieInjector
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.VirtualUserManager
import com.kenshi.multimanager.service.FloatingReturnService
import com.kenshi.multimanager.service.FullShutdownHelper
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.ui.AutoTapIntervalDialog
import com.kenshi.multimanager.ui.CloneAppAdapter
import com.kenshi.multimanager.ui.FullControlActivity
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
    private var currentSettingsSubTab: SettingsSubTab = SettingsSubTab.SERVER
    private var focusedInstanceId: String? = null
    private var gatewayVisible: Boolean = false

    private enum class NavTab { SESSIONS, CLONES, SETTINGS }
    private enum class SettingsSubTab { SERVER, LIMITER, SYSTEM }

    private val runtimeListener: () -> Unit = {
        refreshLiveUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = InstanceRepository(this)
        instances = repository.loadInstances()

        if (BuildConfig.IS_VIRTUAL_EDITION) {
            binding.tvHeaderTitle.text = "KENSHI VIRTUAL"
            binding.navClones.text = "Virtual Slots"
            binding.btnImportAllClones.text = "+ New Slot"
            binding.btnEmptyScanClones.text = "Create Virtual Slot"
            binding.tvEmptySubtitle.text = "Create an isolated virtual slot from your installed Roblox APK."
        } else {
            binding.tvHeaderTitle.text = "KENSHI"
            binding.navClones.text = "Packages"
        }

        instanceAdapter = InstanceAdapter(
            items = instances,
            viewMode = currentViewMode,
            onToggleStart = { inst -> toggleInstanceRun(inst) },
            onRejoin = { inst -> triggerRejoin(inst) },
            onJumpMain = { inst -> jumpToInstance(inst) },
            onConfigure = { inst -> showConfigureDialog(inst) },
            onToggleAutoTapLive = { inst, enabled -> toggleAutoTapLive(inst, enabled) },
            onOpenIntervalDialog = { inst ->
                AutoTapIntervalDialog.show(this, repository, inst.id) { refreshLiveUi() }
            },
            onRotateInstance = { inst -> rotateInstance(inst) },
            onOpenFullControl = { inst -> openFullControl(inst) },
            onFocusInstance = { inst ->
                focusedInstanceId = inst.id
                switchViewMode(LiveViewMode.FOCUS)
            },
            onTestTap = { inst ->
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_TEST_TAP_ONE, inst.id)
                Toast.makeText(this, "Test tap sent to ${inst.accountLabel}", Toast.LENGTH_SHORT).show()
            },
            onTapMoved = { inst, tapPoint ->
                repository.updateInstance(inst.id) { cur ->
                    cur.copy(tapPoints = listOf(tapPoint))
                }
                Toast.makeText(
                    this,
                    "Tap target saved (${(tapPoint.xRatio * 100).toInt()}%, ${(tapPoint.yRatio * 100).toInt()}%)",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onInteractiveTouch = { inst, rt, actionStr, rx, ry, downTime ->
                forwardFocusTouch(inst, rt, actionStr, rx, ry, downTime)
            }
        )

        cloneAdapter = CloneAppAdapter(emptyList()) { cloneApp ->
            if (BuildConfig.IS_VIRTUAL_EDITION) {
                createAndAddVirtualSlot(cloneApp.packageName, cloneApp.appLabel)
            } else {
                addInstanceFromClone(cloneApp)
            }
        }

        applyLayoutManager()
        binding.rvInstances.adapter = instanceAdapter
        binding.rvClones.layoutManager = LinearLayoutManager(this)
        binding.rvClones.adapter = cloneAdapter

        UiSwitchStyler.style(
            binding.swGlobalAutoRejoin,
            binding.swAutoApplyDisplayTweaks
        )

        val initSettings = repository.loadGlobalSettings()
        applyAppOrientationFromSettings()
        if (initSettings.autoApplyDisplayTweaks) {
            bgExecutor.execute {
                if (RootShell.isRootAvailable()) {
                    RootShell.applySmallestWidthDp(initSettings.targetSmallestWidthDp)
                }
            }
        }

        setupGatewayActions()
        setupViewModeTabs()
        setupTopActions()
        setupMainNavTabs()
        setupClonesTabActions()
        setupSettingsTabActions()

        evaluateInitialGateway()
    }

    override fun onResume() {
        super.onResume()
        applyAppOrientationFromSettings()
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
        stopLiveFramePoller()
        frameScheduler.shutdownNow()
        touchExecutor.shutdownNow()
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutManager()
        updateFocusViewportMaxHeight()
        refreshFocusChipsAndAdapter()
    }

    // ==================== One-Time System Setup Gateway ====================

    private fun evaluateInitialGateway() {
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
        scanInstalledClones(autoImportIfEmpty = !repository.hasSavedInstances() && !BuildConfig.IS_VIRTUAL_EDITION)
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

        binding.btnGwBatteryFix.setOnClickListener { requestBatteryExemption() }
        binding.btnGwOverlayFix.setOnClickListener { openOverlaySettings() }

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

        binding.tvGwBatteryStatus.text = if (batteryOk) "OK" else "RESTRICTED"
        binding.tvGwBatteryStatus.setTextColor(
            Color.parseColor(if (batteryOk) "#10B981" else "#F59E0B")
        )
        binding.btnGwBatteryFix.visibility = if (batteryOk) View.GONE else View.VISIBLE

        binding.tvGwOverlayStatus.text = if (overlayOk) "OK" else "OPTIONAL"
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
            var vdDetail = "Waiting for root access..."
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
                    binding.tvGwRootDetail.text = "Root access active and ready."
                } else {
                    binding.tvGwRootStatus.text = "DENIED"
                    binding.tvGwRootStatus.setTextColor(Color.parseColor("#EF4444"))
                    binding.tvGwRootDetail.text = "Enable Root Permission in Redfinger settings, then tap Recheck."
                }

                binding.tvGwVdStatus.text = if (vdOk) "READY" else if (rootOk) "UNAVAILABLE" else "WAITING"
                binding.tvGwVdStatus.setTextColor(
                    Color.parseColor(if (vdOk) "#10B981" else if (rootOk) "#EF4444" else "#94A3B8")
                )
                binding.tvGwVdDetail.text = vdDetail

                binding.btnGwEnterApp.isEnabled = rootOk
                binding.btnGwEnterApp.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (rootOk) "#10B981" else "#334155")
                )
                binding.btnGwEnterApp.text = if (rootOk) {
                    "Continue"
                } else {
                    "Grant Root Access First"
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
                    Toast.makeText(this, "Open Settings > Battery > Unrestricted", Toast.LENGTH_SHORT).show()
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

    // ==================== Ultra-Light On-Demand Live Frame Streaming ====================

    private fun startLiveFramePoller() {
        stopLiveFramePoller()
        if (SessionRuntimeState.ecoPreviewPaused && currentViewMode != LiveViewMode.FOCUS) {
            return
        }
        val delayMs = if (currentViewMode == LiveViewMode.FOCUS) 160L else 1200L
        frameFuture = frameScheduler.scheduleWithFixedDelay({
            runCatching { pollLiveFramesTick() }
        }, 120L, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun stopLiveFramePoller() {
        frameFuture?.cancel(true)
        frameFuture = null
    }

    private fun pollLiveFramesTick() {
        if (gatewayVisible || currentNavTab != NavTab.SESSIONS || currentViewMode == LiveViewMode.LIST) {
            return
        }
        if (SessionRuntimeState.ecoPreviewPaused && currentViewMode != LiveViewMode.FOCUS) {
            return
        }
        if (!SessionRuntimeState.daemonConnected) return

        val visibleItems = instanceAdapter.getCurrentItems()
        if (visibleItems.isEmpty()) return

        val useThumbnail = currentViewMode != LiveViewMode.FOCUS
        for (idx in visibleItems.indices) {
            val inst = visibleItems[idx]
            if (!inst.isRunning) continue
            val rt = SessionRuntimeState.runtimeById[inst.id] ?: continue
            if (rt.displayId <= 0) continue

            val bmp = DaemonClient.fetchFrame(inst.id, thumbnail = useThumbnail) ?: continue
            SessionRuntimeState.runtimeById[inst.id] = rt.copy(
                latestFrame = bmp,
                frameWidth = if (!useThumbnail && bmp.width > 0) bmp.width else rt.frameWidth,
                frameHeight = if (!useThumbnail && bmp.height > 0) bmp.height else rt.frameHeight,
                isPortrait = if (bmp.width > 0 && bmp.height > 0) bmp.height > bmp.width else rt.isPortrait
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
                    setSingleLine(true)
                    setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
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
                val reservedPx = (118 * density).toInt()
                val avail = (rvH - reservedPx).coerceIn((130 * density).toInt(), (360 * density).toInt())
                instanceAdapter.setFocusPreviewMaxHeight(avail)
            }
        }
    }

    private fun applyAppOrientationFromSettings() {
        val mode = repository.loadGlobalSettings().screenOrientationMode
        val desired = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_USER
        }
        if (requestedOrientation != desired) {
            requestedOrientation = desired
        }
    }

    // ==================== Top Actions & Exit ====================

    private fun setupTopActions() {
        binding.btnAddInstance.setOnClickListener {
            if (BuildConfig.IS_VIRTUAL_EDITION) {
                promptCreateVirtualSlot()
            } else {
                showConfigureDialog(null)
            }
        }
        binding.btnEmptyScanClones.setOnClickListener {
            if (BuildConfig.IS_VIRTUAL_EDITION) {
                promptCreateVirtualSlot()
            } else {
                switchNavTab(NavTab.CLONES)
                scanInstalledClones(autoImportIfEmpty = false)
            }
        }

        binding.btnEcoPreview.setOnClickListener {
            val nextEco = !SessionRuntimeState.ecoPreviewPaused
            SessionRuntimeState.ecoPreviewPaused = nextEco
            updateEcoPreviewButtonStyle()
            startLiveFramePoller()
            refreshLiveUi()
            val msg = if (nextEco) {
                "Eco mode ON (Grid preview paused)"
            } else {
                "Eco mode OFF (Live preview resumed)"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        updateEcoPreviewButtonStyle()

        binding.btnStartAll.setOnClickListener {
            if (instances.isEmpty()) {
                Toast.makeText(this, "Add an instance first", Toast.LENGTH_SHORT).show()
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

        binding.btnStopAll.setOnClickListener {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ALL)
            Toast.makeText(this, "Stopping all instances...", Toast.LENGTH_SHORT).show()
        }

        binding.btnExitApp.setOnClickListener {
            showExitDialog()
        }
    }

    private fun updateEcoPreviewButtonStyle() {
        val active = SessionRuntimeState.ecoPreviewPaused
        binding.btnEcoPreview.text = if (active) "Eco: ON" else "Eco: OFF"
        binding.btnEcoPreview.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (active) "#0F766E" else "#1E293B")
        )
        binding.btnEcoPreview.setTextColor(
            Color.parseColor(if (active) "#FFFFFF" else "#CBD5E1")
        )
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
            .setTitle("Start Instances")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Start Selected") { _, _ ->
                val chosenIds = ArrayList<String>()
                for (i in currentList.indices) {
                    if (checked[i]) chosenIds.add(currentList[i].id)
                }
                if (chosenIds.isEmpty()) {
                    Toast.makeText(this, "No instance selected", Toast.LENGTH_SHORT).show()
                } else {
                    InstanceMonitorService.sendStartSelected(this, chosenIds)
                    Toast.makeText(this, "Starting ${chosenIds.size} instance(s)...", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Start All") { _, _ ->
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_START_ALL)
                Toast.makeText(this, "Starting all instances...", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showExitDialog() {
        AlertDialog.Builder(this)
            .setTitle("Exit Kenshi")
            .setMessage("Choose how to close the app:")
            .setPositiveButton("Stop All & Exit") { _, _ ->
                executeFullExit(stopInstances = true)
            }
            .setNeutralButton("Exit Manager Only") { _, _ ->
                executeFullExit(stopInstances = false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeFullExit(stopInstances: Boolean) {
        stopLiveFramePoller()
        frameScheduler.shutdownNow()
        touchExecutor.shutdownNow()
        bgExecutor.shutdownNow()
        Toast.makeText(this, "Shutting down...", Toast.LENGTH_SHORT).show()
        FullShutdownHelper.shutdownAndExit(this, stopInstances)
    }

    // ==================== Top Navigation Tabs ====================

    private fun setupMainNavTabs() {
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
            if (BuildConfig.IS_VIRTUAL_EDITION) {
                promptCreateVirtualSlot()
                return@setOnClickListener
            }
            val robloxOnly = detectedApps.filter { it.isLikelyRoblox }
            if (robloxOnly.isEmpty()) {
                Toast.makeText(this, "No Roblox packages found. Tap + Add manually.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val added = importRobloxClones(robloxOnly)
            Toast.makeText(this, "Imported $added Roblox package(s)", Toast.LENGTH_SHORT).show()
            switchNavTab(NavTab.SESSIONS)
        }
    }

    // ==================== Touch-Safe Profile + CPU/RAM Helpers ====================

    private fun ramMbToProgress(mb: Int): Int =
        if (mb <= 0) 0 else (((mb - 1024 + 256) / 512) + 1).coerceIn(1, 15)

    private fun progressToRamMb(progress: Int): Int =
        if (progress <= 0) 0 else (1024 + (progress - 1) * 512).coerceIn(1024, 8192)

    private fun formatRamMb(mb: Int): String =
        if (mb <= 0) "Unlimited" else String.format(Locale.US, "%.1f GB (%d MB)", mb / 1024f, mb)

    private fun bindTouchSafeProfileControls(
        btnSaver: Button,
        btnBalanced: Button,
        btnPerf: Button,
        btnOff: Button,
        sbCpuCap: SeekBar,
        tvCpuValue: TextView,
        sbRamLimit: SeekBar,
        tvRamValue: TextView,
        initialProfile: PerformanceProfile,
        initialCpuCap: Int,
        initialRamMb: Int,
        onStateChanged: (PerformanceProfile, Int, Int) -> Unit
    ) {
        sbCpuCap.max = 90
        sbRamLimit.max = 15
        var selectedProfile = initialProfile
        var updating = false

        fun styleProfileButtons(profile: PerformanceProfile) {
            val activeBg = Color.parseColor("#4F46E5")
            val idleBg = Color.parseColor("#1E293B")
            val map = listOf(
                PerformanceProfile.ULTRA_SAVER to btnSaver,
                PerformanceProfile.BALANCED to btnBalanced,
                PerformanceProfile.PERFORMANCE to btnPerf,
                PerformanceProfile.OFF to btnOff
            )
            for ((p, b) in map) {
                val active = p == profile
                b.backgroundTintList = ColorStateList.valueOf(if (active) activeBg else idleBg)
                b.setTextColor(if (active) Color.WHITE else Color.parseColor("#E2E8F0"))
            }
        }

        fun updateLabelsAndNotify(profile: PerformanceProfile, cpuCap: Int, ramMb: Int) {
            tvCpuValue.text = when (profile) {
                PerformanceProfile.OFF -> "CPU Limit: Unlimited"
                PerformanceProfile.CUSTOM -> "CPU Limit: $cpuCap% (Custom)"
                else -> "CPU Limit: $cpuCap% (${profile.label})"
            }
            tvRamValue.text = when (profile) {
                PerformanceProfile.OFF -> "RAM Limit: Unlimited"
                PerformanceProfile.CUSTOM -> "RAM Limit: ${formatRamMb(ramMb)} (Custom)"
                else -> "RAM Limit: ${formatRamMb(ramMb)} (${profile.label})"
            }
            styleProfileButtons(profile)
            onStateChanged(profile, cpuCap, ramMb)
        }

        fun selectPreset(profile: PerformanceProfile) {
            updating = true
            selectedProfile = profile
            when (profile) {
                PerformanceProfile.OFF -> {
                    sbCpuCap.progress = 90
                    sbCpuCap.isEnabled = false
                    sbRamLimit.progress = 0
                    sbRamLimit.isEnabled = false
                    updateLabelsAndNotify(profile, 100, 0)
                }
                else -> {
                    sbCpuCap.isEnabled = true
                    sbRamLimit.isEnabled = true
                    sbCpuCap.progress = (profile.defaultCpuCapPercent - 10).coerceIn(0, 90)
                    sbRamLimit.progress = ramMbToProgress(profile.defaultRamLimitMb)
                    updateLabelsAndNotify(profile, profile.defaultCpuCapPercent, profile.defaultRamLimitMb)
                }
            }
            updating = false
        }

        btnSaver.setOnClickListener { selectPreset(PerformanceProfile.ULTRA_SAVER) }
        btnBalanced.setOnClickListener { selectPreset(PerformanceProfile.BALANCED) }
        btnPerf.setOnClickListener { selectPreset(PerformanceProfile.PERFORMANCE) }
        btnOff.setOnClickListener { selectPreset(PerformanceProfile.OFF) }

        sbCpuCap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updating || !fromUser) return
                updating = true
                selectedProfile = PerformanceProfile.CUSTOM
                val c = (progress + 10).coerceIn(10, 100)
                val r = progressToRamMb(sbRamLimit.progress)
                updateLabelsAndNotify(selectedProfile, c, r)
                updating = false
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        sbRamLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updating || !fromUser) return
                updating = true
                selectedProfile = PerformanceProfile.CUSTOM
                val c = (sbCpuCap.progress + 10).coerceIn(10, 100)
                val r = progressToRamMb(progress)
                updateLabelsAndNotify(selectedProfile, c, r)
                updating = false
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        updating = true
        val effCpu = if (initialProfile == PerformanceProfile.OFF) 100 else initialCpuCap
        val effRam = if (initialProfile == PerformanceProfile.OFF) 0 else initialRamMb
        sbCpuCap.progress = (effCpu - 10).coerceIn(0, 90)
        sbCpuCap.isEnabled = initialProfile != PerformanceProfile.OFF
        sbRamLimit.progress = ramMbToProgress(effRam)
        sbRamLimit.isEnabled = initialProfile != PerformanceProfile.OFF
        updateLabelsAndNotify(initialProfile, effCpu, effRam)
        updating = false
    }

    private fun styleChoiceGroup(pairs: List<Pair<Int, Button>>, selectedValue: Int) {
        val activeBg = Color.parseColor("#4F46E5")
        val idleBg = Color.parseColor("#1E293B")
        for ((valId, btn) in pairs) {
            val active = valId == selectedValue
            btn.backgroundTintList = ColorStateList.valueOf(if (active) activeBg else idleBg)
            btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#E2E8F0"))
        }
    }

    // ==================== Tabbed Global Settings ====================

    private fun setupSettingsTabActions() {
        binding.tabSetServer.setOnClickListener { switchSettingsSubTab(SettingsSubTab.SERVER) }
        binding.tabSetLimiter.setOnClickListener { switchSettingsSubTab(SettingsSubTab.LIMITER) }
        binding.tabSetSystem.setOnClickListener { switchSettingsSubTab(SettingsSubTab.SYSTEM) }
        switchSettingsSubTab(SettingsSubTab.SERVER)

        loadSettingsIntoUi()

        val schedPairs = listOf(
            0 to binding.btnSchedOff,
            60 to binding.btnSched60,
            120 to binding.btnSched120,
            240 to binding.btnSched240
        )
        for ((minVal, btn) in schedPairs) {
            btn.setOnClickListener {
                val cur = repository.loadGlobalSettings().copy(globalScheduledRejoinMin = minVal)
                repository.saveGlobalSettings(cur)
                styleChoiceGroup(schedPairs, minVal)
            }
        }

        val staggerPairs = listOf(
            5 to binding.btnStagger5,
            10 to binding.btnStagger10,
            20 to binding.btnStagger20
        )
        for ((secVal, btn) in staggerPairs) {
            btn.setOnClickListener {
                val cur = repository.loadGlobalSettings().copy(staggerDelaySec = secVal)
                repository.saveGlobalSettings(cur)
                styleChoiceGroup(staggerPairs, secVal)
            }
        }

        binding.btnApplyServerToAll.setOnClickListener {
            val saved = repository.loadGlobalSettings()
            val newLink = binding.etGlobalTargetLink.text.toString().trim()
            val newRejoin = binding.swGlobalAutoRejoin.isChecked
            val nextGlobal = saved.copy(
                defaultTargetLink = newLink,
                globalAutoRejoin = newRejoin
            )
            repository.saveGlobalSettings(nextGlobal)

            val updated = repository.loadInstances().map { cur ->
                cur.copy(
                    placeIdOrLink = newLink,
                    autoRejoin = newRejoin,
                    scheduledRejoinMinutes = nextGlobal.globalScheduledRejoinMin
                )
            }
            repository.saveInstances(updated)
            instances = updated.toMutableList()
            refreshFocusChipsAndAdapter()
            Toast.makeText(this, "Game settings applied to ${updated.size} instances", Toast.LENGTH_SHORT).show()
        }

        binding.btnApplyLimiterToAll.setOnClickListener {
            val s = repository.loadGlobalSettings()
            val updated = repository.loadInstances().map { cur ->
                cur.copy(
                    performanceProfile = s.globalProfile,
                    cpuCapPercent = s.globalCpuCapPercent,
                    ramLimitMb = s.globalRamLimitMb
                )
            }
            repository.saveInstances(updated)
            instances = updated.toMutableList()
            refreshFocusChipsAndAdapter()
            Toast.makeText(this, "Limiter applied to ${updated.size} instances", Toast.LENGTH_SHORT).show()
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
                    false to "Root permission required"
                }
                runOnUiThread {
                    binding.tvDisplayTweaksStatus.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun applyOriSetting(mode: Int) {
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(screenOrientationMode = mode))
            applyAppOrientationFromSettings()
            updateDisplayTweaksLabels(mode, cur.targetSmallestWidthDp)
        }

        binding.btnDpi540.setOnClickListener { applyDpiTarget(540) }
        binding.btnDpi560.setOnClickListener { applyDpiTarget(560) }
        binding.btnDpi360.setOnClickListener { applyDpiTarget(360, isReset = true) }
        binding.btnOriAuto.setOnClickListener { applyOriSetting(0) }
        binding.btnOriLandscape.setOnClickListener { applyOriSetting(2) }
        binding.btnOriPortrait.setOnClickListener { applyOriSetting(1) }

        binding.swAutoApplyDisplayTweaks.setOnCheckedChangeListener { _, isChecked ->
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(autoApplyDisplayTweaks = isChecked))
        }

        binding.btnPatchLowGfxAll.setOnClickListener {
            val list = repository.loadInstances()
            if (list.isEmpty()) {
                Toast.makeText(this, "No instances configured", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            bgExecutor.execute {
                if (RootShell.isRootAvailable()) {
                    for (inst in list) {
                        RootShell.patchLowGraphicsXml(inst.packageName, inst.userId)
                    }
                    runOnUiThread {
                        Toast.makeText(this, "Low Graphics XML applied to ${list.size} instances", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.btnOpenGateway.setOnClickListener {
            showGatewayOverlay()
            refreshGatewayStatus(forceRootRefresh = true)
        }

        binding.btnTestRoot.setOnClickListener {
            binding.tvRootDiagResult.text = "Checking Root & VirtualDisplay..."
            bgExecutor.execute {
                val rootOk = RootShell.isRootAvailable(forceRefresh = true)
                val (vdOk, vdMsg) = if (rootOk) {
                    DaemonClient.testVirtualDisplayCapability(this)
                } else {
                    false to "Root permission denied"
                }
                val msg = if (rootOk) {
                    "Root: GRANTED (uid=0) | $vdMsg"
                } else {
                    "Root: DENIED — Enable Root Permission in Redfinger settings."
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

    private fun switchSettingsSubTab(sub: SettingsSubTab) {
        currentSettingsSubTab = sub
        binding.panelSetServer.visibility = if (sub == SettingsSubTab.SERVER) View.VISIBLE else View.GONE
        binding.panelSetLimiter.visibility = if (sub == SettingsSubTab.LIMITER) View.VISIBLE else View.GONE
        binding.panelSetSystem.visibility = if (sub == SettingsSubTab.SYSTEM) View.VISIBLE else View.GONE

        val pairs = listOf(
            SettingsSubTab.SERVER to binding.tabSetServer,
            SettingsSubTab.LIMITER to binding.tabSetLimiter,
            SettingsSubTab.SYSTEM to binding.tabSetSystem
        )
        for ((s, tv) in pairs) {
            if (s == sub) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(Color.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    private fun updateDisplayTweaksLabels(oriMode: Int, swDp: Int) {
        val oriLabel = when (oriMode) {
            2 -> "Landscape"
            1 -> "Portrait"
            else -> "Auto"
        }
        binding.tvDisplayTweaksStatus.text = "Orientation: $oriLabel • DPI: $swDp"

        styleChoiceGroup(
            listOf(
                0 to binding.btnOriAuto,
                2 to binding.btnOriLandscape,
                1 to binding.btnOriPortrait
            ),
            oriMode
        )
        styleChoiceGroup(
            listOf(
                540 to binding.btnDpi540,
                560 to binding.btnDpi560,
                360 to binding.btnDpi360
            ),
            swDp
        )
    }

    private fun loadSettingsIntoUi() {
        val s = repository.loadGlobalSettings()
        binding.etGlobalTargetLink.setText(s.defaultTargetLink)
        binding.swGlobalAutoRejoin.isChecked = s.globalAutoRejoin
        binding.swAutoApplyDisplayTweaks.isChecked = s.autoApplyDisplayTweaks

        styleChoiceGroup(
            listOf(
                0 to binding.btnSchedOff,
                60 to binding.btnSched60,
                120 to binding.btnSched120,
                240 to binding.btnSched240
            ),
            s.globalScheduledRejoinMin
        )
        styleChoiceGroup(
            listOf(
                5 to binding.btnStagger5,
                10 to binding.btnStagger10,
                20 to binding.btnStagger20
            ),
            s.staggerDelaySec
        )
        updateDisplayTweaksLabels(s.screenOrientationMode, s.targetSmallestWidthDp)

        bindTouchSafeProfileControls(
            btnSaver = binding.btnProfSaver,
            btnBalanced = binding.btnProfBalanced,
            btnPerf = binding.btnProfPerf,
            btnOff = binding.btnProfOff,
            sbCpuCap = binding.sbGlobalCpuCap,
            tvCpuValue = binding.tvGlobalCpuValue,
            sbRamLimit = binding.sbGlobalRamLimit,
            tvRamValue = binding.tvGlobalRamValue,
            initialProfile = s.globalProfile,
            initialCpuCap = s.globalCpuCapPercent,
            initialRamMb = s.globalRamLimitMb
        ) { profile, cpu, ram ->
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(
                cur.copy(
                    globalProfile = profile,
                    globalCpuCapPercent = cpu,
                    globalRamLimitMb = ram
                )
            )
        }
    }

    // ==================== Clones & Virtual Slots ====================

    private fun scanInstalledClones(autoImportIfEmpty: Boolean) {
        bgExecutor.execute {
            val scanned = PackageScanner.scanInstalledApps(this, onlyThirdParty = true)
            runOnUiThread {
                detectedApps = scanned
                cloneAdapter.updateData(scanned)
                val robloxCount = scanned.count { it.isLikelyRoblox }
                binding.tvClonesSummary.text = if (BuildConfig.IS_VIRTUAL_EDITION) {
                    "Base APKs: $robloxCount Roblox found"
                } else {
                    "Found $robloxCount Roblox APK(s)"
                }

                if (autoImportIfEmpty && robloxCount > 0) {
                    val added = importRobloxClones(scanned.filter { it.isLikelyRoblox })
                    if (added > 0) {
                        Toast.makeText(this, "Imported $added Roblox instance(s)", Toast.LENGTH_SHORT).show()
                    }
                }
                refreshLiveUi()
            }
        }
    }

    private fun promptCreateVirtualSlot() {
        val robloxApps = detectedApps.filter { it.isLikelyRoblox }.ifEmpty { detectedApps }
        if (robloxApps.isEmpty()) {
            scanInstalledClones(autoImportIfEmpty = false)
            Toast.makeText(this, "Scanning installed Roblox APK...", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = robloxApps.map { "${it.appLabel} (${it.packageName})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Create Virtual Slot From APK")
            .setItems(labels) { _, which ->
                val chosen = robloxApps[which]
                createAndAddVirtualSlot(chosen.packageName, chosen.appLabel)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createAndAddVirtualSlot(basePackageName: String, baseLabel: String) {
        val current = repository.loadInstances()
        val hasMainZero = current.any { it.packageName == basePackageName && it.userId == 0 }
        if (!hasMainZero) {
            val s = repository.loadGlobalSettings()
            val idx = current.size + 1
            val item = InstanceConfig(
                id = "inst_${UUID.randomUUID().toString().take(8)}",
                accountLabel = "Slot $idx ($baseLabel • Main)",
                packageName = basePackageName,
                userId = 0,
                placeIdOrLink = s.defaultTargetLink,
                autoRejoin = s.globalAutoRejoin,
                scheduledRejoinMinutes = s.globalScheduledRejoinMin,
                autoTapEnabled = false,
                tapIntervalSec = s.globalTapIntervalSec,
                antiAfkJumpSwipe = false,
                cpuCapPercent = s.globalCpuCapPercent,
                ramLimitMb = s.globalRamLimitMb,
                performanceProfile = s.globalProfile
            )
            val updated = current.toMutableList().apply { add(item) }
            repository.saveInstances(updated)
            instances = updated
            refreshLiveUi()
            switchNavTab(NavTab.SESSIONS)
            Toast.makeText(this, "Added Slot $idx (Main User)", Toast.LENGTH_SHORT).show()
            return
        }

        Toast.makeText(this, "Creating isolated virtual user slot...", Toast.LENGTH_SHORT).show()
        bgExecutor.execute {
            val slotNum = current.size + 1
            val (newUid, msg) = VirtualUserManager.createVirtualSlot(this, basePackageName, slotNum)
            runOnUiThread {
                if (newUid > 0) {
                    val s = repository.loadGlobalSettings()
                    val latest = repository.loadInstances().toMutableList()
                    latest.add(
                        InstanceConfig(
                            id = "inst_${UUID.randomUUID().toString().take(8)}",
                            accountLabel = "Slot $slotNum (Virtual #$newUid)",
                            packageName = basePackageName,
                            userId = newUid,
                            placeIdOrLink = s.defaultTargetLink,
                            autoRejoin = s.globalAutoRejoin,
                            scheduledRejoinMinutes = s.globalScheduledRejoinMin,
                            autoTapEnabled = false,
                            tapIntervalSec = s.globalTapIntervalSec,
                            antiAfkJumpSwipe = false,
                            cpuCapPercent = s.globalCpuCapPercent,
                            ramLimitMb = s.globalRamLimitMb,
                            performanceProfile = s.globalProfile
                        )
                    )
                    repository.saveInstances(latest)
                    instances = latest
                    refreshLiveUi()
                    switchNavTab(NavTab.SESSIONS)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun importRobloxClones(clones: List<InstalledCloneApp>): Int {
        val current = repository.loadInstances().toMutableList()
        val existingKeys = current.map { "${it.userId}:${it.packageName}" }.toSet()
        val s = repository.loadGlobalSettings()
        var added = 0
        for (app in clones) {
            if (existingKeys.contains("0:${app.packageName}")) continue
            val idx = current.size + 1
            current.add(
                InstanceConfig(
                    id = "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = "Account $idx (${app.appLabel})",
                    packageName = app.packageName,
                    userId = 0,
                    placeIdOrLink = s.defaultTargetLink,
                    autoRejoin = s.globalAutoRejoin,
                    scheduledRejoinMinutes = s.globalScheduledRejoinMin,
                    autoTapEnabled = false,
                    tapIntervalSec = s.globalTapIntervalSec,
                    antiAfkJumpSwipe = false,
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
            accountLabel = "Account $idx (${app.appLabel})",
            packageName = app.packageName,
            userId = 0,
            placeIdOrLink = s.defaultTargetLink,
            autoRejoin = s.globalAutoRejoin,
            scheduledRejoinMinutes = s.globalScheduledRejoinMin,
            autoTapEnabled = false,
            tapIntervalSec = s.globalTapIntervalSec,
            antiAfkJumpSwipe = false,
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
            if (enabled) "Auto-Tap ON • Drag blue circle to set target" else "Auto-Tap OFF",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun rotateInstance(target: InstanceConfig) {
        InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_ROTATE_ONE, target.id)
    }

    private fun openFullControl(target: InstanceConfig) {
        val intent = Intent(this, FullControlActivity::class.java).apply {
            putExtra(FullControlActivity.EXTRA_INSTANCE_ID, target.id)
        }
        startActivity(intent)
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

        binding.tvHeaderBadge.text = "$inGameCount/$activeCount Active"
        binding.tvHeaderBadge.setTextColor(
            Color.parseColor(if (SessionRuntimeState.rootAvailable) "#34D399" else "#F87171")
        )
        binding.tvHeaderTelemetry.text = String.format(
            Locale.US,
            "RAM %.1f/%.0fG • CPU %d%%",
            tel.ramUsedGb,
            tel.ramTotalGb,
            tel.totalCpuPercent
        )

        binding.layoutEmptySessions.visibility = if (instances.isEmpty()) View.VISIBLE else View.GONE
        binding.rvInstances.visibility = if (instances.isEmpty()) View.GONE else View.VISIBLE

        refreshFocusChipsAndAdapter()
    }

    // ==================== Specific-Instance Configure Dialog (Zero Spinners) ====================

    private fun showConfigureDialog(existing: InstanceConfig?) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_configure_instance, null)
        val etAccount = dialogView.findViewById<EditText>(R.id.etAccountLabel)
        val btnPickPackage = dialogView.findViewById<Button>(R.id.btnPickPackage)
        val etCustomPkg = dialogView.findViewById<EditText>(R.id.etCustomPackage)
        val etTarget = dialogView.findViewById<EditText>(R.id.etPlaceIdOrLink)
        val tvParsedPreview = dialogView.findViewById<TextView>(R.id.tvParsedLinkPreview)

        val btnProfSaver = dialogView.findViewById<Button>(R.id.btnDlgProfSaver)
        val btnProfBalanced = dialogView.findViewById<Button>(R.id.btnDlgProfBalanced)
        val btnProfPerf = dialogView.findViewById<Button>(R.id.btnDlgProfPerf)
        val btnProfOff = dialogView.findViewById<Button>(R.id.btnDlgProfOff)
        val sbCpuCap = dialogView.findViewById<SeekBar>(R.id.sbCpuCap)
        val tvCpuCapValue = dialogView.findViewById<TextView>(R.id.tvCpuCapValue)
        val sbRamLimit = dialogView.findViewById<SeekBar>(R.id.sbRamLimit)
        val tvRamLimitValue = dialogView.findViewById<TextView>(R.id.tvRamLimitValue)

        val swAutoRejoin = dialogView.findViewById<SwitchCompat>(R.id.swAutoRejoin)
        val btnSchedOff = dialogView.findViewById<Button>(R.id.btnDlgSchedOff)
        val btnSched60 = dialogView.findViewById<Button>(R.id.btnDlgSched60)
        val btnSched120 = dialogView.findViewById<Button>(R.id.btnDlgSched120)
        val btnSched240 = dialogView.findViewById<Button>(R.id.btnDlgSched240)
        val etCookieInput = dialogView.findViewById<EditText>(R.id.etCookieInput)
        val btnInjectCookie = dialogView.findViewById<Button>(R.id.btnInjectCookie)

        UiSwitchStyler.style(swAutoRejoin)

        val pkgList = detectedApps.map { it.packageName }.ifEmpty { listOf("com.roblox.client") }
        btnPickPackage.setOnClickListener {
            val arr = pkgList.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Select Roblox Package")
                .setItems(arr) { _, which ->
                    etCustomPkg.setText(arr[which])
                }
                .show()
        }

        etTarget.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val parsed = RobloxLinkParser.parse(s?.toString())
                tvParsedPreview.text = "Detected: ${parsed.displaySummary}"
            }
        })

        val g = repository.loadGlobalSettings()
        var chosenProfile = existing?.performanceProfile ?: g.globalProfile
        var chosenCpu = existing?.cpuCapPercent ?: g.globalCpuCapPercent
        var chosenRam = existing?.ramLimitMb ?: g.globalRamLimitMb
        var chosenSchedMin = existing?.scheduledRejoinMinutes ?: g.globalScheduledRejoinMin

        bindTouchSafeProfileControls(
            btnSaver = btnProfSaver,
            btnBalanced = btnProfBalanced,
            btnPerf = btnProfPerf,
            btnOff = btnProfOff,
            sbCpuCap = sbCpuCap,
            tvCpuValue = tvCpuCapValue,
            sbRamLimit = sbRamLimit,
            tvRamValue = tvRamLimitValue,
            initialProfile = chosenProfile,
            initialCpuCap = chosenCpu,
            initialRamMb = chosenRam
        ) { p, c, r ->
            chosenProfile = p
            chosenCpu = c
            chosenRam = r
        }

        val dlgSchedPairs = listOf(
            0 to btnSchedOff,
            60 to btnSched60,
            120 to btnSched120,
            240 to btnSched240
        )
        styleChoiceGroup(dlgSchedPairs, chosenSchedMin)
        for ((minVal, btn) in dlgSchedPairs) {
            btn.setOnClickListener {
                chosenSchedMin = minVal
                styleChoiceGroup(dlgSchedPairs, chosenSchedMin)
            }
        }

        val targetUid = existing?.userId ?: 0
        btnInjectCookie.setOnClickListener {
            val raw = etCookieInput.text.toString().trim()
            val targetPkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
            if (raw.isBlank()) {
                Toast.makeText(this, "Paste a .ROBLOSECURITY cookie first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cleanCookie = RobloxCookieInjector.extractCookie(raw)
            val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("ROBLOSECURITY", cleanCookie))
            btnInjectCookie.isEnabled = false
            btnInjectCookie.text = "Injecting..."
            bgExecutor.execute {
                val (ok, msg) = RobloxCookieInjector.injectCookie(this, targetPkg, targetUid, cleanCookie)
                runOnUiThread {
                    btnInjectCookie.isEnabled = true
                    btnInjectCookie.text = "Inject Cookie"
                    Toast.makeText(this, if (ok) "Success: $msg" else msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        if (existing != null) {
            etAccount.setText(existing.accountLabel)
            etCustomPkg.setText(existing.packageName)
            etTarget.setText(existing.placeIdOrLink)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(existing.placeIdOrLink).displaySummary}"
            swAutoRejoin.isChecked = existing.autoRejoin
        } else {
            etAccount.setText("Account ${instances.size + 1}")
            etCustomPkg.setText(pkgList.firstOrNull() ?: "com.roblox.client")
            etTarget.setText(g.defaultTargetLink)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(g.defaultTargetLink).displaySummary}"
            swAutoRejoin.isChecked = g.globalAutoRejoin
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Instance" else "Edit ${existing.accountLabel}")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val label = etAccount.text.toString().trim().ifEmpty { "Account ${instances.size + 1}" }
                val pkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
                val target = etTarget.text.toString().trim()

                val updatedItem = InstanceConfig(
                    id = existing?.id ?: "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = label,
                    packageName = pkg,
                    userId = existing?.userId ?: 0,
                    robloxUsername = existing?.robloxUsername.orEmpty(),
                    placeIdOrLink = target,
                    autoRejoin = swAutoRejoin.isChecked,
                    scheduledRejoinMinutes = chosenSchedMin,
                    autoTapEnabled = existing?.autoTapEnabled ?: false,
                    tapIntervalSec = existing?.tapIntervalSec ?: g.globalTapIntervalSec,
                    antiAfkJumpSwipe = false,
                    tapPoints = existing?.tapPoints ?: listOf(TapPoint(0.50f, 0.50f)),
                    cpuCapPercent = chosenCpu,
                    ramLimitMb = chosenRam,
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
                if (existing.userId >= 10) {
                    bgExecutor.execute {
                        VirtualUserManager.removeVirtualSlot(existing.userId)
                    }
                }
                refreshLiveUi()
            }
        }

        builder.show()
    }
}
