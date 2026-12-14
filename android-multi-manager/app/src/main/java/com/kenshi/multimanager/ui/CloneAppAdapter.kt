package com.kenshi.multimanager.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemCloneAppBinding
import com.kenshi.multimanager.util.InstalledCloneApp

class CloneAppAdapter(
    private var items: List<InstalledCloneApp>,
    private val onAddClone: (InstalledCloneApp) -> Unit
) : RecyclerView.Adapter<CloneAppAdapter.CloneViewHolder>() {

    inner class CloneViewHolder(val binding: ItemCloneAppBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CloneViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return CloneViewHolder(ItemCloneAppBinding.inflate(inflater, parent, false))
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: CloneViewHolder, position: Int) {
        val app = items[position]
        with(holder.binding) {
            val tag = if (app.isLikelyRoblox) " [Roblox]" else ""
            tvCloneLabel.text = "${app.appLabel}$tag"
            tvClonePackage.text = app.packageName
            btnAddCloneInstance.setOnClickListener { onAddClone(app) }
        }
    }

    fun updateData(newItems: List<InstalledCloneApp>) {
        items = newItems
        notifyDataSetChanged()
    }
}
