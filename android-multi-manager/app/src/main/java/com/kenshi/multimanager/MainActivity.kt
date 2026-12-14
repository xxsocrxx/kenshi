package com.kenshi.multimanager

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.widget.ArrayAdapter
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
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.ui.InstanceAdapter
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: InstanceRepository
    private lateinit var adapter: InstanceAdapter

    private var instances: MutableList<InstanceConfig> = mutableListOf()
    private var currentViewMode: LiveViewMode = LiveViewMode.GRID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = InstanceRepository(this)
        instances = repository.loadInstances()

        adapter = InstanceAdapter(
            items = instances,
            viewMode = currentViewMode,
            onToggleStart = { inst -> toggleInstanceRun(inst) },
            onRejoin = { inst -> triggerRejoin(inst) },
            onConfigure = { inst -> showConfigureDialog(inst) }
        )

        applyLayoutManager()
        binding.rvInstances.adapter = adapter

        setupViewModeButtons()
        setupTopActions()
        updateSummaryHeader()
        InstanceMonitorService.startOrUpdate(this)
    }

    override fun onResume() {
        super.onResume()
        instances = repository.loadInstances()
        adapter.updateData(instances, currentViewMode)
        updateSummaryHeader()
    }

    private fun setupViewModeButtons() {
        binding.btnModeGrid.setOnClickListener { switchViewMode(LiveViewMode.GRID) }
        binding.btnModeWall.setOnClickListener { switchViewMode(LiveViewMode.WALL) }
        binding.btnModeList.setOnClickListener { switchViewMode(LiveViewMode.LIST) }
        binding.btnModeFocus.setOnClickListener { switchViewMode(LiveViewMode.FOCUS) }
    }

    private fun switchViewMode(mode: LiveViewMode) {
        currentViewMode = mode
        binding.tvActiveViewMode.text = "Live View: ${mode.label}"
        applyLayoutManager()
        adapter.updateData(instances, currentViewMode)
    }

    private fun applyLayoutManager() {
        binding.rvInstances.layoutManager = when (currentViewMode) {
            LiveViewMode.GRID -> GridLayoutManager(this, 2)
            LiveViewMode.WALL -> GridLayoutManager(this, 3)
            LiveViewMode.LIST, LiveViewMode.FOCUS -> LinearLayoutManager(this)
        }
    }

    private fun setupTopActions() {
        binding.btnAddInstance.setOnClickListener {
            showConfigureDialog(null)
        }

        binding.btnStartAll.setOnClickListener {
            instances = instances.map { item ->
                item.copy(
                    isRunning = true,
                    statusText = "Running • CPU Cap ${item.cpuCapPercent}% • ${item.performanceProfile.label}"
                )
            }.toMutableList()
            repository.saveInstances(instances)
            adapter.updateData(instances, currentViewMode)
            updateSummaryHeader()
            InstanceMonitorService.startOrUpdate(this)
            Toast.makeText(this, "Started ${instances.size} instances sequentially", Toast.LENGTH_SHORT).show()
        }

        binding.btnStopAll.setOnClickListener {
            instances = instances.map { item ->
                item.copy(isRunning = false, statusText = "Stopped")
            }.toMutableList()
            repository.saveInstances(instances)
            adapter.updateData(instances, currentViewMode)
            updateSummaryHeader()
            Toast.makeText(this, "Stopped all instances", Toast.LENGTH_SHORT).show()
        }

        binding.btnOverlaySettings.setOnClickListener {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Open Android Settings > Display over other apps", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleInstanceRun(target: InstanceConfig) {
        val nextRunning = !target.isRunning
        instances = InstanceMonitorService.markInstanceRunning(this, target.id, nextRunning).toMutableList()
        adapter.updateData(instances, currentViewMode)
        updateSummaryHeader()

        if (nextRunning) {
            launchRobloxTargetIfConfigured(target)
        }
    }

    private fun triggerRejoin(target: InstanceConfig) {
        instances = instances.map { item ->
            if (item.id == target.id) {
                item.copy(
                    isRunning = true,
                    statusText = "Rejoining • CPU Cap ${item.cpuCapPercent}%"
                )
            } else {
                item
            }
        }.toMutableList()
        repository.saveInstances(instances)
        adapter.updateData(instances, currentViewMode)
        updateSummaryHeader()
        InstanceMonitorService.startOrUpdate(this)
        launchRobloxTargetIfConfigured(target)
    }

    private fun launchRobloxTargetIfConfigured(inst: InstanceConfig) {
        val trimmed = inst.placeIdOrLink.trim()
        val uriString = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("roblox://") -> trimmed
            trimmed.all { it.isDigit() } && trimmed.isNotEmpty() -> "roblox://experiences/start?placeId=$trimmed"
            else -> "roblox://navigation/home"
        }
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "Instance state updated (${inst.accountLabel})", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showConfigureDialog(existing: InstanceConfig?) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_configure_instance, null)
        val etAccount = dialogView.findViewById<EditText>(R.id.etAccountLabel)
        val etTarget = dialogView.findViewById<EditText>(R.id.etPlaceIdOrLink)
        val spProfile = dialogView.findViewById<Spinner>(R.id.spPerformanceProfile)
        val sbCpuCap = dialogView.findViewById<SeekBar>(R.id.sbCpuCap)
        val tvCpuCapValue = dialogView.findViewById<TextView>(R.id.tvCpuCapValue)
        val swAutoRejoin = dialogView.findViewById<Switch>(R.id.swAutoRejoin)
        val swAutoTap = dialogView.findViewById<Switch>(R.id.swAutoTap)
        val etTapInterval = dialogView.findViewById<EditText>(R.id.etTapInterval)
        val etAutoExec = dialogView.findViewById<EditText>(R.id.etAutoExecScript)

        val profiles = PerformanceProfile.values()
        spProfile.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            profiles.map { "${it.label} (${it.defaultCpuCapPercent}%)" }
        )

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

        if (existing != null) {
            etAccount.setText(existing.accountLabel)
            etTarget.setText(existing.placeIdOrLink)
            spProfile.setSelection(profiles.indexOf(existing.performanceProfile).coerceAtLeast(0))
            swAutoRejoin.isChecked = existing.autoRejoin
            swAutoTap.isChecked = existing.autoTapEnabled
            etTapInterval.setText(existing.tapIntervalMs.toString())
            etAutoExec.setText(existing.autoExecuteScript)
        } else {
            etAccount.setText("Instance ${instances.size + 1}")
            spProfile.setSelection(PerformanceProfile.BALANCED.ordinal)
            swAutoRejoin.isChecked = true
            swAutoTap.isChecked = false
            etTapInterval.setText("1000")
            etAutoExec.setText("")
        }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Instance" else "Configure ${existing.accountLabel}")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val label = etAccount.text.toString().trim().ifEmpty { "Instance ${instances.size + 1}" }
                val target = etTarget.text.toString().trim()
                val chosenProfile = profiles[spProfile.selectedItemPosition.coerceIn(0, profiles.lastIndex)]
                val cap = (sbCpuCap.progress + 10).coerceIn(10, 100)
                val interval = etTapInterval.text.toString().toLongOrNull()?.coerceAtLeast(100L) ?: 1000L
                val script = etAutoExec.text.toString()

                val updatedItem = InstanceConfig(
                    id = existing?.id ?: "inst_${UUID.randomUUID().toString().take(8)}",
                    accountLabel = label,
                    placeIdOrLink = target,
                    autoRejoin = swAutoRejoin.isChecked,
                    autoTapEnabled = swAutoTap.isChecked,
                    tapIntervalMs = interval,
                    tapPoints = existing?.tapPoints ?: listOf(TapPoint(0.5f, 0.7f, interval)),
                    autoExecuteScript = script,
                    cpuCapPercent = cap,
                    performanceProfile = chosenProfile,
                    isRunning = existing?.isRunning ?: false,
                    statusText = if (existing?.isRunning == true) {
                        "Running • CPU Cap $cap% • ${chosenProfile.label}"
                    } else {
                        "Idle • ${chosenProfile.label}"
                    }
                )

                if (existing == null) {
                    instances.add(updatedItem)
                } else {
                    instances = instances.map { if (it.id == existing.id) updatedItem else it }.toMutableList()
                }
                repository.saveInstances(instances)
                adapter.updateData(instances, currentViewMode)
                updateSummaryHeader()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateSummaryHeader() {
        val activeCount = instances.count { it.isRunning }
        val avgCap = if (instances.isEmpty()) 0 else instances.map { it.cpuCapPercent }.average().toInt()
        binding.tvSummaryStats.text = "Instances: ${instances.size} | Active: $activeCount | Avg CPU Cap: $avgCap%"
    }
}
