package com.kenshi.multimanager.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemInstanceBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.LiveViewMode

class InstanceAdapter(
    private var items: List<InstanceConfig>,
    private var viewMode: LiveViewMode,
    private val onToggleStart: (InstanceConfig) -> Unit,
    private val onRejoin: (InstanceConfig) -> Unit,
    private val onConfigure: (InstanceConfig) -> Unit
) : RecyclerView.Adapter<InstanceAdapter.InstanceViewHolder>() {

    inner class InstanceViewHolder(val binding: ItemInstanceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): InstanceViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = ItemInstanceBinding.inflate(inflater, parent, false)
        return InstanceViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: InstanceViewHolder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            tvAccountTitle.text = item.accountLabel
            tvTargetInfo.text = if (item.placeIdOrLink.isBlank()) {
                "Target: Roblox Home"
            } else {
                "Target: ${item.placeIdOrLink}"
            }
            tvStatusBadge.text = if (item.isRunning) item.statusText else "Idle • ${item.performanceProfile.label}"
            tvCpuBadge.text = "CPU Cap: ${item.cpuCapPercent}% | Rejoin: ${if (item.autoRejoin) "ON" else "OFF"} | Tap: ${if (item.autoTapEnabled) "${item.tapIntervalMs}ms" else "OFF"}"
            tvScriptPreview.text = if (item.autoExecuteScript.isBlank()) {
                "Auto-Exec: (none)"
            } else {
                "Auto-Exec: ${item.autoExecuteScript}"
            }

            btnStartStop.text = if (item.isRunning) "Stop" else "Start"
            btnStartStop.setOnClickListener { onToggleStart(item) }
            btnRejoin.setOnClickListener { onRejoin(item) }
            btnConfigure.setOnClickListener { onConfigure(item) }

            val compact = viewMode == LiveViewMode.WALL
            tvScriptPreview.visibility = if (compact) android.view.View.GONE else android.view.View.VISIBLE
        }
    }

    fun updateData(newItems: List<InstanceConfig>, newMode: LiveViewMode = viewMode) {
        items = newItems
        viewMode = newMode
        notifyDataSetChanged()
    }
}
