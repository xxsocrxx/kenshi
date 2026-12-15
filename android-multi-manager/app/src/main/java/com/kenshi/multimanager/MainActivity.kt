package com.kenshi.multimanager

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.kenshi.multimanager.data.AccountRepository
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.databinding.ActivityMainBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.SavedAccount
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.root.DisplaySurfaceBridge
import com.kenshi.multimanager.root.RobloxCookieInjector
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.SystemTelemetry
import com.kenshi.multimanager.root.VirtualUserManager
import com.kenshi.multimanager.service.FloatingReturnService
import com.kenshi.multimanager.service.FullShutdownHelper
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.ui.AutoTapIntervalDialog
import com.kenshi.multimanager.ui.BrowserLoginActivity
import com.kenshi.multimanager.ui.FullscreenSessionDialog
import com.kenshi.multimanager.ui.LibraryInstanceAdapter
import com.kenshi.multimanager.ui.LiveInstanceAdapter
import com.kenshi.multimanager.ui.UiSwitchStyler
import com.kenshi.multimanager.ui.VaultAccountAdapter
import com.kenshi.multimanager.util.DiscordWebhookSender
import com.kenshi.multimanager.util.InstalledCloneApp
import com.kenshi.multimanager.util.PackageScanner
import com.kenshi.multimanager.util.RobloxApiHelper
import com.kenshi.multimanager.util.RobloxLinkParser
import com.kenshi.multimanager.util.SessionLogger
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: InstanceRepository
    private lateinit var accountRepository: AccountRepository

    private lateinit var liveAdapter: LiveInstanceAdapter
    private lateinit var libraryAdapter: LibraryInstanceAdapter
    private lateinit var vaultAdapter: VaultAccountAdapter

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var instances: MutableList<InstanceConfig> = mutableListOf()
    private var accounts: MutableList<SavedAccount> = mutableListOf()
    private var detectedApps: List<InstalledCloneApp> = emptyList()

    private var currentViewMode: LiveViewMode = LiveViewMode.GRID
    private var currentNavTab: NavTab = NavTab.LIVE
    private var currentCfgTab: CfgTab = CfgTab.PERF
    private var focusedInstanceId: String? = null
    private var gatewayVisible: Boolean = false

    private var focusSurface: Surface? = null
    private var focusAttachedInstanceId: String? = null
    private var lastFocusPulseMs: Long = 0L
    private var updatingFocusSwitch = false
    private var loadingConfigSwitches = false

    private enum class NavTab { LIVE, INSTANCES, VAULT, CONFIG }
    private enum class CfgTab { PERF, BEHAVIOUR, AUTOMATION, SYSTEM }

    private val browserLoginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            reloadAccountsAndRefresh()
        }
    }

    private val runtimeListener: () -> Unit = {
        refreshLiveUi()
    }

    private val binderListener: () -> Unit = {
        mainHandler.post {
            if (!gatewayVisible && currentNavTab == NavTab.LIVE) {
                reattachActiveUiSurfaces()
            }
        }
    }

    private val idleUiCheckRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !gatewayVisible) {
                val settings = repository.loadGlobalSettings()
                val idlePaused = SessionRuntimeState.isIdleDrawPaused(settings.idleDrawStop3Min)
                liveAdapter.setIdleDrawPaused(idlePaused)
                updateFocusSurfaceAttachment()
                mainHandler.postDelayed(this, 4000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SessionLogger.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = InstanceRepository(this)
        accountRepository = AccountRepository(this)
        instances = repository.loadInstances()
        accounts = accountRepository.loadAccounts()

        val initSettings = repository.loadGlobalSettings()
        applyAppOrientationFromSettings()
        if (initSettings.autoApplyDisplayTweaks) {
            bgExecutor.execute {
                if (RootShell.isRootAvailable()) {
                    RootShell.applySmallestWidthDp(initSettings.targetSmallestWidthDp)
                }
            }
        }

        setupAdapters()
        setupGatewayActions()
        setupTopCommandRail()
        setupViewModeTabs()
        setupFocusPaneActions()
        setupInstancesTabActions()
        setupVaultTabActions()
        setupConfigTabActions()

        evaluateInitialGateway()
        scanInstalledAppsBackground()
    }

    override fun onResume() {
        super.onResume()
        SessionRuntimeState.markUiInteraction()
        applyAppOrientationFromSettings()
        stopService(Intent(this, FloatingReturnService::class.java))
        SessionRuntimeState.addListener(runtimeListener)
        DisplaySurfaceBridge.addConnectedListener(binderListener)

        instances = repository.loadInstances()
        accounts = accountRepository.loadAccounts()
        if (gatewayVisible) {
            refreshGatewayStatus(forceRootRefresh = false)
        } else {
            refreshLiveUi()
            reattachActiveUiSurfaces()
            mainHandler.removeCallbacks(idleUiCheckRunnable)
            mainHandler.postDelayed(idleUiCheckRunnable, 4000L)
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(idleUiCheckRunnable)
        SessionRuntimeState.removeListener(runtimeListener)
        DisplaySurfaceBridge.removeConnectedListener(binderListener)
        detachFocusSurface()
        liveAdapter.detachAllSurfaces()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        detachFocusSurface()
        liveAdapter.detachAllSurfaces()
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SessionRuntimeState.markUiInteraction()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutManager()
        updateFocusResponsiveLayout()
        refreshFocusPane()
    }

    // ==================== Adapters ====================

    private fun setupAdapters() {
        liveAdapter = LiveInstanceAdapter(
            items = instances,
            viewMode = currentViewMode,
            onSelectFocus = { inst ->
                SessionRuntimeState.markUiInteraction()
                focusInstanceImmediate(inst.id)
                switchViewMode(LiveViewMode.FOCUS)
            },
            onToggleStartStop = { inst -> toggleInstanceStartStop(inst, confirmStop = true) },
            onOpenOptions = { inst -> showConfigureDialog(inst) }
        )

        libraryAdapter = LibraryInstanceAdapter(
            items = instances,
            onLaunchOrStop = { inst -> toggleInstanceStartStop(inst, confirmStop = true) },
            onOptionsMenu = { inst -> showInstanceOptionsSheet(inst) }
        )

        vaultAdapter = VaultAccountAdapter(
            accounts = accounts,
            instances = instances,
            onAccountMenu = { acc -> showAccountOptionsSheet(acc) }
        )

        applyLayoutManager()
        binding.rvLiveInstances.adapter = liveAdapter
        binding.rvLibraryInstances.layoutManager = LinearLayoutManager(this)
        binding.rvLibraryInstances.adapter = libraryAdapter
        binding.rvVaultAccounts.layoutManager = LinearLayoutManager(this)
        binding.rvVaultAccounts.adapter = vaultAdapter

        UiSwitchStyler.style(
            binding.swFocusAutoTap,
            binding.swBehLowerCpu,
            binding.swBehFocusBoost,
            binding.swBehFrameLimiter,
            binding.swBehIdleStop,
            binding.swBehRamTrim,
            binding.swBehMuteAudio,
            binding.swBehLowGfx,
            binding.swGlobalAutoRejoin,
            binding.swGlobalRejoinLastPlace,
            binding.swGlobalAutoTap,
            binding.swGlobalTapOnlyInGame,
            binding.swGlobalTapPlaceLock,
            binding.swAutoApplyDisplayTweaks
        )
    }

    private fun applyAppOrientationFromSettings() {
        val mode = repository.loadGlobalSettings().screenOrientationMode
        val desired = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (requestedOrientation != desired) {
            requestedOrientation = desired
        }
    }

    // ==================== Gateway ====================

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
        detachFocusSurface()
        liveAdapter.detachAllSurfaces()
        binding.layoutGateway.visibility = View.VISIBLE
    }

    private fun hideGatewayAndStartDashboard() {
        gatewayVisible = false
        binding.layoutGateway.visibility = View.GONE
        InstanceMonitorService.startOrUpdate(this)
        refreshLiveUi()
        reattachActiveUiSurfaces()
        mainHandler.removeCallbacks(idleUiCheckRunnable)
        mainHandler.postDelayed(idleUiCheckRunnable, 4000L)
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
        binding.btnGwExitApp.setOnClickListener { executeFullExit(stopInstances = true) }
    }

    private fun refreshGatewayStatus(forceRootRefresh: Boolean) {
        val batteryOk = isIgnoringBatteryOptimizations()
        val overlayOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

        binding.tvGwBatteryStatus.text = if (batteryOk) "OK" else "RESTRICTED"
        binding.tvGwBatteryStatus.setTextColor(Color.parseColor(if (batteryOk) "#10B981" else "#F59E0B"))
        binding.btnGwBatteryFix.visibility = if (batteryOk) View.GONE else View.VISIBLE

        binding.tvGwOverlayStatus.text = if (overlayOk) "OK" else "OPTIONAL"
        binding.tvGwOverlayStatus.setTextColor(Color.parseColor(if (overlayOk) "#10B981" else "#94A3B8"))
        binding.btnGwOverlayFix.visibility = if (overlayOk) View.GONE else View.VISIBLE

        bgExecutor.execute {
            if (forceRootRefresh) RootShell.resetSession()
            val rootOk = RootShell.isRootAvailable(forceRefresh = forceRootRefresh)
            var vdOk = false
            var vdMsg = "Waiting for root..."
            if (rootOk) {
                RootShell.applyMultiInstanceSystemTweaks()
                val (ok, msg) = DaemonClient.testVirtualDisplayCapability(this)
                vdOk = ok
                vdMsg = msg
            }
            runOnUiThread {
                SessionRuntimeState.rootAvailable = rootOk
                SessionRuntimeState.daemonConnected = vdOk
                if (rootOk) {
                    binding.tvGwRootStatus.text = "OK (GRANTED)"
                    binding.tvGwRootStatus.setTextColor(Color.parseColor("#10B981"))
                    binding.tvGwRootDetail.text = "Root access active and verified."
                } else {
                    binding.tvGwRootStatus.text = "DENIED"
                    binding.tvGwRootStatus.setTextColor(Color.parseColor("#EF4444"))
                    binding.tvGwRootDetail.text = "Enable Root in Redfinger Toolbox, then tap Recheck."
                }
                binding.tvGwVdStatus.text = if (vdOk) "READY" else if (rootOk) "FAILED" else "WAITING"
                binding.tvGwVdStatus.setTextColor(
                    Color.parseColor(if (vdOk) "#10B981" else if (rootOk) "#EF4444" else "#94A3B8")
                )
                binding.tvGwVdDetail.text = vdMsg
                binding.btnGwEnterApp.isEnabled = rootOk && vdOk
                binding.btnGwEnterApp.alpha = if (rootOk && vdOk) 1f else 0.45f
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.onFailure {
            Toast.makeText(this, "Set Kenshi Battery to Unrestricted in Android Settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openOverlaySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }.onFailure {
            Toast.makeText(this, "Open Settings > Display over other apps", Toast.LENGTH_SHORT).show()
        }
    }

    // ==================== Top Command Rail ====================

    private fun setupTopCommandRail() {
        binding.navLive.setOnClickListener { switchNavTab(NavTab.LIVE) }
        binding.navInstances.setOnClickListener { switchNavTab(NavTab.INSTANCES) }
        binding.navVault.setOnClickListener { switchNavTab(NavTab.VAULT) }
        binding.navConfig.setOnClickListener { switchNavTab(NavTab.CONFIG) }
        switchNavTab(NavTab.LIVE)

        binding.btnTopStart.setOnClickListener {
            if (instances.isEmpty()) {
                Toast.makeText(this, "Create instances first in Instances", Toast.LENGTH_SHORT).show()
                switchNavTab(NavTab.INSTANCES)
                showAddInstancesStepperDialog()
                return@setOnClickListener
            }
            showStartAccountsDialog()
        }

        binding.btnTopRejoin.setOnClickListener {
            val runningCount = instances.count { it.isRunning }
            if (runningCount == 0) {
                Toast.makeText(this, "No active instances to rejoin", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("Rejoin All Running")
                .setMessage("Restart and rejoin $runningCount active instance(s)?")
                .setPositiveButton("Rejoin All") { _, _ ->
                    InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_REJOIN_ALL)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnTopStopAll.setOnClickListener {
            val runningCount = instances.count { it.isRunning }
            if (runningCount == 0) {
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ALL)
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("Stop All Instances")
                .setMessage("Stop all $runningCount active instance(s)?")
                .setPositiveButton("Stop All") { _, _ ->
                    InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ALL)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnTopExit.setOnClickListener { showExitDialog() }
    }

    private fun switchNavTab(tab: NavTab) {
        SessionRuntimeState.markUiInteraction()
        currentNavTab = tab
        binding.layoutTabLive.visibility = if (tab == NavTab.LIVE) View.VISIBLE else View.GONE
        binding.layoutTabInstances.visibility = if (tab == NavTab.INSTANCES) View.VISIBLE else View.GONE
        binding.layoutTabVault.visibility = if (tab == NavTab.VAULT) View.VISIBLE else View.GONE
        binding.layoutTabConfig.visibility = if (tab == NavTab.CONFIG) View.VISIBLE else View.GONE

        val pairs = listOf(
            NavTab.LIVE to binding.navLive,
            NavTab.INSTANCES to binding.navInstances,
            NavTab.VAULT to binding.navVault,
            NavTab.CONFIG to binding.navConfig
        )
        for ((t, tv) in pairs) {
            if (t == tab) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(Color.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#94A3B8"))
            }
        }

        if (tab == NavTab.LIVE) {
            reattachActiveUiSurfaces()
        } else {
            detachFocusSurface()
            liveAdapter.detachAllSurfaces()
        }

        if (tab == NavTab.CONFIG) loadConfigIntoUi()
        if (tab == NavTab.INSTANCES) updateInstancesSummaryHeader()
        if (tab == NavTab.VAULT) updateVaultSummaryHeader()
    }

    private fun showStartAccountsDialog() {
        val currentList = repository.loadInstances()
        if (currentList.isEmpty()) return
        val g = repository.loadGlobalSettings()

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, 4)
        }

        val info = TextView(this).apply {
            text = "Instances open one at a time (${g.staggerDelaySec}s spacing)."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
        }
        container.addView(info)

        val checks = ArrayList<Pair<InstanceConfig, CheckBox>>()
        val scroll = ScrollView(this)
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (inst in currentList) {
            val user = if (inst.robloxUsername.isNotBlank()) " (@${inst.robloxUsername})" else ""
            val game = inst.gameName.ifBlank { RobloxLinkParser.parse(inst.placeIdOrLink).displaySummary }
            val state = if (inst.isRunning) " • Running" else ""
            val cb = CheckBox(this).apply {
                text = "${inst.accountLabel}$user — $game$state"
                textSize = 12f
                isChecked = true
            }
            checks.add(inst to cb)
            listBox.addView(cb)
        }
        scroll.addView(listBox)
        container.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (200 * density).toInt()
            ).apply { topMargin = (6 * density).toInt() }
        )

        val quickRow = TextView(this).apply {
            val rj = if (g.globalAutoRejoin) "On" else "Off"
            val tap = if (g.globalAutoTap) "On (${g.globalTapIntervalSec}s)" else "Off"
            text = "Auto-Rejoin: $rj  |  Auto-Clicker: $tap"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        container.addView(quickRow)

        AlertDialog.Builder(this)
            .setTitle("Start Accounts")
            .setView(container)
            .setPositiveButton("Start Selected") { _, _ ->
                val chosenIds = ArrayList(checks.filter { it.second.isChecked }.map { it.first.id })
                if (chosenIds.isEmpty()) {
                    Toast.makeText(this, "Select at least 1 instance", Toast.LENGTH_SHORT).show()
                } else {
                    InstanceMonitorService.sendStartSelected(this, chosenIds)
                    Toast.makeText(this, "Launching ${chosenIds.size} instance(s)...", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Edit Rules") { _, _ ->
                switchNavTab(NavTab.CONFIG)
                switchConfigSubTab(CfgTab.AUTOMATION)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showExitDialog() {
        AlertDialog.Builder(this)
            .setTitle("Exit Kenshi")
            .setMessage("Stop running Roblox instances or keep them running in background?")
            .setPositiveButton("Stop All & Exit") { _, _ -> executeFullExit(stopInstances = true) }
            .setNeutralButton("Exit UI Only") { _, _ -> executeFullExit(stopInstances = false) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeFullExit(stopInstances: Boolean) {
        mainHandler.removeCallbacksAndMessages(null)
        detachFocusSurface()
        liveAdapter.detachAllSurfaces()
        bgExecutor.shutdownNow()
        Toast.makeText(this, "Shutting down...", Toast.LENGTH_SHORT).show()
        FullShutdownHelper.shutdownAndExit(this, stopInstances)
    }

    // ==================== Page 1: Live Views ====================

    private fun setupViewModeTabs() {
        binding.tabGrid.setOnClickListener { switchViewMode(LiveViewMode.GRID) }
        binding.tabWall.setOnClickListener { switchViewMode(LiveViewMode.WALL) }
        binding.tabList.setOnClickListener { switchViewMode(LiveViewMode.LIST) }
        binding.tabFocus.setOnClickListener { switchViewMode(LiveViewMode.FOCUS) }

        binding.btnEcoDraw.setOnClickListener {
            val next = !SessionRuntimeState.ecoPreviewPaused
            SessionRuntimeState.ecoPreviewPaused = next
            updateEcoDrawButton()
            refreshLiveUi()
        }
        updateEcoDrawButton()

        binding.btnQuickAdd.setOnClickListener { showAddInstancesStepperDialog() }
        binding.btnEmptyAddInstances.setOnClickListener { showAddInstancesStepperDialog() }
        binding.btnEmptyOpenVault.setOnClickListener { switchNavTab(NavTab.VAULT) }
    }

    private fun updateEcoDrawButton() {
        val active = SessionRuntimeState.ecoPreviewPaused
        binding.btnEcoDraw.text = if (active) "Eco Draw: ON" else "Eco Draw: OFF"
        binding.btnEcoDraw.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (active) "#0F766E" else "#1E293B")
        )
        binding.btnEcoDraw.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#CBD5E1"))
        val settings = repository.loadGlobalSettings()
        liveAdapter.setIdleDrawPaused(SessionRuntimeState.isIdleDrawPaused(settings.idleDrawStop3Min))
    }

    private fun switchViewMode(mode: LiveViewMode) {
        SessionRuntimeState.markUiInteraction()
        currentViewMode = mode
        updateViewModeTabStyles()

        if (mode == LiveViewMode.FOCUS) {
            liveAdapter.detachAllSurfaces()
            binding.rvLiveInstances.visibility = View.GONE
            binding.layoutFocusContainer.visibility = if (instances.isEmpty()) View.GONE else View.VISIBLE
            val targetId = focusedInstanceId?.takeIf { id -> instances.any { it.id == id } }
                ?: instances.firstOrNull { it.isRunning }?.id
                ?: instances.firstOrNull()?.id
            focusInstanceImmediate(targetId)
            updateFocusResponsiveLayout()
            refreshFocusPane()
            updateFocusSurfaceAttachment()
        } else {
            detachFocusSurface()
            SessionRuntimeState.activeFocusedInstanceId = null
            binding.layoutFocusContainer.visibility = View.GONE
            binding.rvLiveInstances.visibility = View.VISIBLE
            applyLayoutManager()
            liveAdapter.updateData(instances, mode)
        }
        refreshEmptyState()
    }

    private fun focusInstanceImmediate(instanceId: String?) {
        val changed = focusedInstanceId != instanceId
        focusedInstanceId = instanceId
        SessionRuntimeState.activeFocusedInstanceId = instanceId
        if (changed && instanceId != null) {
            detachFocusSurface()
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_INSTANT_FOCUS, instanceId)
        }
    }

    private fun updateViewModeTabStyles() {
        val pairs = listOf(
            LiveViewMode.GRID to binding.tabGrid,
            LiveViewMode.WALL to binding.tabWall,
            LiveViewMode.LIST to binding.tabList,
            LiveViewMode.FOCUS to binding.tabFocus
        )
        for ((m, tv) in pairs) {
            if (m == currentViewMode) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(Color.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    private fun applyLayoutManager() {
        val widthDp = resources.configuration.screenWidthDp
        val isWide = widthDp >= 600 || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val span = when (currentViewMode) {
            LiveViewMode.GRID -> if (isWide) 3 else 2
            LiveViewMode.WALL -> if (widthDp >= 780) 5 else if (isWide) 4 else 3
            LiveViewMode.LIST, LiveViewMode.FOCUS -> 1
        }
        binding.rvLiveInstances.layoutManager = if (span == 1) {
            LinearLayoutManager(this)
        } else {
            GridLayoutManager(this, span)
        }
    }

    private fun updateFocusResponsiveLayout() {
        val isWide = resources.configuration.screenWidthDp >= 560 ||
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val split = binding.layoutFocusSplit
        val left = binding.focusLeftPane
        val right = binding.focusRightScroll

        if (isWide) {
            split.orientation = LinearLayout.HORIZONTAL
            left.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.35f).apply {
                marginEnd = (8 * resources.displayMetrics.density).toInt()
            }
            right.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        } else {
            split.orientation = LinearLayout.VERTICAL
            val leftH = (230 * resources.displayMetrics.density).toInt()
            left.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, leftH).apply {
                bottomMargin = (6 * resources.displayMetrics.density).toInt()
            }
            right.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        binding.frameFocusStageBounds.post {
            val w = binding.frameFocusStageBounds.width
            val h = binding.frameFocusStageBounds.height
            if (w > 0 && h > 0) {
                binding.frameFocusAspect.setFitBounds(w, h)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFocusPaneActions() {
        binding.tvFocusSurface.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                focusSurface = Surface(surface)
                updateFocusSurfaceAttachment()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                detachFocusSurface()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                focusedInstanceId?.let { DisplaySurfaceBridge.recordUiFrame(it) }
            }
        }

        binding.tvFocusSurface.setOnTouchListener(object : View.OnTouchListener {
            private var downTime = 0L
            private var lastMove = 0L

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val id = focusedInstanceId ?: return false
                val rt = SessionRuntimeState.runtimeById[id] ?: return false
                if (rt.displayId <= 0 || v.width <= 0 || v.height <= 0) return false
                SessionRuntimeState.markUserTouched(id)
                val rx = (event.x / v.width.toFloat()).coerceIn(0.005f, 0.995f)
                val ry = (event.y / v.height.toFloat()).coerceIn(0.005f, 0.995f)
                val tx = (rx * rt.frameWidth.coerceAtLeast(1)).coerceAtLeast(1f)
                val ty = (ry * rt.frameHeight.coerceAtLeast(1)).coerceAtLeast(1f)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        downTime = SystemClock.uptimeMillis()
                        DisplaySurfaceBridge.injectTouch(rt.displayId, "down", tx, ty, downTime)
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastMove >= 22L) {
                            lastMove = now
                            DisplaySurfaceBridge.injectTouch(rt.displayId, "move", tx, ty, downTime)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        DisplaySurfaceBridge.injectTouch(rt.displayId, "up", tx, ty, downTime)
                        return true
                    }
                }
                return false
            }
        })

        binding.btnFocusKeyboard.setOnClickListener {
            val showKb = binding.layoutFocusKeyboardBar.visibility != View.VISIBLE
            binding.layoutFocusKeyboardBar.visibility = if (showKb) View.VISIBLE else View.GONE
            if (showKb) {
                binding.etFocusKeyInput.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(binding.etFocusKeyInput, InputMethodManager.SHOW_IMPLICIT)
            } else {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(binding.etFocusKeyInput.windowToken, 0)
            }
            binding.frameFocusStageBounds.post {
                val w = binding.frameFocusStageBounds.width
                val h = binding.frameFocusStageBounds.height
                if (w > 0 && h > 0) binding.frameFocusAspect.setFitBounds(w, h)
            }
        }

        fun sendInlineKeyboard(withEnter: Boolean) {
            val id = focusedInstanceId ?: return
            val dispId = SessionRuntimeState.runtimeById[id]?.displayId ?: 0
            if (dispId <= 0) return
            val txt = binding.etFocusKeyInput.text.toString()
            if (txt.isNotEmpty()) {
                DisplaySurfaceBridge.sendTextOrKey(dispId, text = txt)
                binding.etFocusKeyInput.setText("")
            }
            if (withEnter) {
                DisplaySurfaceBridge.sendTextOrKey(dispId, keyCode = KeyEvent.KEYCODE_ENTER)
            }
        }

        binding.btnFocusKeySend.setOnClickListener { sendInlineKeyboard(withEnter = false) }
        binding.btnFocusKeyEnter.setOnClickListener { sendInlineKeyboard(withEnter = true) }
        binding.btnFocusKeyBksp.setOnClickListener {
            val id = focusedInstanceId ?: return@setOnClickListener
            val dispId = SessionRuntimeState.runtimeById[id]?.displayId ?: 0
            if (dispId > 0) DisplaySurfaceBridge.sendTextOrKey(dispId, keyCode = KeyEvent.KEYCODE_DEL)
        }
        binding.etFocusKeyInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendInlineKeyboard(withEnter = true)
                true
            } else false
        }

        binding.btnFocusFullscreen.setOnClickListener {
            val id = focusedInstanceId ?: return@setOnClickListener
            detachFocusSurface()
            FullscreenSessionDialog(
                context = this,
                repository = repository,
                initialInstanceId = id,
                onSwitchInstanceFocus = { nextId -> focusInstanceImmediate(nextId) },
                onClosedRebindUi = {
                    reattachActiveUiSurfaces()
                    refreshLiveUi()
                }
            ).show()
        }

        binding.btnFocusRotate.setOnClickListener {
            val id = focusedInstanceId ?: return@setOnClickListener
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_ROTATE_ONE, id)
        }

        binding.btnFocusOpenNative.setOnClickListener {
            val id = focusedInstanceId ?: return@setOnClickListener
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_JUMP_MAIN, id)
        }

        binding.btnFocusStartStop.setOnClickListener {
            val inst = getFocusedInstance() ?: return@setOnClickListener
            toggleInstanceStartStop(inst, confirmStop = true)
        }

        binding.btnFocusRejoin.setOnClickListener {
            val inst = getFocusedInstance() ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Rejoin ${inst.accountLabel}?")
                .setMessage("Restart this instance and rejoin its server?")
                .setPositiveButton("Rejoin") { _, _ ->
                    InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_REJOIN_ONE, inst.id)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnFocusConfigure.setOnClickListener {
            val inst = getFocusedInstance() ?: return@setOnClickListener
            showConfigureDialog(inst)
        }

        binding.rowFocusAutoRejoin.setOnClickListener {
            val inst = getFocusedInstance() ?: return@setOnClickListener
            showPerInstanceRejoinDialog(inst)
        }

        binding.rowFocusGame.setOnClickListener {
            val inst = getFocusedInstance() ?: return@setOnClickListener
            showSetGameDialog(targetInstanceIds = listOf(inst.id), title = "Game for ${inst.accountLabel}")
        }

        binding.rowFocusProfile.setOnClickListener {
            val inst = getFocusedInstance() ?: return@setOnClickListener
            showConfigureDialog(inst)
        }

        binding.swFocusAutoTap.setOnCheckedChangeListener { _, isChecked ->
            if (updatingFocusSwitch) return@setOnCheckedChangeListener
            val inst = getFocusedInstance() ?: return@setOnCheckedChangeListener
            repository.updateInstance(inst.id) { cur -> cur.copy(autoTapEnabled = isChecked) }
            if (isChecked) {
                Toast.makeText(this, "Drag the blue target circle on the preview", Toast.LENGTH_SHORT).show()
            }
            refreshLiveUi()
        }

        binding.btnFocusTapInterval.setOnClickListener {
            val id = focusedInstanceId ?: return@setOnClickListener
            AutoTapIntervalDialog.show(this, repository, id) { refreshLiveUi() }
        }

        binding.btnFocusTestTap.setOnClickListener {
            val id = focusedInstanceId ?: return@setOnClickListener
            binding.tapFocusOverlay.triggerTapPulse()
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_TEST_TAP_ONE, id)
        }

        binding.tapFocusOverlay.onTargetMoved = { pt ->
            val id = focusedInstanceId
            if (id != null) {
                val rtPlace = SessionRuntimeState.runtimeById[id]?.currentPlaceId.orEmpty()
                repository.updateInstance(id) { cur ->
                    cur.copy(tapPoints = listOf(pt), tapRecordedPlaceId = rtPlace.ifBlank { cur.tapRecordedPlaceId })
                }
                Toast.makeText(
                    this,
                    "Tap target saved (${(pt.xRatio * 100).toInt()}%, ${(pt.yRatio * 100).toInt()}%)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun getFocusedInstance(): InstanceConfig? {
        val id = focusedInstanceId ?: return instances.firstOrNull()
        return instances.find { it.id == id } ?: instances.firstOrNull()
    }

    private fun detachFocusSurface() {
        focusAttachedInstanceId?.let { DisplaySurfaceBridge.detachSurface(it) }
        focusAttachedInstanceId = null
        runCatching { focusSurface?.release() }
        focusSurface = null
    }

    private fun updateFocusSurfaceAttachment() {
        if (gatewayVisible || currentNavTab != NavTab.LIVE || currentViewMode != LiveViewMode.FOCUS) {
            focusAttachedInstanceId?.let {
                DisplaySurfaceBridge.detachSurface(it)
                focusAttachedInstanceId = null
            }
            return
        }
        val inst = getFocusedInstance() ?: return
        val rt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)
        val settings = repository.loadGlobalSettings()
        val idlePaused = SessionRuntimeState.isIdleDrawPaused(settings.idleDrawStop3Min)

        val shouldDraw = inst.isRunning && rt.displayId > 0 && !idlePaused
        if (!shouldDraw) {
            focusAttachedInstanceId?.let {
                DisplaySurfaceBridge.detachSurface(it)
                focusAttachedInstanceId = null
            }
            binding.tvFocusSurface.visibility = View.INVISIBLE
            binding.tvFocusFallback.visibility = View.VISIBLE
            binding.tvFocusFallback.text = when {
                !inst.isRunning -> "Stopped"
                idlePaused -> "Preview Paused (Eco / Idle)"
                else -> rt.statusNote
            }
            return
        }

        binding.tvFocusSurface.visibility = View.VISIBLE
        binding.tvFocusFallback.visibility = View.GONE
        if (focusSurface == null || focusSurface?.isValid == false) {
            val st = binding.tvFocusSurface.surfaceTexture
            if (st != null) {
                focusSurface = Surface(st)
            }
        }
        val s = focusSurface
        if (s != null && s.isValid && focusAttachedInstanceId != inst.id) {
            focusAttachedInstanceId?.let { DisplaySurfaceBridge.detachSurface(it) }
            focusAttachedInstanceId = inst.id
            DisplaySurfaceBridge.attachSurface(inst.id, s)
        }
    }

    private fun reattachActiveUiSurfaces() {
        if (currentNavTab != NavTab.LIVE) return
        if (currentViewMode == LiveViewMode.FOCUS) {
            updateFocusSurfaceAttachment()
        } else {
            liveAdapter.reattachVisibleSurfaces()
        }
    }

    private fun refreshFocusPane() {
        if (currentViewMode != LiveViewMode.FOCUS || instances.isEmpty()) {
            binding.layoutFocusContainer.visibility = View.GONE
            return
        }
        binding.layoutFocusContainer.visibility = View.VISIBLE
        val inst = getFocusedInstance() ?: return
        focusedInstanceId = inst.id
        SessionRuntimeState.activeFocusedInstanceId = inst.id

        val rt = SessionRuntimeState.runtimeById[inst.id] ?: InstanceRuntime(inst.id)
        binding.frameFocusAspect.setAspectRatio(rt.frameWidth.coerceAtLeast(320), rt.frameHeight.coerceAtLeast(180))

        val isPortrait = rt.frameHeight > rt.frameWidth
        binding.btnFocusRotate.text = if (isPortrait) "Rotate (9:16)" else "Rotate (16:9)"

        val effectiveState = if (!inst.isRunning) InstanceState.STOPPED else rt.state
        binding.tvFocusTitle.text = inst.accountLabel
        binding.tvFocusState.text = effectiveState.label
        binding.tvFocusState.setTextColor(stateColor(effectiveState))

        val user = inst.robloxUsername.ifBlank { rt.detectedUsername }
        val userStr = if (user.isNotBlank()) "@$user" else "User ${inst.userId}"
        val gameStr = inst.gameName.ifBlank { RobloxLinkParser.parse(inst.placeIdOrLink).displaySummary }
        binding.tvFocusUserAndGame.text = "$userStr • $gameStr"
        binding.tvFocusGameVal.text = gameStr

        val upMin = if (inst.isRunning && inst.startedAtEpochMs > 0L) {
            ((System.currentTimeMillis() - inst.startedAtEpochMs) / 60_000L).coerceAtLeast(0L)
        } else 0L
        binding.tvFocusMetrics.text = String.format(
            Locale.US,
            "RAM %.2f GB • CPU %d%% • FPS %d • Up %dm • Rejoins %d",
            rt.ramUsedMb / 1024f,
            rt.cpuPercent,
            rt.fps,
            upMin,
            inst.rejoinCount
        )

        binding.btnFocusStartStop.text = if (inst.isRunning) "Stop" else "Start"
        binding.btnFocusStartStop.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (inst.isRunning) "#991B1B" else "#0891B2")
        )

        val rjMode = when {
            !inst.autoRejoin -> "Off"
            inst.scheduledRejoinMinutes > 0 -> "On • Timer ${inst.scheduledRejoinMinutes}m"
            inst.rejoinLastPlace -> "On • Last Place"
            else -> "On • To Start"
        }
        binding.tvFocusRejoinVal.text = rjMode
        binding.tvFocusProfileVal.text = "${inst.performanceProfile.label} (${inst.cpuCapPercent}%)"

        updatingFocusSwitch = true
        binding.swFocusAutoTap.isChecked = inst.autoTapEnabled
        updatingFocusSwitch = false
        binding.rowFocusTapControls.visibility = if (inst.autoTapEnabled) View.VISIBLE else View.GONE
        binding.btnFocusTapInterval.text = "Every ${inst.tapIntervalSec}s"

        if (inst.autoTapEnabled) {
            binding.tapFocusOverlay.visibility = View.VISIBLE
            binding.tapFocusOverlay.isTapActive = inst.isRunning
            binding.tapFocusOverlay.setTarget(inst.tapPoints.firstOrNull() ?: TapPoint(0.50f, 0.50f))
            if (rt.lastAutoTapAtMs > lastFocusPulseMs) {
                lastFocusPulseMs = rt.lastAutoTapAtMs
                binding.tapFocusOverlay.triggerTapPulse()
            }
        } else {
            binding.tapFocusOverlay.visibility = View.GONE
        }

        binding.rowFocusChips.removeAllViews()
        val density = resources.displayMetrics.density
        for (item in instances) {
            val itemRt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)
            val chipLabel = if (item.isRunning) "${item.accountLabel} (${itemRt.fps}f)" else item.accountLabel
            val chip = TextView(this).apply {
                text = chipLabel
                textSize = 11f
                setSingleLine(true)
                setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * density).toInt() }
                if (item.id == inst.id) {
                    setBackgroundResource(R.drawable.bg_pill_active)
                    setTextColor(Color.WHITE)
                } else {
                    setBackgroundResource(R.drawable.bg_pill_segmented)
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                setOnClickListener {
                    focusInstanceImmediate(item.id)
                    refreshFocusPane()
                    updateFocusSurfaceAttachment()
                }
            }
            binding.rowFocusChips.addView(chip)
        }

        updateFocusSurfaceAttachment()
    }

    // ==================== Page 2: Instances (1-APK Multi-Provisioning + Bulk) ====================

    private fun setupInstancesTabActions() {
        binding.btnLibAddMultiple.setOnClickListener { showAddInstancesStepperDialog() }
        binding.btnLibSetGame.setOnClickListener {
            val allIds = repository.loadInstances().map { it.id }
            if (allIds.isEmpty()) {
                Toast.makeText(this, "Add instances first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showSetGameDialog(allIds, "Set Game for All Instances (${allIds.size})")
        }
        binding.btnLibAutoAssign.setOnClickListener { autoAssignVaultAccountsToInstances() }
        binding.btnLibRemove.setOnClickListener { showBulkRemoveInstancesDialog() }
    }

    private fun scanInstalledAppsBackground() {
        bgExecutor.execute {
            val scanned = PackageScanner.scanInstalledApps(this, onlyThirdParty = true)
            runOnUiThread {
                detectedApps = scanned
            }
        }
    }

    private fun showAddInstancesStepperDialog() {
        val pkgs = detectedApps.ifEmpty { PackageScanner.scanInstalledApps(this, onlyThirdParty = true) }
        val robloxCandidates = pkgs.filter { it.isLikelyRoblox }.ifEmpty { pkgs }
        if (robloxCandidates.isEmpty()) {
            Toast.makeText(this, "No Roblox APK found installed on device", Toast.LENGTH_LONG).show()
            return
        }

        val g = repository.loadGlobalSettings()
        val snap = SystemTelemetry.readSystemSnapshot()
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val recCount = VirtualUserManager.estimateRecommendedInstances(snap.ramTotalGb, cores, g.globalProfile)

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, 4)
        }

        var selectedPkg = robloxCandidates.first()
        val tvBasePkg = TextView(this).apply {
            text = "Base APK: ${selectedPkg.appLabel} (${selectedPkg.packageName})  [Tap to switch]"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            setOnClickListener {
                val labels = robloxCandidates.map { "${it.appLabel} (${it.packageName})" }.toTypedArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Choose Base Roblox APK")
                    .setItems(labels) { _, which ->
                        selectedPkg = robloxCandidates[which]
                        text = "Base APK: ${selectedPkg.appLabel} (${selectedPkg.packageName})  [Tap to switch]"
                    }
                    .show()
            }
        }
        container.addView(tvBasePkg)

        val etCount = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER
            setText("1")
            textSize = 15f
        }

        val stepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * density).toInt() }
        }
        val btnMinus = Button(this).apply {
            text = "-"
            textSize = 16f
            setOnClickListener {
                val cur = etCount.text.toString().toIntOrNull() ?: 1
                etCount.setText((cur - 1).coerceIn(1, 20).toString())
            }
        }
        val btnPlus = Button(this).apply {
            text = "+"
            textSize = 16f
            setOnClickListener {
                val cur = etCount.text.toString().toIntOrNull() ?: 1
                etCount.setText((cur + 1).coerceIn(1, 20).toString())
            }
        }
        stepRow.addView(btnMinus, LinearLayout.LayoutParams((48 * density).toInt(), (42 * density).toInt()))
        stepRow.addView(etCount, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        stepRow.addView(btnPlus, LinearLayout.LayoutParams((48 * density).toInt(), (42 * density).toInt()))
        container.addView(stepRow)

        val tvHint = TextView(this).apply {
            text = "Current: ${instances.size} instance(s). This device runs about $recCount at once in ${g.globalProfile.label}."
            setTextColor(Color.parseColor("#F59E0B"))
            textSize = 11.5f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        container.addView(tvHint)

        AlertDialog.Builder(this)
            .setTitle("Add Instances (1 Roblox APK)")
            .setView(container)
            .setPositiveButton("Create") { _, _ ->
                val count = (etCount.text.toString().toIntOrNull() ?: 1).coerceIn(1, 20)
                provisionVirtualSlotsInBackground(selectedPkg.packageName, count)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun provisionVirtualSlotsInBackground(basePkg: String, count: Int) {
        val tvProgress = TextView(this).apply {
            text = "Preparing 0/$count instances from $basePkg..."
            setPadding(48, 36, 48, 36)
            textSize = 13f
        }
        val progDialog = AlertDialog.Builder(this)
            .setTitle("Creating Instances")
            .setView(tvProgress)
            .setCancelable(false)
            .show()

        bgExecutor.execute {
            val current = repository.loadInstances().toMutableList()
            val existingUsersForPkg = current.filter { it.packageName == basePkg }.map { it.userId }.toSet()
            val provisioned = VirtualUserManager.provisionMultipleSlots(
                context = this,
                basePackageName = basePkg,
                count = count,
                existingUsedUserIds = existingUsersForPkg
            ) { done, total, msg ->
                runOnUiThread {
                    tvProgress.text = "$msg ($done/$total)"
                }
            }

            val s = repository.loadGlobalSettings()
            var startIndex = current.size
            for (uid in provisioned) {
                startIndex += 1
                current.add(
                    InstanceConfig(
                        id = "inst_${UUID.randomUUID().toString().take(8)}",
                        accountLabel = "Instance $startIndex",
                        packageName = basePkg,
                        userId = uid,
                        placeIdOrLink = s.defaultTargetLink,
                        gameName = s.defaultGameName,
                        autoRejoin = s.globalAutoRejoin,
                        scheduledRejoinMinutes = s.globalScheduledRejoinMin,
                        stallWatchMinutes = s.globalStallWatchMin,
                        rejoinLastPlace = s.globalRejoinLastPlace,
                        autoTapEnabled = s.globalAutoTap,
                        tapIntervalSec = s.globalTapIntervalSec,
                        tapOnlyInGame = s.globalTapOnlyInGame,
                        cpuCapPercent = s.globalCpuCapPercent,
                        ramLimitMb = s.globalRamLimitMb,
                        performanceProfile = s.globalProfile
                    )
                )
            }
            repository.saveInstances(current)

            runOnUiThread {
                progDialog.dismiss()
                refreshLiveUi()
                Toast.makeText(
                    this,
                    "Created ${provisioned.size}/$count instance(s)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showSetGameDialog(targetInstanceIds: List<String>, title: String) {
        val firstInst = repository.loadInstances().find { it.id == targetInstanceIds.firstOrNull() }
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, 4)
        }

        val etLink = EditText(this).apply {
            hint = "https://www.roblox.com/share?code=... or Place ID"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(firstInst?.placeIdOrLink.orEmpty())
        }
        val etGameLabel = EditText(this).apply {
            hint = "Optional custom label (auto-resolved if blank)"
            setText(firstInst?.gameName.orEmpty())
        }
        val tvPreview = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#38BDF8"))
            text = "Detected: ${RobloxLinkParser.parse(etLink.text.toString()).displaySummary}"
        }
        etLink.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                tvPreview.text = "Detected: ${RobloxLinkParser.parse(s?.toString()).displaySummary}"
            }
        })

        container.addView(etLink)
        container.addView(tvPreview)
        container.addView(etGameLabel)

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("Apply") { _, _ ->
                val rawLink = etLink.text.toString().trim()
                val customLabel = etGameLabel.text.toString().trim()
                val fallbackName = customLabel.ifBlank { RobloxLinkParser.parse(rawLink).displaySummary }

                val current = repository.loadInstances().map { cur ->
                    if (cur.id in targetInstanceIds) {
                        cur.copy(placeIdOrLink = rawLink, gameName = fallbackName)
                    } else cur
                }
                repository.saveInstances(current)
                refreshLiveUi()

                if (customLabel.isBlank() && rawLink.isNotBlank()) {
                    bgExecutor.execute {
                        val resolvedTitle = RobloxApiHelper.resolveGameTitle(rawLink)
                        val updated2 = repository.loadInstances().map { cur ->
                            if (cur.id in targetInstanceIds && cur.placeIdOrLink == rawLink) {
                                cur.copy(gameName = resolvedTitle)
                            } else cur
                        }
                        repository.saveInstances(updated2)
                        runOnUiThread { refreshLiveUi() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun autoAssignVaultAccountsToInstances() {
        val currentInstances = repository.loadInstances()
        val currentAccounts = accountRepository.loadAccounts()
        if (currentInstances.isEmpty() || currentAccounts.isEmpty()) {
            Toast.makeText(this, "Need both Instances and Vault Accounts", Toast.LENGTH_SHORT).show()
            return
        }

        val usedAccountIds = currentInstances.mapNotNull { it.assignedAccountId.ifBlank { null } }.toMutableSet()
        val availableAccounts = currentAccounts.filter { it.id !in usedAccountIds }.toMutableList()
        var assignedCount = 0

        val updated = currentInstances.map { inst ->
            if (inst.assignedAccountId.isNotBlank() || availableAccounts.isEmpty()) {
                inst
            } else {
                val acc = availableAccounts.removeAt(0)
                assignedCount += 1
                inst.copy(
                    assignedAccountId = acc.id,
                    robloxUsername = acc.username.ifBlank { inst.robloxUsername },
                    placeIdOrLink = acc.customGameLink.ifBlank { inst.placeIdOrLink },
                    gameName = acc.customGameName.ifBlank { inst.gameName }
                )
            }
        }
        repository.saveInstances(updated)
        refreshLiveUi()
        Toast.makeText(
            this,
            if (assignedCount > 0) "Auto-assigned $assignedCount account(s) (cookies inject on start)" else "All instances already have accounts",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showBulkRemoveInstancesDialog() {
        val current = repository.loadInstances()
        if (current.isEmpty()) return
        val labels = current.map {
            val u = if (it.robloxUsername.isNotBlank()) " • @${it.robloxUsername}" else ""
            "${it.accountLabel}$u"
        }.toTypedArray()
        val checked = BooleanArray(current.size)

        AlertDialog.Builder(this)
            .setTitle("Remove Instances")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Remove Selected") { _, _ ->
                val toRemove = current.filterIndexed { idx, _ -> checked[idx] }
                if (toRemove.isEmpty()) return@setPositiveButton
                for (inst in toRemove) {
                    if (inst.isRunning) {
                        InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ONE, inst.id)
                    }
                    DisplaySurfaceBridge.detachSurface(inst.id)
                    SessionRuntimeState.runtimeById.remove(inst.id)
                    if (inst.userId >= 10) {
                        bgExecutor.execute { VirtualUserManager.removeVirtualSlot(inst.userId) }
                    }
                }
                val removeIds = toRemove.map { it.id }.toSet()
                repository.saveInstances(current.filterNot { it.id in removeIds })
                refreshLiveUi()
                Toast.makeText(this, "Removed ${toRemove.size} instance(s)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showInstanceOptionsSheet(inst: InstanceConfig) {
        val items = arrayOf(
            "Assign Account...",
            "Set Game...",
            "Auto-Rejoin Rules...",
            "Full Config / Profile / Cookie...",
            "Remove Instance"
        )
        AlertDialog.Builder(this)
            .setTitle(inst.accountLabel)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showPickAccountForInstanceDialog(inst)
                    1 -> showSetGameDialog(listOf(inst.id), "Game for ${inst.accountLabel}")
                    2 -> showPerInstanceRejoinDialog(inst)
                    3 -> showConfigureDialog(inst)
                    4 -> {
                        if (inst.isRunning) InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ONE, inst.id)
                        DisplaySurfaceBridge.detachSurface(inst.id)
                        SessionRuntimeState.runtimeById.remove(inst.id)
                        repository.saveInstances(repository.loadInstances().filterNot { it.id == inst.id })
                        if (inst.userId >= 10) {
                            bgExecutor.execute { VirtualUserManager.removeVirtualSlot(inst.userId) }
                        }
                        refreshLiveUi()
                    }
                }
            }
            .show()
    }

    private fun showPickAccountForInstanceDialog(inst: InstanceConfig) {
        val accs = accountRepository.loadAccounts()
        if (accs.isEmpty()) {
            Toast.makeText(this, "Vault is empty — add accounts first", Toast.LENGTH_SHORT).show()
            switchNavTab(NavTab.VAULT)
            return
        }
        val labels = (listOf("Unassign (Clear link)") + accs.map { "@${it.username} (${it.status})" }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Assign Account to ${inst.accountLabel}")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    repository.updateInstance(inst.id) { cur ->
                        cur.copy(assignedAccountId = "", lastInjectedCookieHash = "")
                    }
                } else {
                    val acc = accs[which - 1]
                    repository.updateInstance(inst.id) { cur ->
                        cur.copy(
                            assignedAccountId = acc.id,
                            robloxUsername = acc.username.ifBlank { cur.robloxUsername },
                            placeIdOrLink = acc.customGameLink.ifBlank { cur.placeIdOrLink },
                            gameName = acc.customGameName.ifBlank { cur.gameName },
                            lastInjectedCookieHash = ""
                        )
                    }
                }
                refreshLiveUi()
            }
            .show()
    }

    private fun updateInstancesSummaryHeader() {
        val g = repository.loadGlobalSettings()
        val snap = SystemTelemetry.readSystemSnapshot()
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val rec = VirtualUserManager.estimateRecommendedInstances(snap.ramTotalGb, cores, g.globalProfile)
        binding.tvLibrarySummary.text = "${instances.size} instance(s) • Device fits ~$rec in ${g.globalProfile.label}"
    }

    // ==================== Page 3: Vault (Browser Login & Bulk Cookies) ====================

    private fun setupVaultTabActions() {
        binding.btnVaultBrowserLogin.setOnClickListener {
            browserLoginLauncher.launch(Intent(this, BrowserLoginActivity::class.java))
        }
        binding.btnVaultPasteCookie.setOnClickListener { showBulkPasteCookiesDialog() }
        binding.btnVaultCheckAll.setOnClickListener { checkAllVaultCookies() }
    }

    private fun showBulkPasteCookiesDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, 4)
        }

        val tvDetected = TextView(this).apply {
            text = "Paste single cookie or bulk list (user:pass:cookie, JSON, CSV, spaces)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#38BDF8"))
        }
        container.addView(tvDetected)

        val etCookies = EditText(this).apply {
            hint = "_|WARNING:-DO-NOT-SHARE-THIS..."
            minLines = 4
            maxLines = 8
            textSize = 11f
        }
        etCookies.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val parsed = AccountRepository.parseBulkCookies(s?.toString().orEmpty())
                tvDetected.text = "Detected ${parsed.size} distinct cookie(s)"
            }
        })

        val btnPasteClipboard = Button(this).apply {
            text = "Paste from Clipboard"
            textSize = 11.5f
            isAllCaps = false
            setOnClickListener {
                val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val clipText = cb.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                if (clipText.isNotBlank()) {
                    etCookies.setText(clipText)
                } else {
                    Toast.makeText(this@MainActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
        }
        container.addView(btnPasteClipboard)
        container.addView(etCookies)

        AlertDialog.Builder(this)
            .setTitle("Add Accounts by Cookie")
            .setView(container)
            .setPositiveButton("Add & Verify") { _, _ ->
                val parsed = AccountRepository.parseBulkCookies(etCookies.text.toString())
                if (parsed.isEmpty()) {
                    Toast.makeText(this, "No valid _|WARNING:... cookies found", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                // Clear clipboard for safety
                val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("", ""))
                verifyAndImportBulkCookies(parsed)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun verifyAndImportBulkCookies(pairs: List<Pair<String?, String>>) {
        val tvStatus = TextView(this).apply {
            text = "Checking 0/${pairs.size} cookies..."
            setPadding(48, 36, 48, 36)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Adding Accounts to Vault")
            .setView(tvStatus)
            .setCancelable(false)
            .show()

        bgExecutor.execute {
            var validCnt = 0
            var savedFallback = 0
            var invalidCnt = 0
            for ((idx, pair) in pairs.withIndex()) {
                val (hintUser, ck) = pair
                runOnUiThread { tvStatus.text = "Checking ${idx + 1}/${pairs.size}..." }
                val auth = RobloxApiHelper.verifyCookie(ck)
                if (auth.valid) {
                    validCnt += 1
                    accountRepository.upsertAccount(
                        SavedAccount(
                            id = AccountRepository.newId(),
                            robloxUserId = auth.userId,
                            username = auth.username,
                            displayName = auth.displayName,
                            cookie = ck,
                            status = "Valid",
                            lastCheckedMs = System.currentTimeMillis()
                        )
                    )
                } else if (!auth.invalidCookie) {
                    savedFallback += 1
                    accountRepository.upsertAccount(
                        SavedAccount(
                            id = AccountRepository.newId(),
                            username = hintUser.orEmpty(),
                            cookie = ck,
                            status = "Saved",
                            lastCheckedMs = System.currentTimeMillis()
                        )
                    )
                } else {
                    invalidCnt += 1
                }
            }
            runOnUiThread {
                dlg.dismiss()
                reloadAccountsAndRefresh()
                Toast.makeText(
                    this,
                    "Added $validCnt valid, $savedFallback unverified, $invalidCnt expired",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun checkAllVaultCookies() {
        val list = accountRepository.loadAccounts()
        if (list.isEmpty()) return
        Toast.makeText(this, "Checking ${list.size} account(s)...", Toast.LENGTH_SHORT).show()
        bgExecutor.execute {
            val updated = list.map { acc ->
                val res = RobloxApiHelper.verifyCookie(acc.cookie)
                when {
                    res.valid -> acc.copy(
                        robloxUserId = res.userId,
                        username = res.username,
                        displayName = res.displayName,
                        status = "Valid",
                        lastCheckedMs = System.currentTimeMillis()
                    )
                    res.invalidCookie -> acc.copy(
                        status = "Signed out",
                        lastCheckedMs = System.currentTimeMillis()
                    )
                    else -> acc
                }
            }
            accountRepository.saveAccounts(updated)
            runOnUiThread {
                reloadAccountsAndRefresh()
                Toast.makeText(this, "Account check finished", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showAccountOptionsSheet(acc: SavedAccount) {
        val opts = arrayOf("Set Custom Game...", "Assign to Instance...", "Check Cookie", "Remove")
        AlertDialog.Builder(this)
            .setTitle("@${acc.username.ifBlank { "Account" }}")
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> {
                        val et = EditText(this).apply {
                            hint = "Server link or Place ID (blank = Global Default)"
                            setText(acc.customGameLink)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Game for @${acc.username}")
                            .setView(et)
                            .setPositiveButton("Save") { _, _ ->
                                val link = et.text.toString().trim()
                                val name = RobloxLinkParser.parse(link).displaySummary
                                accountRepository.upsertAccount(acc.copy(customGameLink = link, customGameName = name))
                                val linkedInst = instances.find { it.assignedAccountId == acc.id }
                                if (linkedInst != null) {
                                    repository.updateInstance(linkedInst.id) { cur ->
                                        cur.copy(placeIdOrLink = link, gameName = name)
                                    }
                                }
                                reloadAccountsAndRefresh()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    1 -> {
                        if (instances.isEmpty()) return@setItems
                        val labels = instances.map { it.accountLabel }.toTypedArray()
                        AlertDialog.Builder(this)
                            .setTitle("Assign @${acc.username} to Instance")
                            .setItems(labels) { _, idx ->
                                val target = instances[idx]
                                repository.updateInstance(target.id) { cur ->
                                    cur.copy(
                                        assignedAccountId = acc.id,
                                        robloxUsername = acc.username.ifBlank { cur.robloxUsername },
                                        placeIdOrLink = acc.customGameLink.ifBlank { cur.placeIdOrLink },
                                        gameName = acc.customGameName.ifBlank { cur.gameName },
                                        lastInjectedCookieHash = ""
                                    )
                                }
                                reloadAccountsAndRefresh()
                            }
                            .show()
                    }
                    2 -> bgExecutor.execute {
                        val res = RobloxApiHelper.verifyCookie(acc.cookie)
                        val next = if (res.valid) {
                            acc.copy(robloxUserId = res.userId, username = res.username, displayName = res.displayName, status = "Valid", lastCheckedMs = System.currentTimeMillis())
                        } else if (res.invalidCookie) {
                            acc.copy(status = "Signed out", lastCheckedMs = System.currentTimeMillis())
                        } else acc
                        accountRepository.upsertAccount(next)
                        runOnUiThread {
                            reloadAccountsAndRefresh()
                            Toast.makeText(this, if (res.valid) "@${res.username} is Valid" else res.error, Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        accountRepository.removeAccount(acc.id)
                        reloadAccountsAndRefresh()
                    }
                }
            }
            .show()
    }

    private fun reloadAccountsAndRefresh() {
        accounts = accountRepository.loadAccounts()
        updateVaultSummaryHeader()
        refreshLiveUi()
    }

    private fun updateVaultSummaryHeader() {
        val valid = accounts.count { it.status == "Valid" }
        binding.tvVaultSummary.text = "${accounts.size} saved account(s) ($valid verified) • Stored locally"
    }

    // ==================== Page 4: Config ====================

    private fun setupConfigTabActions() {
        binding.tabCfgPerf.setOnClickListener { switchConfigSubTab(CfgTab.PERF) }
        binding.tabCfgBehaviour.setOnClickListener { switchConfigSubTab(CfgTab.BEHAVIOUR) }
        binding.tabCfgAutomation.setOnClickListener { switchConfigSubTab(CfgTab.AUTOMATION) }
        binding.tabCfgSystem.setOnClickListener { switchConfigSubTab(CfgTab.SYSTEM) }
        switchConfigSubTab(CfgTab.PERF)

        fun applyProfileGlobally(profile: PerformanceProfile) {
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(
                cur.copy(
                    globalProfile = profile,
                    globalCpuCapPercent = profile.defaultCpuCapPercent,
                    globalRamLimitMb = profile.defaultRamLimitMb
                )
            )
            val updated = repository.loadInstances().map { inst ->
                inst.copy(
                    performanceProfile = profile,
                    cpuCapPercent = profile.defaultCpuCapPercent,
                    ramLimitMb = profile.defaultRamLimitMb
                )
            }
            repository.saveInstances(updated)
            instances = updated.toMutableList()
            loadConfigIntoUi()
            Toast.makeText(this, "${profile.label} applied to all instances", Toast.LENGTH_SHORT).show()
        }

        binding.cardProfUltra.setOnClickListener { applyProfileGlobally(PerformanceProfile.ULTRA_SAVER) }
        binding.cardProfOptimized.setOnClickListener { applyProfileGlobally(PerformanceProfile.OPTIMIZED) }
        binding.cardProfBalanced.setOnClickListener { applyProfileGlobally(PerformanceProfile.BALANCED) }
        binding.cardProfPerf.setOnClickListener { applyProfileGlobally(PerformanceProfile.PERFORMANCE) }

        binding.btnCfgScanDevice.setOnClickListener {
            loadConfigIntoUi()
            Toast.makeText(this, "Device specs refreshed", Toast.LENGTH_SHORT).show()
        }

        binding.btnCfgCopyLog.setOnClickListener { showCopySessionLogDialog() }

        fun bindBehSwitch(sw: SwitchCompat, updater: (com.kenshi.multimanager.model.GlobalSettings, Boolean) -> com.kenshi.multimanager.model.GlobalSettings) {
            sw.setOnCheckedChangeListener { _, checked ->
                if (loadingConfigSwitches) return@setOnCheckedChangeListener
                val cur = repository.loadGlobalSettings()
                repository.saveGlobalSettings(updater(cur, checked))
            }
        }
        bindBehSwitch(binding.swBehLowerCpu) { s, v -> s.copy(lowerHiddenCpu = v) }
        bindBehSwitch(binding.swBehFocusBoost) { s, v -> s.copy(focusBoostEnabled = v) }
        bindBehSwitch(binding.swBehFrameLimiter) { s, v -> s.copy(frameLimiterBg = v) }
        bindBehSwitch(binding.swBehIdleStop) { s, v -> s.copy(idleDrawStop3Min = v) }
        bindBehSwitch(binding.swBehRamTrim) { s, v -> s.copy(periodicRamTrim5Min = v) }
        bindBehSwitch(binding.swBehMuteAudio) { s, v -> s.copy(muteBackgroundAudio = v) }
        bindBehSwitch(binding.swBehLowGfx) { s, v -> s.copy(forceLowGraphicsXml = v) }

        val staggerBtns = listOf(
            5 to binding.btnStagger5,
            10 to binding.btnStagger10,
            20 to binding.btnStagger20,
            30 to binding.btnStagger30
        )
        for ((sec, btn) in staggerBtns) {
            btn.setOnClickListener {
                val cur = repository.loadGlobalSettings()
                repository.saveGlobalSettings(cur.copy(staggerDelaySec = sec))
                styleChoiceGroup(staggerBtns, sec)
            }
        }

        binding.btnResolveGlobalGame.setOnClickListener {
            val link = binding.etGlobalTargetLink.text.toString().trim()
            val fallbackTitle = RobloxLinkParser.parse(link).displaySummary
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(defaultTargetLink = link, defaultGameName = fallbackTitle))
            val updated = repository.loadInstances().map { it.copy(placeIdOrLink = link, gameName = fallbackTitle) }
            repository.saveInstances(updated)
            binding.tvGlobalGameTitle.text = "Detected: $fallbackTitle"
            refreshLiveUi()
            Toast.makeText(this, "Applied game link to ${updated.size} instances", Toast.LENGTH_SHORT).show()
            if (link.isNotBlank()) {
                bgExecutor.execute {
                    val resolved = RobloxApiHelper.resolveGameTitle(link)
                    val s2 = repository.loadGlobalSettings()
                    if (s2.defaultTargetLink == link) {
                        repository.saveGlobalSettings(s2.copy(defaultGameName = resolved))
                        val up2 = repository.loadInstances().map {
                            if (it.placeIdOrLink == link) it.copy(gameName = resolved) else it
                        }
                        repository.saveInstances(up2)
                        runOnUiThread {
                            binding.tvGlobalGameTitle.text = "Detected: $resolved"
                            refreshLiveUi()
                        }
                    }
                }
            }
        }

        val schedBtns = listOf(
            0 to binding.btnSchedOff,
            30 to binding.btnSched30,
            60 to binding.btnSched60,
            120 to binding.btnSched120,
            240 to binding.btnSched240
        )
        for ((m, btn) in schedBtns) {
            btn.setOnClickListener {
                val cur = repository.loadGlobalSettings()
                repository.saveGlobalSettings(cur.copy(globalScheduledRejoinMin = m))
                styleChoiceGroup(schedBtns, m)
            }
        }

        val stallBtns = listOf(
            0 to binding.btnStallOff,
            10 to binding.btnStall10,
            20 to binding.btnStall20,
            30 to binding.btnStall30,
            60 to binding.btnStall60
        )
        for ((m, btn) in stallBtns) {
            btn.setOnClickListener {
                val cur = repository.loadGlobalSettings()
                repository.saveGlobalSettings(cur.copy(globalStallWatchMin = m))
                styleChoiceGroup(stallBtns, m)
            }
        }

        binding.btnApplyAutoRejoinAll.setOnClickListener {
            val cur = repository.loadGlobalSettings().copy(
                globalAutoRejoin = binding.swGlobalAutoRejoin.isChecked,
                globalRejoinLastPlace = binding.swGlobalRejoinLastPlace.isChecked
            )
            repository.saveGlobalSettings(cur)
            val updated = repository.loadInstances().map {
                it.copy(
                    autoRejoin = cur.globalAutoRejoin,
                    scheduledRejoinMinutes = cur.globalScheduledRejoinMin,
                    stallWatchMinutes = cur.globalStallWatchMin,
                    rejoinLastPlace = cur.globalRejoinLastPlace
                )
            }
            repository.saveInstances(updated)
            refreshLiveUi()
            Toast.makeText(this, "Auto-Rejoin rules applied to ${updated.size} instances", Toast.LENGTH_SHORT).show()
        }

        binding.btnApplyAutoTapAll.setOnClickListener {
            val sec = binding.etGlobalTapInterval.text.toString().toIntOrNull()?.coerceIn(1, 900) ?: 180
            val cur = repository.loadGlobalSettings().copy(
                globalAutoTap = binding.swGlobalAutoTap.isChecked,
                globalTapIntervalSec = sec,
                globalTapOnlyInGame = binding.swGlobalTapOnlyInGame.isChecked,
                globalTapPlaceLock = binding.swGlobalTapPlaceLock.isChecked
            )
            repository.saveGlobalSettings(cur)
            val updated = repository.loadInstances().map {
                it.copy(
                    autoTapEnabled = cur.globalAutoTap,
                    tapIntervalSec = cur.globalTapIntervalSec,
                    tapOnlyInGame = cur.globalTapOnlyInGame
                )
            }
            repository.saveInstances(updated)
            refreshLiveUi()
            Toast.makeText(this, "Auto-Clicker rules applied to ${updated.size} instances", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveWebhook.setOnClickListener {
            val url = binding.etWebhookUrl.text.toString().trim()
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(discordWebhookUrl = url))
            Toast.makeText(this, if (url.isBlank()) "Webhook cleared" else "Webhook saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestWebhook.setOnClickListener {
            val url = binding.etWebhookUrl.text.toString().trim()
            bgExecutor.execute {
                val (_, msg) = DiscordWebhookSender.sendTestSync(url)
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }

        fun applyOriSetting(mode: Int) {
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(screenOrientationMode = mode))
            applyAppOrientationFromSettings()
            updateDisplayTweaksLabels(mode, cur.targetSmallestWidthDp)
        }
        binding.btnOriAuto.setOnClickListener { applyOriSetting(0) }
        binding.btnOriLandscape.setOnClickListener { applyOriSetting(2) }
        binding.btnOriPortrait.setOnClickListener { applyOriSetting(1) }

        fun applyDpiTarget(dpVal: Int, isReset: Boolean = false) {
            val cur = repository.loadGlobalSettings()
            val saved = if (isReset) 360 else dpVal
            repository.saveGlobalSettings(cur.copy(targetSmallestWidthDp = saved))
            updateDisplayTweaksLabels(cur.screenOrientationMode, saved)
            bgExecutor.execute {
                val ok = RootShell.isRootAvailable()
                val (_, msg) = if (ok) RootShell.applySmallestWidthDp(if (isReset) 0 else dpVal) else false to "Root needed"
                runOnUiThread {
                    binding.tvRootDiagResult.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.btnDpi540.setOnClickListener { applyDpiTarget(540) }
        binding.btnDpi700.setOnClickListener { applyDpiTarget(700) }
        binding.btnDpi360.setOnClickListener { applyDpiTarget(360, isReset = true) }

        binding.swAutoApplyDisplayTweaks.setOnCheckedChangeListener { _, isChecked ->
            if (loadingConfigSwitches) return@setOnCheckedChangeListener
            val cur = repository.loadGlobalSettings()
            repository.saveGlobalSettings(cur.copy(autoApplyDisplayTweaks = isChecked))
        }

        binding.btnTestRoot.setOnClickListener {
            binding.tvRootDiagResult.text = "Checking Root & GPU Daemon..."
            bgExecutor.execute {
                val rootOk = RootShell.isRootAvailable(forceRefresh = true)
                val (vdOk, vdMsg) = if (rootOk) DaemonClient.testVirtualDisplayCapability(this) else false to "Root denied"
                runOnUiThread {
                    SessionRuntimeState.rootAvailable = rootOk
                    SessionRuntimeState.daemonConnected = vdOk
                    binding.tvRootDiagResult.text = if (rootOk) "$vdMsg | SurfaceBridge=${DisplaySurfaceBridge.isConnected()}" else vdMsg
                    refreshLiveUi()
                }
            }
        }

        binding.btnOpenGateway.setOnClickListener {
            showGatewayOverlay()
            refreshGatewayStatus(forceRootRefresh = true)
        }
    }

    private fun switchConfigSubTab(sub: CfgTab) {
        currentCfgTab = sub
        binding.panelCfgPerf.visibility = if (sub == CfgTab.PERF) View.VISIBLE else View.GONE
        binding.panelCfgBehaviour.visibility = if (sub == CfgTab.BEHAVIOUR) View.VISIBLE else View.GONE
        binding.panelCfgAutomation.visibility = if (sub == CfgTab.AUTOMATION) View.VISIBLE else View.GONE
        binding.panelCfgSystem.visibility = if (sub == CfgTab.SYSTEM) View.VISIBLE else View.GONE

        val pairs = listOf(
            CfgTab.PERF to binding.tabCfgPerf,
            CfgTab.BEHAVIOUR to binding.tabCfgBehaviour,
            CfgTab.AUTOMATION to binding.tabCfgAutomation,
            CfgTab.SYSTEM to binding.tabCfgSystem
        )
        for ((t, tv) in pairs) {
            if (t == sub) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(Color.WHITE)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    private fun loadConfigIntoUi() {
        val s = repository.loadGlobalSettings()
        val snap = SystemTelemetry.readSystemSnapshot()
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val rec = VirtualUserManager.estimateRecommendedInstances(snap.ramTotalGb, cores, s.globalProfile)
        binding.tvCfgDeviceSpecs.text = String.format(
            Locale.US,
            "Device: %.1f GB RAM (%.1f GB free) • %d Cores • Fits ~%d instances",
            snap.ramTotalGb,
            (snap.ramTotalGb - snap.ramUsedGb).coerceAtLeast(0f),
            cores,
            rec
        )

        binding.tvBadgeProfUltra.text = if (s.globalProfile == PerformanceProfile.ULTRA_SAVER) "ACTIVE" else ""
        binding.tvBadgeProfOpt.text = if (s.globalProfile == PerformanceProfile.OPTIMIZED) "ACTIVE" else ""
        binding.tvBadgeProfBal.text = if (s.globalProfile == PerformanceProfile.BALANCED) "ACTIVE" else ""
        binding.tvBadgeProfPerf.text = if (s.globalProfile == PerformanceProfile.PERFORMANCE) "ACTIVE" else ""

        loadingConfigSwitches = true
        binding.swBehLowerCpu.isChecked = s.lowerHiddenCpu
        binding.swBehFocusBoost.isChecked = s.focusBoostEnabled
        binding.swBehFrameLimiter.isChecked = s.frameLimiterBg
        binding.swBehIdleStop.isChecked = s.idleDrawStop3Min
        binding.swBehRamTrim.isChecked = s.periodicRamTrim5Min
        binding.swBehMuteAudio.isChecked = s.muteBackgroundAudio
        binding.swBehLowGfx.isChecked = s.forceLowGraphicsXml
        binding.swGlobalAutoRejoin.isChecked = s.globalAutoRejoin
        binding.swGlobalRejoinLastPlace.isChecked = s.globalRejoinLastPlace
        binding.swGlobalAutoTap.isChecked = s.globalAutoTap
        binding.swGlobalTapOnlyInGame.isChecked = s.globalTapOnlyInGame
        binding.swGlobalTapPlaceLock.isChecked = s.globalTapPlaceLock
        binding.swAutoApplyDisplayTweaks.isChecked = s.autoApplyDisplayTweaks
        loadingConfigSwitches = false

        binding.etGlobalTargetLink.setText(s.defaultTargetLink)
        binding.tvGlobalGameTitle.text = "Detected: ${s.defaultGameName.ifBlank { RobloxLinkParser.parse(s.defaultTargetLink).displaySummary }}"
        binding.etGlobalTapInterval.setText(s.globalTapIntervalSec.toString())
        binding.etWebhookUrl.setText(s.discordWebhookUrl)

        styleChoiceGroup(
            listOf(5 to binding.btnStagger5, 10 to binding.btnStagger10, 20 to binding.btnStagger20, 30 to binding.btnStagger30),
            s.staggerDelaySec
        )
        styleChoiceGroup(
            listOf(0 to binding.btnSchedOff, 30 to binding.btnSched30, 60 to binding.btnSched60, 120 to binding.btnSched120, 240 to binding.btnSched240),
            s.globalScheduledRejoinMin
        )
        styleChoiceGroup(
            listOf(0 to binding.btnStallOff, 10 to binding.btnStall10, 20 to binding.btnStall20, 30 to binding.btnStall30, 60 to binding.btnStall60),
            s.globalStallWatchMin
        )
        updateDisplayTweaksLabels(s.screenOrientationMode, s.targetSmallestWidthDp)
    }

    private fun showCopySessionLogDialog() {
        val copyText: (String, String) -> Unit = { label, text ->
            val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("KenshiSessionLog", text.ifBlank { "(Empty log)" }))
            Toast.makeText(this, "Copied $label to clipboard", Toast.LENGTH_SHORT).show()
        }
        if (SessionLogger.hasPreviousRun()) {
            AlertDialog.Builder(this)
                .setTitle("Copy Session Log")
                .setItems(arrayOf("This Run", "Previous Run")) { _, which ->
                    if (which == 0) copyText("this run's log", SessionLogger.readCurrentRun())
                    else copyText("previous run's log", SessionLogger.readPreviousRun())
                }
                .show()
        } else {
            copyText("session log", SessionLogger.readCurrentRun())
        }
    }

    private fun updateDisplayTweaksLabels(oriMode: Int, swDp: Int) {
        val oriLabel = when (oriMode) {
            2 -> "Landscape"
            1 -> "Portrait"
            else -> "Auto"
        }
        binding.tvDisplayTweaksStatus.text = "Orientation: $oriLabel • Smallest Width: ${swDp}dp"
        styleChoiceGroup(
            listOf(0 to binding.btnOriAuto, 2 to binding.btnOriLandscape, 1 to binding.btnOriPortrait),
            oriMode
        )
        styleChoiceGroup(
            listOf(540 to binding.btnDpi540, 700 to binding.btnDpi700, 360 to binding.btnDpi360),
            swDp
        )
    }

    private fun styleChoiceGroup(pairs: List<Pair<Int, Button>>, selectedValue: Int) {
        val activeBg = Color.parseColor("#0891B2")
        val idleBg = Color.parseColor("#1E293B")
        for ((valId, btn) in pairs) {
            val active = valId == selectedValue
            btn.backgroundTintList = ColorStateList.valueOf(if (active) activeBg else idleBg)
            btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#E2E8F0"))
        }
    }

    // ==================== Shared Dialogs & UI Refresh ====================

    private fun toggleInstanceStartStop(inst: InstanceConfig, confirmStop: Boolean) {
        if (!inst.isRunning) {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_START_ONE, inst.id)
            return
        }
        if (!confirmStop) {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ONE, inst.id)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Stop ${inst.accountLabel}?")
            .setMessage("Close Roblox inside this instance?")
            .setPositiveButton("Stop") { _, _ ->
                InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ONE, inst.id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPerInstanceRejoinDialog(inst: InstanceConfig) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, 4)
        }
        val swRejoin = SwitchCompat(this).apply {
            text = "Rejoin when disconnected"
            isChecked = inst.autoRejoin
        }
        val swLastPlace = SwitchCompat(this).apply {
            text = "Back to last sub-place on drop"
            isChecked = inst.rejoinLastPlace
        }
        val etTimer = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Timed restart in minutes (0 = Never)"
            setText(inst.scheduledRejoinMinutes.toString())
        }
        val etStall = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Stall watch minutes after teleport (0 = Off)"
            setText(inst.stallWatchMinutes.toString())
        }
        container.addView(swRejoin)
        container.addView(swLastPlace)
        container.addView(TextView(this).apply { text = "Timed Restart (min, 0=Off):"; textSize = 11f })
        container.addView(etTimer)
        container.addView(TextView(this).apply { text = "Stall Watch (min, 0=Off):"; textSize = 11f })
        container.addView(etStall)

        AlertDialog.Builder(this)
            .setTitle("Auto-Rejoin: ${inst.accountLabel}")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val timer = (etTimer.text.toString().toIntOrNull() ?: 0).coerceIn(0, 720)
                val stall = (etStall.text.toString().toIntOrNull() ?: 0).coerceIn(0, 240)
                repository.updateInstance(inst.id) { cur ->
                    cur.copy(
                        autoRejoin = swRejoin.isChecked,
                        rejoinLastPlace = swLastPlace.isChecked,
                        scheduledRejoinMinutes = timer,
                        stallWatchMinutes = stall
                    )
                }
                refreshLiveUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showConfigureDialog(existing: InstanceConfig?) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_configure_instance, null)
        val etAccount = dialogView.findViewById<EditText>(R.id.etAccountLabel)
        val btnPickPkg = dialogView.findViewById<Button>(R.id.btnPickPackage)
        val etCustomPkg = dialogView.findViewById<EditText>(R.id.etCustomPackage)
        val etTarget = dialogView.findViewById<EditText>(R.id.etPlaceIdOrLink)
        val tvParsedPreview = dialogView.findViewById<TextView>(R.id.tvParsedLinkPreview)

        val btnProfUltra = dialogView.findViewById<Button>(R.id.btnDlgProfSaver)
        val btnProfOpt = dialogView.findViewById<Button>(R.id.btnDlgProfBalanced)
        val btnProfBal = dialogView.findViewById<Button>(R.id.btnDlgProfPerf)
        val btnProfPerf = dialogView.findViewById<Button>(R.id.btnDlgProfOff)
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

        val scanned = detectedApps.filter { it.isLikelyRoblox }.ifEmpty { detectedApps }
        val pkgList = scanned.map { it.packageName }.ifEmpty { listOf("com.roblox.client") }
        btnPickPkg.setOnClickListener {
            val labels = pkgList.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Choose Package")
                .setItems(labels) { _, which -> etCustomPkg.setText(labels[which]) }
                .show()
        }

        etTarget.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(s?.toString()).displaySummary}"
            }
        })

        val g = repository.loadGlobalSettings()
        var chosenProfile = existing?.performanceProfile ?: g.globalProfile
        var chosenCpu = existing?.cpuCapPercent ?: g.globalCpuCapPercent
        var chosenRam = existing?.ramLimitMb ?: g.globalRamLimitMb
        var chosenSchedMin = existing?.scheduledRejoinMinutes ?: g.globalScheduledRejoinMin

        sbCpuCap.max = 90
        sbRamLimit.max = 16

        fun ramMbToProg(mb: Int): Int = if (mb <= 0) 0 else (((mb - 1024 + 256) / 512) + 1).coerceIn(1, 16)
        fun progToRamMb(p: Int): Int = if (p <= 0) 0 else (1024 + (p - 1) * 512).coerceIn(1024, 8192)
        fun fmtRam(mb: Int): String = if (mb <= 0) "Unlimited" else String.format(Locale.US, "%.1f GB (%d MB)", mb / 1024f, mb)

        fun updateProfUi() {
            val map = listOf(
                PerformanceProfile.ULTRA_SAVER to btnProfUltra,
                PerformanceProfile.OPTIMIZED to btnProfOpt,
                PerformanceProfile.BALANCED to btnProfBal,
                PerformanceProfile.PERFORMANCE to btnProfPerf
            )
            for ((p, b) in map) {
                val active = p == chosenProfile
                b.backgroundTintList = ColorStateList.valueOf(Color.parseColor(if (active) "#0891B2" else "#1E293B"))
                b.setTextColor(if (active) Color.WHITE else Color.parseColor("#E2E8F0"))
            }
            tvCpuCapValue.text = "CPU Limit: $chosenCpu% (${chosenProfile.label})"
            tvRamLimitValue.text = "RAM Limit: ${fmtRam(chosenRam)} (${chosenProfile.label})"
        }

        var updatingSeek = false
        fun pickPreset(p: PerformanceProfile) {
            updatingSeek = true
            chosenProfile = p
            chosenCpu = p.defaultCpuCapPercent
            chosenRam = p.defaultRamLimitMb
            sbCpuCap.progress = (chosenCpu - 10).coerceIn(0, 90)
            sbRamLimit.progress = ramMbToProg(chosenRam)
            updateProfUi()
            updatingSeek = false
        }

        btnProfUltra.setOnClickListener { pickPreset(PerformanceProfile.ULTRA_SAVER) }
        btnProfOpt.setOnClickListener { pickPreset(PerformanceProfile.OPTIMIZED) }
        btnProfBal.setOnClickListener { pickPreset(PerformanceProfile.BALANCED) }
        btnProfPerf.setOnClickListener { pickPreset(PerformanceProfile.PERFORMANCE) }

        sbCpuCap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingSeek || !fromUser) return
                chosenCpu = (progress + 10).coerceIn(10, 100)
                updateProfUi()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        sbRamLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingSeek || !fromUser) return
                chosenRam = progToRamMb(progress)
                updateProfUi()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        updatingSeek = true
        sbCpuCap.progress = (chosenCpu - 10).coerceIn(0, 90)
        sbRamLimit.progress = ramMbToProg(chosenRam)
        updateProfUi()
        updatingSeek = false

        val dlgSchedPairs = listOf(0 to btnSchedOff, 60 to btnSched60, 120 to btnSched120, 240 to btnSched240)
        styleChoiceGroup(dlgSchedPairs, chosenSchedMin)
        for ((m, btn) in dlgSchedPairs) {
            btn.setOnClickListener {
                chosenSchedMin = m
                styleChoiceGroup(dlgSchedPairs, chosenSchedMin)
            }
        }

        val targetUid = existing?.userId ?: 0
        btnInjectCookie.setOnClickListener {
            val raw = etCookieInput.text.toString().trim()
            val pkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
            if (raw.isBlank()) {
                Toast.makeText(this, "Paste a .ROBLOSECURITY cookie first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnInjectCookie.isEnabled = false
            btnInjectCookie.text = "Injecting..."
            bgExecutor.execute {
                val cleanCookie = RobloxCookieInjector.extractCookie(raw)
                val (ok, msg) = RobloxCookieInjector.injectCookie(this, pkg, targetUid, cleanCookie)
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
            etAccount.setText("Instance ${instances.size + 1}")
            etCustomPkg.setText(pkgList.firstOrNull() ?: "com.roblox.client")
            etTarget.setText(g.defaultTargetLink)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(g.defaultTargetLink).displaySummary}"
            swAutoRejoin.isChecked = g.globalAutoRejoin
        }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Instance" else "Config: ${existing.accountLabel}")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val label = etAccount.text.toString().trim().ifEmpty { "Instance ${instances.size + 1}" }
                val pkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
                val target = etTarget.text.toString().trim()
                val updatedItem = InstanceConfig(
                    id = existing?.id ?: "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = label,
                    packageName = pkg,
                    userId = existing?.userId ?: 0,
                    robloxUsername = existing?.robloxUsername.orEmpty(),
                    assignedAccountId = existing?.assignedAccountId.orEmpty(),
                    lastInjectedCookieHash = existing?.lastInjectedCookieHash.orEmpty(),
                    placeIdOrLink = target,
                    gameName = if (target == existing?.placeIdOrLink) existing.gameName else RobloxLinkParser.parse(target).displaySummary,
                    lastKnownPlaceId = existing?.lastKnownPlaceId.orEmpty(),
                    autoRejoin = swAutoRejoin.isChecked,
                    scheduledRejoinMinutes = chosenSchedMin,
                    stallWatchMinutes = existing?.stallWatchMinutes ?: g.globalStallWatchMin,
                    rejoinLastPlace = existing?.rejoinLastPlace ?: g.globalRejoinLastPlace,
                    autoTapEnabled = existing?.autoTapEnabled ?: g.globalAutoTap,
                    tapIntervalSec = existing?.tapIntervalSec ?: g.globalTapIntervalSec,
                    tapOnlyInGame = existing?.tapOnlyInGame ?: g.globalTapOnlyInGame,
                    tapRecordedPlaceId = existing?.tapRecordedPlaceId.orEmpty(),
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
                if (replaceIdx >= 0) current[replaceIdx] = updatedItem else current.add(updatedItem)
                repository.saveInstances(current)
                refreshLiveUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshLiveUi() {
        instances = repository.loadInstances()
        accounts = accountRepository.loadAccounts()

        val tel = SessionRuntimeState.telemetry
        val inGameCount = instances.count { inst ->
            inst.isRunning && SessionRuntimeState.runtimeById[inst.id]?.state == InstanceState.IN_GAME
        }
        val activeCount = instances.count { it.isRunning }
        binding.tvTopStatusPill.text = String.format(
            Locale.US,
            "%d/%d in game • RAM %.1f/%.1fG • CPU %d%%",
            inGameCount,
            activeCount,
            tel.ramUsedGb,
            tel.ramTotalGb,
            tel.totalCpuPercent
        )

        libraryAdapter.updateData(instances)
        vaultAdapter.updateData(accounts, instances)
        updateInstancesSummaryHeader()
        updateVaultSummaryHeader()

        refreshEmptyState()
        if (currentViewMode == LiveViewMode.FOCUS) {
            refreshFocusPane()
        } else {
            liveAdapter.refreshMetricsOnly(instances)
        }
    }

    private fun refreshEmptyState() {
        val isEmpty = instances.isEmpty()
        binding.layoutEmptyLive.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (isEmpty) {
            binding.rvLiveInstances.visibility = View.GONE
            binding.layoutFocusContainer.visibility = View.GONE
        } else if (currentViewMode == LiveViewMode.FOCUS) {
            binding.rvLiveInstances.visibility = View.GONE
            binding.layoutFocusContainer.visibility = View.VISIBLE
        } else {
            binding.layoutFocusContainer.visibility = View.GONE
            binding.rvLiveInstances.visibility = View.VISIBLE
        }
    }

    private fun stateColor(state: InstanceState): Int = when (state) {
        InstanceState.IN_GAME -> Color.parseColor("#10B981")
        InstanceState.STARTING, InstanceState.JOINING, InstanceState.REJOINING, InstanceState.QUEUED -> Color.parseColor("#38BDF8")
        InstanceState.ON_HOME -> Color.parseColor("#A78BFA")
        InstanceState.TELEPORTING -> Color.parseColor("#F59E0B")
        InstanceState.DISCONNECTED, InstanceState.ERROR, InstanceState.UPDATE_REQUIRED -> Color.parseColor("#EF4444")
        InstanceState.STOPPED -> Color.parseColor("#64748B")
    }
}
