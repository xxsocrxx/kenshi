package com.kenshi.multimanager.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemVaultAccountBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.SavedAccount
import com.kenshi.multimanager.util.RobloxLinkParser

class VaultAccountAdapter(
    private var accounts: List<SavedAccount>,
    private var instances: List<InstanceConfig>,
    private val onAccountMenu: (SavedAccount) -> Unit
) : RecyclerView.Adapter<VaultAccountAdapter.VH>() {

    inner class VH(val binding: ItemVaultAccountBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemVaultAccountBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = accounts.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val acc = accounts[position]
        with(holder.binding) {
            val mainName = acc.displayName.ifBlank { acc.username.ifBlank { "Account" } }
            tvVaultName.text = mainName
            tvVaultStatus.text = acc.status
            tvVaultStatus.setTextColor(
                Color.parseColor(
                    when (acc.status) {
                        "Valid" -> "#10B981"
                        "Signed out" -> "#EF4444"
                        else -> "#38BDF8"
                    }
                )
            )

            val assignedInst = instances.find { it.assignedAccountId == acc.id }
            val assignedStr = assignedInst?.accountLabel ?: "Unassigned"
            val userHandle = if (acc.username.isNotBlank()) "@${acc.username}" else "Cookie saved"
            val gameStr = if (acc.customGameName.isNotBlank()) {
                acc.customGameName
            } else if (acc.customGameLink.isNotBlank()) {
                RobloxLinkParser.parse(acc.customGameLink).displaySummary
            } else {
                "Default game"
            }

            tvVaultMeta.text = "$userHandle • $assignedStr • $gameStr"
            btnVaultMenu.setOnClickListener { onAccountMenu(acc) }
            holder.itemView.setOnClickListener { onAccountMenu(acc) }
        }
    }

    fun updateData(newAccounts: List<SavedAccount>, newInstances: List<InstanceConfig>) {
        accounts = newAccounts.toList()
        instances = newInstances.toList()
        notifyDataSetChanged()
    }
}
