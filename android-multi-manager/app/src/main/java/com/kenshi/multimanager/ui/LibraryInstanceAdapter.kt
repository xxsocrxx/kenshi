package com.kenshi.multimanager.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemLibraryInstanceBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.util.RobloxLinkParser

class LibraryInstanceAdapter(
    private var items: List<InstanceConfig>,
    private val onLaunchOrStop: (InstanceConfig) -> Unit,
    private val onOptionsMenu: (InstanceConfig) -> Unit
) : RecyclerView.Adapter<LibraryInstanceAdapter.VH>() {

    inner class VH(val binding: ItemLibraryInstanceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLibraryInstanceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val inst = items[position]
        with(holder.binding) {
            tvLibTitle.text = inst.accountLabel
            tvLibUserTag.text = if (inst.userId == 0) "Main User" else "Virtual #${inst.userId}"

            val userLabel = if (inst.robloxUsername.isNotBlank()) "@${inst.robloxUsername}" else "No account assigned"
            val gameLabel = inst.gameName.ifBlank { RobloxLinkParser.parse(inst.placeIdOrLink).displaySummary }
            tvLibSub.text = "$userLabel • $gameLabel"
            tvLibPkg.text = "${inst.packageName} • ${inst.performanceProfile.label} (${inst.performanceProfile.virtualWidth}x${inst.performanceProfile.virtualHeight})"

            btnLibLaunch.text = if (inst.isRunning) "Stop" else "Launch"
            btnLibLaunch.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (inst.isRunning) "#991B1B" else "#0891B2")
            )
            btnLibLaunch.setOnClickListener { onLaunchOrStop(inst) }
            btnLibMenu.setOnClickListener { onOptionsMenu(inst) }
        }
    }

    fun updateData(newItems: List<InstanceConfig>) {
        items = newItems.toList()
        notifyDataSetChanged()
    }
}
