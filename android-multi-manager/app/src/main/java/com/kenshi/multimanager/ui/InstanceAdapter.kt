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
import com.kenshi.multimanager.databinding.ItemInstanceListBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.util.RobloxLinkParser
import java.util.Locale

class InstanceAdapter(
    private var items: List<InstanceConfig>,
    private var viewMode: LiveViewMode,
    private val onToggleStart: (InstanceConfig) -> Unit,
    private val onRejoin: (InstanceConfig) -> Unit,
    private val onJumpMain: (InstanceConfig) -> Unit,
    private val onConfigure: (InstanceConfig) -> Unit,
    private val onToggleAutoTapLive: (InstanceConfig, Boolean) -> Unit,
    private val onRotateInstance: (InstanceConfig) -> Unit,
    private val onOpenZoom: (InstanceConfig) -> Unit,
    private val onFocusInstance: (InstanceConfig) -> Unit,
    private val onInteractiveTouch: (InstanceConfig, InstanceRuntime, String, Float, Float, Long) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    inner class CardViewHolder(val binding: ItemInstanceBinding) : RecyclerView.ViewHolder(binding.root)
    inner class ListViewHolder(val binding: ItemInstanceListBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int): Int =
        if (viewMode == LiveViewMode.LIST) VIEW_TYPE_LIST else VIEW_TYPE_CARD

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_LIST) {
            ListViewHolder(ItemInstanceListBinding.inflate(inflater, parent, false))
        } else {
            CardViewHolder(ItemInstanceBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val item = items[position]
        val rt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)
        if (holder is CardViewHolder) {
            if (payloads.contains(PAYLOAD_FRAME)) {
                bindCardPreviewOnly(holder, item, rt)
            }
            if (payloads.contains(PAYLOAD_METRICS)) {
                bindCardMetricsOnly(holder, item, rt)
            }
        } else if (holder is ListViewHolder && payloads.contains(PAYLOAD_METRICS)) {
            bindListRow(holder, item, rt)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = items[position]
        val rt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)
        if (holder is ListViewHolder) {
            bindListRow(holder, item, rt)
        } else if (holder is CardViewHolder) {
            bindCardView(holder, item, rt)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindCardView(holder: CardViewHolder, item: InstanceConfig, rt: InstanceRuntime) {
        with(holder.binding) {
            val density = framePreviewContainer.resources.displayMetrics.density
            if (viewMode == LiveViewMode.FOCUS) {
                framePreviewContainer.setMaxHeightPx((290 * density).toInt())
                layoutGridDetails.visibility = View.VISIBLE
                rowFocusControls.visibility = View.VISIBLE
                holder.itemView.setOnClickListener(null)

                btnFocusStartStop.text = if (item.isRunning) "Stop" else "Start"
                btnFocusStartStop.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (item.isRunning) "#991B1B" else "#4F46E5")
                )
                btnFocusStartStop.setOnClickListener { onToggleStart(item) }
                btnFocusRejoin.setOnClickListener { onRejoin(item) }
                btnFocusToggleTap.text = if (item.autoTapEnabled) "⚡ Tap ON" else "⚡ Tap OFF"
                btnFocusToggleTap.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (item.autoTapEnabled) "#10B981" else "#475569")
                )
                btnFocusToggleTap.setOnClickListener {
                    onToggleAutoTapLive(item, !item.autoTapEnabled)
                }
                btnFocusRotate.setOnClickListener { onRotateInstance(item) }
                btnFocusZoom.setOnClickListener { onOpenZoom(item) }
            } else {
                framePreviewContainer.setMaxHeightPx(0)
                rowFocusControls.visibility = View.GONE
                layoutGridDetails.visibility = if (viewMode == LiveViewMode.WALL) View.GONE else View.VISIBLE
                holder.itemView.setOnClickListener { onFocusInstance(item) }
            }

            bindCardMetricsOnly(holder, item, rt)
            bindCardPreviewOnly(holder, item, rt)

            tvAutoTappingBadge.visibility =
                if (item.isRunning && item.autoTapEnabled) View.VISIBLE else View.GONE

            tvFocusTouchHint.visibility =
                if (viewMode == LiveViewMode.FOCUS && item.isRunning && rt.displayId > 0) View.VISIBLE else View.GONE

            if (viewMode == LiveViewMode.FOCUS && item.isRunning) {
                ivLivePreview.setOnTouchListener(object : View.OnTouchListener {
                    private var activeDownTime = 0L
                    private var lastMoveSentMs = 0L

                    override fun onTouch(v: View, event: MotionEvent): Boolean {
                        if (v.width <= 0 || v.height <= 0) return false
                        SessionRuntimeState.markUserTouched(item.id)
                        val rx = (event.x / v.width.toFloat()).coerceIn(0.005f, 0.995f)
                        val ry = (event.y / v.height.toFloat()).coerceIn(0.005f, 0.995f)
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                                activeDownTime = SystemClock.uptimeMillis()
                                onInteractiveTouch(item, rt, "down", rx, ry, activeDownTime)
                                return true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                val now = SystemClock.uptimeMillis()
                                if (now - lastMoveSentMs >= 28L) {
                                    lastMoveSentMs = now
                                    onInteractiveTouch(item, rt, "move", rx, ry, activeDownTime)
                                }
                                return true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                v.parent?.requestDisallowInterceptTouchEvent(false)
                                onInteractiveTouch(item, rt, "up", rx, ry, activeDownTime)
                                return true
                            }
                        }
                        return false
                    }
                })
            } else {
                ivLivePreview.setOnTouchListener(null)
            }
        }
    }

    private fun bindCardPreviewOnly(holder: CardViewHolder, item: InstanceConfig, rt: InstanceRuntime) {
        with(holder.binding) {
            val bmp = if (item.isRunning) rt.latestFrame else null
            if (bmp != null && !bmp.isRecycled) {
                framePreviewContainer.setAspectRatio(bmp.width, bmp.height)
                ivLivePreview.setImageBitmap(bmp)
                ivLivePreview.visibility = View.VISIBLE
                tvPreviewFallback.visibility = View.GONE
            } else {
                framePreviewContainer.setAspectRatio(rt.frameWidth, rt.frameHeight)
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

    private fun bindCardMetricsOnly(holder: CardViewHolder, item: InstanceConfig, rt: InstanceRuntime) {
        val targetSummary = RobloxLinkParser.parse(item.placeIdOrLink).displaySummary
        val username = item.robloxUsername.ifBlank { rt.detectedUsername }
        val userLabel = if (username.isNotBlank()) "@$username" else item.packageName.substringAfterLast('.')
        val effectiveState = if (!item.isRunning) InstanceState.STOPPED else rt.state

        with(holder.binding) {
            tvAccountTitle.text = if (viewMode == LiveViewMode.WALL && username.isNotBlank()) {
                "@$username"
            } else {
                item.accountLabel
            }

            tvStatePill.text = "● ${effectiveState.label}"
            tvStatePill.setTextColor(stateColor(effectiveState))

            if (viewMode != LiveViewMode.WALL) {
                tvUsernameAndTarget.text = "$userLabel • $targetSummary"
                val ramGb = rt.ramUsedMb / 1024f
                val ramCapLabel = if (item.performanceProfile == PerformanceProfile.OFF || item.ramLimitMb <= 0) {
                    "∞"
                } else {
                    String.format(Locale.US, "%.1fG", item.ramLimitMb / 1024f)
                }
                val cpuCapLabel = if (item.performanceProfile == PerformanceProfile.OFF) {
                    "∞"
                } else {
                    "${item.cpuCapPercent}%"
                }
                val upMin = if (item.isRunning && item.startedAtEpochMs > 0L) {
                    ((System.currentTimeMillis() - item.startedAtEpochMs) / 60_000L).coerceAtLeast(0L)
                } else {
                    0L
                }
                tvMetricsLine.text = String.format(
                    Locale.US,
                    "RAM %.2f/%s • CPU %d%%/%s • Up %dm",
                    ramGb,
                    ramCapLabel,
                    rt.cpuPercent,
                    cpuCapLabel,
                    upMin
                )
            }
        }
    }

    private fun bindListRow(holder: ListViewHolder, item: InstanceConfig, rt: InstanceRuntime) {
        val targetSummary = RobloxLinkParser.parse(item.placeIdOrLink).displaySummary
        val username = item.robloxUsername.ifBlank { rt.detectedUsername }
        val userLabel = if (username.isNotBlank()) "@$username" else "not detected"
        val effectiveState = if (!item.isRunning) InstanceState.STOPPED else rt.state

        with(holder.binding) {
            tvListTitle.text = item.accountLabel
            tvListSubtitle.text = "$userLabel • ${item.packageName.substringAfterLast('.')} • $targetSummary"
            tvListStatePill.text = "● ${effectiveState.label}"
            tvListStatePill.setTextColor(stateColor(effectiveState))

            val ramGb = rt.ramUsedMb / 1024f
            val ramCap = if (item.performanceProfile == PerformanceProfile.OFF || item.ramLimitMb <= 0) {
                "OFF"
            } else {
                String.format(Locale.US, "%.1fG", item.ramLimitMb / 1024f)
            }
            val cpuCap = if (item.performanceProfile == PerformanceProfile.OFF) "OFF" else "${item.cpuCapPercent}%"
            tvListMetrics.text = String.format(
                Locale.US,
                "RAM %.2f/%s • CPU %d%%/%s • Rejoin %s (%d)",
                ramGb,
                ramCap,
                rt.cpuPercent,
                cpuCap,
                if (item.autoRejoin) "ON" else "OFF",
                rt.rejoinCount
            )

            UiSwitchStyler.style(swListAutoTap)
            swListAutoTap.setOnCheckedChangeListener(null)
            swListAutoTap.isChecked = item.autoTapEnabled
            swListAutoTap.setOnCheckedChangeListener { _, isChecked ->
                onToggleAutoTapLive(item, isChecked)
            }

            btnListStartStop.text = if (item.isRunning) "Stop" else "Start"
            btnListStartStop.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (item.isRunning) "#991B1B" else "#4F46E5")
            )
            btnListStartStop.setOnClickListener { onToggleStart(item) }
            btnListRejoin.setOnClickListener { onRejoin(item) }
            btnListZoom.setOnClickListener { onOpenZoom(item) }
            btnListJump.setOnClickListener { onJumpMain(item) }
            btnListEdit.setOnClickListener { onConfigure(item) }
        }
    }

    private fun stateColor(state: InstanceState): Int = when (state) {
        InstanceState.IN_GAME -> Color.parseColor("#34D399")
        InstanceState.STARTING, InstanceState.REJOINING, InstanceState.QUEUED -> Color.parseColor("#38BDF8")
        InstanceState.ERROR -> Color.parseColor("#F87171")
        InstanceState.STOPPED -> Color.parseColor("#94A3B8")
    }

    fun updateData(newItems: List<InstanceConfig>, newMode: LiveViewMode = viewMode) {
        val modeChanged = viewMode != newMode
        items = newItems
        viewMode = newMode
        if (modeChanged || items.isEmpty()) {
            notifyDataSetChanged()
        } else {
            notifyDataSetChanged()
        }
    }

    fun notifyFrameAt(index: Int) {
        if (index in items.indices && viewMode != LiveViewMode.LIST) {
            notifyItemChanged(index, PAYLOAD_FRAME)
        }
    }

    fun getCurrentItems(): List<InstanceConfig> = items

    companion object {
        private const val VIEW_TYPE_CARD = 0
        private const val VIEW_TYPE_LIST = 1
        const val PAYLOAD_FRAME = "FRAME"
        const val PAYLOAD_METRICS = "METRICS"
    }
}
