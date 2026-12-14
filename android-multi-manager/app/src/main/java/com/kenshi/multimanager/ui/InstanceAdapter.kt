package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemInstanceBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.util.RobloxLinkParser

class InstanceAdapter(
    private var items: List<InstanceConfig>,
    private var viewMode: LiveViewMode,
    private val onToggleStart: (InstanceConfig) -> Unit,
    private val onRejoin: (InstanceConfig) -> Unit,
    private val onJumpMain: (InstanceConfig) -> Unit,
    private val onConfigure: (InstanceConfig) -> Unit,
    private val onInteractiveTap: (InstanceConfig, InstanceRuntime, Float, Float) -> Unit
) : RecyclerView.Adapter<InstanceAdapter.InstanceViewHolder>() {

    inner class InstanceViewHolder(val binding: ItemInstanceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): InstanceViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = ItemInstanceBinding.inflate(inflater, parent, false)
        return InstanceViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: InstanceViewHolder, position: Int) {
        val item = items[position]
        val rt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)
        val targetSummary = RobloxLinkParser.parse(item.placeIdOrLink).displaySummary

        with(holder.binding) {
            tvAccountTitle.text = item.accountLabel
            val pkgShort = item.packageName.substringAfterLast('.')
            tvPackageAndTarget.text = "$pkgShort • $targetSummary"
            tvMetricsLine.text = "Cap ${item.cpuCapPercent}% • Rejoin ${if (item.autoRejoin) "ON (${rt.rejoinCount})" else "OFF"} • AFK ${if (item.autoTapEnabled) "${item.tapIntervalSec}s" else "OFF"}"

            val effectiveState = when {
                !item.isRunning -> InstanceState.STOPPED
                else -> rt.state
            }

            tvStatePill.text = "● ${effectiveState.label}"
            tvStatePill.setTextColor(
                when (effectiveState) {
                    InstanceState.IN_GAME -> Color.parseColor("#34D399")
                    InstanceState.STARTING, InstanceState.REJOINING, InstanceState.QUEUED -> Color.parseColor("#38BDF8")
                    InstanceState.ERROR -> Color.parseColor("#F87171")
                    InstanceState.STOPPED -> Color.parseColor("#94A3B8")
                }
            )

            btnStartStop.text = if (item.isRunning) "Stop" else "Start"
            btnStartStop.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor(if (item.isRunning) "#991B1B" else "#4F46E5")
            )
            btnStartStop.setOnClickListener { onToggleStart(item) }
            btnRejoin.setOnClickListener { onRejoin(item) }
            btnJumpMain.setOnClickListener { onJumpMain(item) }
            btnConfigure.setOnClickListener { onConfigure(item) }

            // Preview box sizing & visibility per LiveViewMode
            if (viewMode == LiveViewMode.LIST) {
                framePreviewContainer.visibility = View.GONE
            } else {
                framePreviewContainer.visibility = View.VISIBLE
                val density = framePreviewContainer.resources.displayMetrics.density
                val targetHeightPx = when (viewMode) {
                    LiveViewMode.WALL -> (92 * density).toInt()
                    LiveViewMode.GRID -> (118 * density).toInt()
                    LiveViewMode.FOCUS -> (220 * density).toInt()
                    LiveViewMode.LIST -> 0
                }
                val lp = framePreviewContainer.layoutParams
                if (lp.height != targetHeightPx) {
                    lp.height = targetHeightPx
                    framePreviewContainer.layoutParams = lp
                }

                val bmp = if (item.isRunning) rt.latestFrame else null
                if (bmp != null && !bmp.isRecycled) {
                    ivLivePreview.setImageBitmap(bmp)
                    ivLivePreview.visibility = View.VISIBLE
                    tvPreviewFallback.visibility = View.GONE
                } else {
                    ivLivePreview.setImageDrawable(null)
                    ivLivePreview.visibility = View.GONE
                    tvPreviewFallback.visibility = View.VISIBLE
                    tvPreviewFallback.text = if (item.isRunning) {
                        if (rt.displayId > 0) "${rt.statusNote}\n(Display #${rt.displayId})" else rt.statusNote
                    } else {
                        "Stopped"
                    }
                }

                tvAutoTappingBadge.visibility =
                    if (item.isRunning && item.autoTapEnabled) View.VISIBLE else View.GONE

                tvFocusTouchHint.visibility =
                    if (viewMode == LiveViewMode.FOCUS && item.isRunning && rt.displayId > 0) View.VISIBLE else View.GONE

                if (viewMode == LiveViewMode.FOCUS && item.isRunning) {
                    framePreviewContainer.setOnTouchListener { v, event ->
                        if (event.action == MotionEvent.ACTION_UP && v.width > 0 && v.height > 0) {
                            val rx = (event.x / v.width.toFloat()).coerceIn(0.02f, 0.98f)
                            val ry = (event.y / v.height.toFloat()).coerceIn(0.02f, 0.98f)
                            onInteractiveTap(item, rt, rx, ry)
                        }
                        true
                    }
                } else {
                    framePreviewContainer.setOnTouchListener(null)
                }
            }
        }
    }

    fun updateData(newItems: List<InstanceConfig>, newMode: LiveViewMode = viewMode) {
        items = newItems
        viewMode = newMode
        notifyDataSetChanged()
    }
}
