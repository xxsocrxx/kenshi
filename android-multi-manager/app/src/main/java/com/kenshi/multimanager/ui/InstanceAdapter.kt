package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemInstanceBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.model.PerformanceProfile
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
    private val onFocusInstance: (InstanceConfig) -> Unit,
    private val onInteractiveTouch: (InstanceConfig, InstanceRuntime, String, Float, Float, Long) -> Unit
) : RecyclerView.Adapter<InstanceAdapter.InstanceViewHolder>() {

    inner class InstanceViewHolder(val binding: ItemInstanceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): InstanceViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = ItemInstanceBinding.inflate(inflater, parent, false)
        return InstanceViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: InstanceViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val item = items[position]
        val rt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)
        if (payloads.contains(PAYLOAD_FRAME)) {
            bindPreviewFrameOnly(holder, item, rt)
        }
        if (payloads.contains(PAYLOAD_METRICS)) {
            bindMetricsAndStateOnly(holder, item, rt)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: InstanceViewHolder, position: Int) {
        val item = items[position]
        val rt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)

        with(holder.binding) {
            tvAccountTitle.text = item.accountLabel
            bindMetricsAndStateOnly(holder, item, rt)

            btnStartStop.text = if (item.isRunning) "Stop" else "Start"
            btnStartStop.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (item.isRunning) "#991B1B" else "#4F46E5")
            )
            btnStartStop.setOnClickListener { onToggleStart(item) }
            btnRejoin.setOnClickListener { onRejoin(item) }
            btnJumpMain.setOnClickListener { onJumpMain(item) }
            btnConfigure.setOnClickListener { onConfigure(item) }

            if (viewMode == LiveViewMode.LIST) {
                framePreviewContainer.visibility = View.GONE
                framePreviewContainer.setOnTouchListener(null)
                framePreviewContainer.setOnClickListener(null)
            } else {
                framePreviewContainer.visibility = View.VISIBLE
                val density = framePreviewContainer.resources.displayMetrics.density
                val targetHeightPx = when (viewMode) {
                    LiveViewMode.WALL -> (92 * density).toInt()
                    LiveViewMode.GRID -> (122 * density).toInt()
                    LiveViewMode.FOCUS -> (275 * density).toInt()
                    LiveViewMode.LIST -> 0
                }
                val lp = framePreviewContainer.layoutParams
                if (lp.height != targetHeightPx) {
                    lp.height = targetHeightPx
                    framePreviewContainer.layoutParams = lp
                }

                bindPreviewFrameOnly(holder, item, rt)

                tvAutoTappingBadge.visibility =
                    if (item.isRunning && item.autoTapEnabled) View.VISIBLE else View.GONE

                tvFocusTouchHint.visibility =
                    if (viewMode == LiveViewMode.FOCUS && item.isRunning && rt.displayId > 0) View.VISIBLE else View.GONE

                if (viewMode == LiveViewMode.FOCUS && item.isRunning) {
                    framePreviewContainer.setOnClickListener(null)
                    framePreviewContainer.setOnTouchListener(object : View.OnTouchListener {
                        private var activeDownTime = 0L
                        private var lastMoveSentMs = 0L

                        override fun onTouch(v: View, event: MotionEvent): Boolean {
                            if (v.width <= 0 || v.height <= 0) return false
                            val rx = (event.x / v.width.toFloat()).coerceIn(0.01f, 0.99f)
                            val ry = (event.y / v.height.toFloat()).coerceIn(0.01f, 0.99f)
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    v.parent?.requestDisallowInterceptTouchEvent(true)
                                    activeDownTime = SystemClock.uptimeMillis()
                                    onInteractiveTouch(item, rt, "down", rx, ry, activeDownTime)
                                    return true
                                }
                                MotionEvent.ACTION_MOVE -> {
                                    val now = SystemClock.uptimeMillis()
                                    if (now - lastMoveSentMs >= 32L) {
                                        lastMoveSentMs = now
                                        onInteractiveTouch(item, rt, "move", rx, ry, activeDownTime)
                                    }
                                    return true
                                }
                                MotionEvent.ACTION_UP -> {
                                    v.parent?.requestDisallowInterceptTouchEvent(false)
                                    onInteractiveTouch(item, rt, "up", rx, ry, activeDownTime)
                                    return true
                                }
                                MotionEvent.ACTION_CANCEL -> {
                                    v.parent?.requestDisallowInterceptTouchEvent(false)
                                    onInteractiveTouch(item, rt, "up", rx, ry, activeDownTime)
                                    return true
                                }
                            }
                            return false
                        }
                    })
                } else {
                    framePreviewContainer.setOnTouchListener(null)
                    framePreviewContainer.setOnClickListener {
                        if (item.isRunning) {
                            onFocusInstance(item)
                        }
                    }
                }
            }
        }
    }

    private fun bindPreviewFrameOnly(
        holder: InstanceViewHolder,
        item: InstanceConfig,
        rt: InstanceRuntime
    ) {
        with(holder.binding) {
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
                    if (rt.displayId > 0) "${rt.statusNote}\n(VD #${rt.displayId})" else rt.statusNote
                } else {
                    "Stopped"
                }
            }
        }
    }

    private fun bindMetricsAndStateOnly(
        holder: InstanceViewHolder,
        item: InstanceConfig,
        rt: InstanceRuntime
    ) {
        val targetSummary = RobloxLinkParser.parse(item.placeIdOrLink).displaySummary
        val pkgShort = item.packageName.substringAfterLast('.')
        val vdSuffix = if (item.isRunning && rt.displayId > 0) " • VD #${rt.displayId}" else ""

        with(holder.binding) {
            tvPackageAndTarget.text = "$pkgShort • $targetSummary$vdSuffix"
            val capLabel = if (item.performanceProfile == PerformanceProfile.OFF) "OFF" else "${item.cpuCapPercent}%"
            val liveCpu = if (item.isRunning) " (CPU ${rt.cpuPercent}%)" else ""
            tvMetricsLine.text = "Cap $capLabel$liveCpu • Rejoin ${if (item.autoRejoin) "ON (${rt.rejoinCount})" else "OFF"} • AFK ${if (item.autoTapEnabled) "${item.tapIntervalSec}s" else "OFF"}"

            val effectiveState = if (!item.isRunning) InstanceState.STOPPED else rt.state
            tvStatePill.text = "● ${effectiveState.label}"
            tvStatePill.setTextColor(
                when (effectiveState) {
                    InstanceState.IN_GAME -> Color.parseColor("#34D399")
                    InstanceState.STARTING, InstanceState.REJOINING, InstanceState.QUEUED -> Color.parseColor("#38BDF8")
                    InstanceState.ERROR -> Color.parseColor("#F87171")
                    InstanceState.STOPPED -> Color.parseColor("#94A3B8")
                }
            )
        }
    }

    fun updateData(newItems: List<InstanceConfig>, newMode: LiveViewMode = viewMode) {
        items = newItems
        viewMode = newMode
        notifyDataSetChanged()
    }

    fun notifyFrameAt(index: Int) {
        if (index in items.indices) {
            notifyItemChanged(index, PAYLOAD_FRAME)
        }
    }

    fun getCurrentItems(): List<InstanceConfig> = items

    companion object {
        const val PAYLOAD_FRAME = "FRAME"
        const val PAYLOAD_METRICS = "METRICS"
    }
}
