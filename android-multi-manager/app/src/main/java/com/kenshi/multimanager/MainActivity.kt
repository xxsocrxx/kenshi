package com.kenshi.multimanager

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.ui.CloneAppAdapter
import com.kenshi.multimanager.ui.InstanceAdapter
import com.kenshi.multimanager.util.InstalledCloneApp
import com.kenshi.multimanager.util.PackageScanner
import com.kenshi.multimanager.util.RobloxLinkParser
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: InstanceRepository
    private lateinit var instanceAdapter: InstanceAdapter
    private lateinit var cloneAdapter: CloneAppAdapter

    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var instances: MutableList<InstanceConfig> = mutableListOf()
    private var detectedApps: List<InstalledCloneApp> = emptyList()
    private var currentViewMode: LiveViewMode = LiveViewMode.GRID
    private var currentNavTab: NavTab = NavTab.SESSIONS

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
            onInteractiveTap = { inst, rt, rx, ry -> forwardFocusTap(inst, rt, rx, ry) }
        )

        cloneAdapter = CloneAppAdapter(emptyList()) { cloneApp ->
            addInstanceFromClone(cloneApp)
        }

        applyLayoutManager()
        binding.rvInstances.adapter = instanceAdapter
        binding.rvClones.layoutManager = LinearLayoutManager(this)
        binding.rvClones.adapter = cloneAdapter

        setupViewModeTabs()
        setupTopActions()
        setupBottomNav()
        setupClonesTabActions()
        setupSettingsTabActions()

        // First-launch convenience: auto-scan installed Roblox clones asynchronously
        scanInstalledClones(autoImportIfEmpty = !repository.hasSavedInstances())
        InstanceMonitorService.startOrUpdate(this)
        refreshLiveUi()
    }

    override fun onResume() {
        super.onResume()
        stopService(Intent(this, FloatingReturnService::class.java))
        SessionRuntimeState.addListener(runtimeListener)
        instances = repository.loadInstances()
        refreshLiveUi()
    }

    override fun onPause() {
        SessionRuntimeState.removeListener(runtimeListener)
        super.onPause()
    }

    override fun onDestroy() {
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutManager()
    }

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
        instanceAdapter.updateData(instances, currentViewMode)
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
            LiveViewMode.WALL -> if (isLandscape) 4 else 2
            LiveViewMode.LIST, LiveViewMode.FOCUS -> 1
        }
        binding.rvInstances.layoutManager = if (span == 1) {
            LinearLayoutManager(this)
        } else {
            GridLayoutManager(this, span)
        }
    }

    private fun setupTopActions() {
        binding.btnAddInstance.setOnClickListener { showConfigureDialog(null) }
        binding.btnEmptyScanClones.setOnClickListener {
            switchNavTab(NavTab.CLONES)
            scanInstalledClones(autoImportIfEmpty = false)
        }

        binding.btnStartAll.setOnClickListener {
            if (instances.isEmpty()) {
                Toast.makeText(this, "Tambahkan atau Import APK clone dulu", Toast.LENGTH_SHORT).show()
                switchNavTab(NavTab.CLONES)
                return@setOnClickListener
            }
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_START_ALL)
            Toast.makeText(this, "Starting instances sequentially...", Toast.LENGTH_SHORT).show()
        }

        binding.btnRejoinAll.setOnClickListener {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_REJOIN_ALL)
            Toast.makeText(this, "Rejoining active instances...", Toast.LENGTH_SHORT).show()
        }

        binding.btnStopAll.setOnClickListener {
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_STOP_ALL)
            Toast.makeText(this, "Stopping all instances...", Toast.LENGTH_SHORT).show()
        }
    }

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
            NavTab.SESSIONS -> "Sessions"
            NavTab.CLONES -> "Clones"
            NavTab.SETTINGS -> "Settings"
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

    private fun setupSettingsTabActions() {
        loadSettingsIntoUi()

        binding.btnApplyTargetToAll.setOnClickListener {
            val newTarget = binding.etGlobalTargetLink.text.toString().trim()
            val curSettings = repository.loadGlobalSettings().copy(defaultTargetLink = newTarget)
            repository.saveGlobalSettings(curSettings)

            val updated = repository.loadInstances().map { it.copy(placeIdOrLink = newTarget) }
            repository.saveInstances(updated)
            instances = updated.toMutableList()
            instanceAdapter.updateData(instances, currentViewMode)

            val summary = RobloxLinkParser.parse(newTarget).displaySummary
            Toast.makeText(this, "Applied '$summary' to ${updated.size} instances", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveGlobalSettings.setOnClickListener {
            val stagger = binding.etStaggerDelaySec.text.toString().toIntOrNull()?.coerceIn(3, 60) ?: 10
            val settings = repository.loadGlobalSettings().copy(
                staggerDelaySec = stagger,
                keepScreenAwake = binding.swKeepAwake.isChecked,
                showFloatingBubble = binding.swFloatingBubble.isChecked,
                defaultTargetLink = binding.etGlobalTargetLink.text.toString().trim()
            )
            repository.saveGlobalSettings(settings)
            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnOverlaySettings.setOnClickListener {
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

        binding.btnTestRoot.setOnClickListener {
            binding.tvRootDiagResult.text = "Testing root (su) & display daemon..."
            bgExecutor.execute {
                val rootOk = RootShell.isRootAvailable(forceRefresh = true)
                val daemonOk = if (rootOk) DaemonClient.ensureRunning(this) else false
                val msg = if (rootOk) {
                    "Root: GRANTED (uid=0) | Display Daemon: ${if (daemonOk) "RUNNING (Live View Ready)" else "UNAVAILABLE (Main Display Fallback)"}"
                } else {
                    "Root: DENIED — Aktifkan izin Root di pengaturan Redfinger & izinkan di Superuser."
                }
                runOnUiThread {
                    SessionRuntimeState.rootAvailable = rootOk
                    SessionRuntimeState.daemonConnected = daemonOk
                    binding.tvRootDiagResult.text = msg
                    refreshLiveUi()
                }
            }
        }
    }

    private fun loadSettingsIntoUi() {
        val s = repository.loadGlobalSettings()
        binding.etGlobalTargetLink.setText(s.defaultTargetLink)
        binding.etStaggerDelaySec.setText(s.staggerDelaySec.toString())
        binding.swKeepAwake.isChecked = s.keepScreenAwake
        binding.swFloatingBubble.isChecked = s.showFloatingBubble
    }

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
        val defaultLink = repository.loadGlobalSettings().defaultTargetLink
        var added = 0
        for (app in clones) {
            if (existingPkgs.contains(app.packageName)) continue
            val idx = current.size + 1
            current.add(
                InstanceConfig(
                    id = "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = "Instance $idx (${app.appLabel})",
                    packageName = app.packageName,
                    placeIdOrLink = defaultLink,
                    autoRejoin = true,
                    autoTapEnabled = true,
                    tapIntervalSec = 180,
                    antiAfkJumpSwipe = true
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
        val item = InstanceConfig(
            id = "inst_${UUID.randomUUID().toString().take(8)}",
            accountLabel = "Instance $idx (${app.appLabel})",
            packageName = app.packageName,
            placeIdOrLink = repository.loadGlobalSettings().defaultTargetLink,
            autoRejoin = true,
            autoTapEnabled = true,
            tapIntervalSec = 180,
            antiAfkJumpSwipe = true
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

    private fun forwardFocusTap(inst: InstanceConfig, rt: InstanceRuntime, rx: Float, ry: Float) {
        if (rt.displayId <= 0) return
        val x = (rx * inst.performanceProfile.virtualWidth).toInt().coerceAtLeast(1)
        val y = (ry * inst.performanceProfile.virtualHeight).toInt().coerceAtLeast(1)
        bgExecutor.execute {
            RootShell.sendAntiAfkInput(rt.displayId, x, y, withSwipeJitter = false)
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

        binding.tvHeaderSubtitle.text = "● $inGameCount/$activeCount in game • $rootTag • $daemonTag"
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

        instanceAdapter.updateData(instances, currentViewMode)
    }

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
        val swAutoRejoin = dialogView.findViewById<Switch>(R.id.swAutoRejoin)
        val spScheduled = dialogView.findViewById<Spinner>(R.id.spScheduledRejoin)
        val swAutoTap = dialogView.findViewById<Switch>(R.id.swAutoTap)
        val etTapIntervalSec = dialogView.findViewById<EditText>(R.id.etTapIntervalSec)
        val swAntiAfkSwipe = dialogView.findViewById<Switch>(R.id.swAntiAfkSwipe)
        val btn3s = dialogView.findViewById<Button>(R.id.btnPreset3s)
        val btn60s = dialogView.findViewById<Button>(R.id.btnPreset60s)
        val btn180s = dialogView.findViewById<Button>(R.id.btnPreset180s)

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

        val profiles = PerformanceProfile.values()
        spProfile.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            profiles.map { "${it.label} (${it.defaultCpuCapPercent}% • ${it.virtualWidth}x${it.virtualHeight})" }
        )

        val scheduleLabels = listOf("Off", "Every 60 min", "Every 120 min", "Every 240 min")
        val scheduleValues = listOf(0, 60, 120, 240)
        spScheduled.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, scheduleLabels)

        val initialCap = existing?.cpuCapPercent ?: PerformanceProfile.BALANCED.defaultCpuCapPercent
        sbCpuCap.max = 90
        sbCpuCap.progress = (initialCap - 10).coerceIn(0, 90)
        tvCpuCapValue.text = "CPU Cap: $initialCap%"

        sbCpuCap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvCpuCapValue.text = "CPU Cap: ${progress + 10}%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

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

        if (existing != null) {
            etAccount.setText(existing.accountLabel)
            etCustomPkg.setText(existing.packageName)
            val matchIdx = pickerOptions.indexOf(existing.packageName)
            if (matchIdx > 0) spPackage.setSelection(matchIdx)
            etTarget.setText(existing.placeIdOrLink)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(existing.placeIdOrLink).displaySummary}"
            spProfile.setSelection(profiles.indexOf(existing.performanceProfile).coerceAtLeast(0))
            swAutoRejoin.isChecked = existing.autoRejoin
            val schedIdx = scheduleValues.indexOf(existing.scheduledRejoinMinutes).coerceAtLeast(0)
            spScheduled.setSelection(schedIdx)
            swAutoTap.isChecked = existing.autoTapEnabled
            etTapIntervalSec.setText(existing.tapIntervalSec.toString())
            swAntiAfkSwipe.isChecked = existing.antiAfkJumpSwipe
        } else {
            etAccount.setText("Instance ${instances.size + 1}")
            etCustomPkg.setText(pkgList.firstOrNull() ?: "com.roblox.client")
            val defTarget = repository.loadGlobalSettings().defaultTargetLink
            etTarget.setText(defTarget)
            tvParsedPreview.text = "Detected: ${RobloxLinkParser.parse(defTarget).displaySummary}"
            spProfile.setSelection(PerformanceProfile.BALANCED.ordinal)
            swAutoRejoin.isChecked = true
            spScheduled.setSelection(0)
            swAutoTap.isChecked = true
            etTapIntervalSec.setText("180")
            swAntiAfkSwipe.isChecked = true
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Instance" else "Configure ${existing.accountLabel}")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val label = etAccount.text.toString().trim().ifEmpty { "Instance ${instances.size + 1}" }
                val pkg = etCustomPkg.text.toString().trim().ifEmpty { "com.roblox.client" }
                val target = etTarget.text.toString().trim()
                val chosenProfile = profiles[spProfile.selectedItemPosition.coerceIn(0, profiles.lastIndex)]
                val cap = (sbCpuCap.progress + 10).coerceIn(10, 100)
                val intervalSec = etTapIntervalSec.text.toString().toIntOrNull()?.coerceIn(1, 900) ?: 180
                val schedMin = scheduleValues[spScheduled.selectedItemPosition.coerceIn(0, scheduleValues.lastIndex)]

                val updatedItem = InstanceConfig(
                    id = existing?.id ?: "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = label,
                    packageName = pkg,
                    placeIdOrLink = target,
                    autoRejoin = swAutoRejoin.isChecked,
                    scheduledRejoinMinutes = schedMin,
                    autoTapEnabled = swAutoTap.isChecked,
                    tapIntervalSec = intervalSec,
                    antiAfkJumpSwipe = swAntiAfkSwipe.isChecked,
                    tapPoints = existing?.tapPoints ?: listOf(TapPoint(0.5f, 0.65f)),
                    cpuCapPercent = cap,
                    performanceProfile = chosenProfile,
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
