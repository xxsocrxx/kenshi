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
import com.kenshi.multimanager.model.TapPoint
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
    private val onOpenIntervalDialog: (InstanceConfig) -> Unit,
    private val onRotateInstance: (InstanceConfig) -> Unit,
    private val onOpenFullControl: (InstanceConfig) -> Unit,
    private val onFocusInstance: (InstanceConfig) -> Unit,
    private val onTestTap: (InstanceConfig) -> Unit,
    private val onTapMoved: (InstanceConfig, TapPoint) -> Unit,
    private val onInteractiveTouch: (InstanceConfig, InstanceRuntime, String, Float, Float, Long) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var focusPreviewMaxHeightPx: Int = 0
    private val lastPulseSeenMap = HashMap<String, Long>()

    fun setFocusPreviewMaxHeight(maxPx: Int) {
        if (focusPreviewMaxHeightPx != maxPx) {
            focusPreviewMaxHeightPx = maxPx
            if (viewMode == LiveViewMode.FOCUS && items.isNotEmpty()) {
                notifyDataSetChanged()
            }
        }
    }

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
                val targetMaxH = if (focusPreviewMaxHeightPx > 0) focusPreviewMaxHeightPx else (240 * density).toInt()
                framePreviewContainer.setMaxHeightPx(targetMaxH)
                layoutGridDetails.visibility = View.VISIBLE
                layoutFocusControls.visibility = View.VISIBLE
                holder.itemView.setOnClickListener(null)

                btnFocusStartStop.text = if (item.isRunning) "Stop" else "Jalankan"
                btnFocusStartStop.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (item.isRunning) "#991B1B" else "#4F46E5")
                )
                btnFocusStartStop.setOnClickListener { onToggleStart(item) }

                btnFocusRejoin.setOnClickListener { onRejoin(item) }

                val portraitNow = rt.isPortrait || rt.frameHeight > rt.frameWidth
                btnFocusRotate.text = if (portraitNow) "Putar: Tegak" else "Putar: Miring"
                btnFocusRotate.setOnClickListener { onRotateInstance(item) }

                btnFocusFullControl.setOnClickListener { onOpenFullControl(item) }

                btnFocusToggleTap.text = if (item.autoTapEnabled) "Auto-Tap: AKTIF" else "Auto-Tap: MATI"
                btnFocusToggleTap.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (item.autoTapEnabled) "#10B981" else "#475569")
                )
                btnFocusToggleTap.setOnClickListener {
                    onToggleAutoTapLive(item, !item.autoTapEnabled)
                }

                btnFocusTapInterval.text = "Jeda: ${item.tapIntervalSec} dtk"
                btnFocusTapInterval.setOnClickListener { onOpenIntervalDialog(item) }

                btnFocusTestTap.setOnClickListener {
                    tapTargetOverlay.triggerTapPulse()
                    onTestTap(item)
                }

                if (item.autoTapEnabled) {
                    tapTargetOverlay.visibility = View.VISIBLE
                    tapTargetOverlay.isTapActive = item.isRunning
                    tapTargetOverlay.setTarget(item.tapPoints.firstOrNull() ?: TapPoint(0.50f, 0.50f))
                    tapTargetOverlay.onTargetMoved = { pt -> onTapMoved(item, pt) }
                } else {
                    tapTargetOverlay.visibility = View.GONE
                    tapTargetOverlay.onTargetMoved = null
                }
            } else {
                framePreviewContainer.setMaxHeightPx(0)
                layoutFocusControls.visibility = View.GONE
                tapTargetOverlay.visibility = View.GONE
                tapTargetOverlay.onTargetMoved = null
                layoutGridDetails.visibility = if (viewMode == LiveViewMode.WALL) View.GONE else View.VISIBLE
                holder.itemView.setOnClickListener { onFocusInstance(item) }
            }

            bindCardMetricsOnly(holder, item, rt)
            bindCardPreviewOnly(holder, item, rt)

            tvFocusTouchHint.visibility =
                if (viewMode == LiveViewMode.FOCUS && item.isRunning && rt.displayId > 0) View.VISIBLE else View.GONE
            tvFocusTouchHint.text = if (item.autoTapEnabled) {
                "Geser lingkaran biru ke tombol game"
            } else {
                "Sentuh & geser layar game langsung"
            }

            if (viewMode == LiveViewMode.FOCUS && item.isRunning) {
                ivLivePreview.setOnTouchListener(object : View.OnTouchListener {
                    private var activeDownTime = 0L
                    private var lastMoveSentMs = 0L

                    override fun onTouch(v: View, event: MotionEvent): Boolean {
                        if (v.width <= 0 || v.height <= 0) return false
                        val rx = (event.x / v.width.toFloat()).coerceIn(0.005f, 0.995f)
                        val ry = (event.y / v.height.toFloat()).coerceIn(0.005f, 0.995f)
                        SessionRuntimeState.markUserTouched(item.id)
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
            if (SessionRuntimeState.ecoPreviewPaused && viewMode != LiveViewMode.FOCUS) {
                framePreviewContainer.setAspectRatio(rt.frameWidth, rt.frameHeight)
                ivLivePreview.setImageDrawable(null)
                ivLivePreview.visibility = View.GONE
                tvPreviewFallback.visibility = View.VISIBLE
                tvPreviewFallback.text = if (item.isRunning) {
                    "Mode Hemat Layar Aktif\n(${stateLabel(rt.state)} • CPU ${rt.cpuPercent}%)"
                } else {
                    "Berhenti"
                }
                return
            }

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
                    if (rt.displayId > 0) "${stateLabel(rt.state)} • CPU ${rt.cpuPercent}%" else stateLabel(rt.state)
                } else {
                    "Berhenti"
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
            tvAutoTappingBadge.visibility =
                if (item.isRunning && item.autoTapEnabled) View.VISIBLE else View.GONE
            if (item.isRunning && item.autoTapEnabled) {
                tvAutoTappingBadge.text = if (rt.nextTapInSec > 0) {
                    "AUTO TAP (#${rt.tapCount} • ${rt.nextTapInSec}d)"
                } else {
                    "AUTO TAP (#${rt.tapCount})"
                }
            }

            if (viewMode == LiveViewMode.FOCUS && item.autoTapEnabled) {
                tapTargetOverlay.isTapActive = item.isRunning
                tapTargetOverlay.setTarget(item.tapPoints.firstOrNull() ?: TapPoint(0.50f, 0.50f))
                val lastSeen = lastPulseSeenMap[item.id] ?: 0L
                if (rt.lastAutoTapAtMs > lastSeen) {
                    lastPulseSeenMap[item.id] = rt.lastAutoTapAtMs
                    tapTargetOverlay.triggerTapPulse()
                }
            }

            tvAccountTitle.text = if (viewMode == LiveViewMode.WALL && username.isNotBlank()) {
                "@$username"
            } else {
                item.accountLabel
            }

            tvStatePill.text = stateLabel(effectiveState)
            tvStatePill.setTextColor(stateColor(effectiveState))

            if (viewMode != LiveViewMode.WALL) {
                tvUsernameAndTarget.text = "$userLabel • $targetSummary"
                val ramGb = rt.ramUsedMb / 1024f
                val ramCapLabel = if (item.performanceProfile == PerformanceProfile.OFF || item.ramLimitMb <= 0) {
                    "Tanpa Limit"
                } else {
                    String.format(Locale.US, "%.1fG", item.ramLimitMb / 1024f)
                }
                val cpuCapLabel = if (item.performanceProfile == PerformanceProfile.OFF) {
                    "Max"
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
                    "RAM %.2f/%s • CPU %d%%/%s • %dm",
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
        val userLabel = if (username.isNotBlank()) "@$username" else "belum terdeteksi"
        val effectiveState = if (!item.isRunning) InstanceState.STOPPED else rt.state

        with(holder.binding) {
            tvListTitle.text = item.accountLabel
            tvListSubtitle.text = "$userLabel • ${item.packageName.substringAfterLast('.')} • $targetSummary"
            tvListStatePill.text = stateLabel(effectiveState)
            tvListStatePill.setTextColor(stateColor(effectiveState))

            val ramGb = rt.ramUsedMb / 1024f
            val ramCap = if (item.performanceProfile == PerformanceProfile.OFF || item.ramLimitMb <= 0) {
                "Off"
            } else {
                String.format(Locale.US, "%.1fG", item.ramLimitMb / 1024f)
            }
            val cpuCap = if (item.performanceProfile == PerformanceProfile.OFF) "Off" else "${item.cpuCapPercent}%"
            tvListMetrics.text = String.format(
                Locale.US,
                "RAM %.2f/%s • CPU %d%%/%s • Rejoin %s (%d)",
                ramGb,
                ramCap,
                rt.cpuPercent,
                cpuCap,
                if (item.autoRejoin) "Aktif" else "Mati",
                rt.rejoinCount
            )

            btnListStartStop.text = if (item.isRunning) "Stop" else "Jalankan"
            btnListStartStop.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (item.isRunning) "#991B1B" else "#4F46E5")
            )
            btnListStartStop.setOnClickListener { onToggleStart(item) }
            btnListRejoin.setOnClickListener { onRejoin(item) }
            btnListZoom.setOnClickListener { onOpenFullControl(item) }
            btnListJump.setOnClickListener { onJumpMain(item) }
            btnListEdit.setOnClickListener { onConfigure(item) }
        }
    }

    private fun stateLabel(state: InstanceState): String = when (state) {
        InstanceState.STOPPED -> "Berhenti"
        InstanceState.QUEUED -> "Antre"
        InstanceState.STARTING -> "Membuka"
        InstanceState.JOINING -> "Masuk"
        InstanceState.IN_GAME -> "Di Game"
        InstanceState.TELEPORTING -> "Teleport"
        InstanceState.DISCONNECTED -> "Terputus"
        InstanceState.REJOINING -> "Rejoin"
        InstanceState.ERROR -> "Error"
    }

    private fun stateColor(state: InstanceState): Int = when (state) {
        InstanceState.IN_GAME -> Color.parseColor("#34D399")
        InstanceState.STARTING, InstanceState.JOINING, InstanceState.REJOINING,
        InstanceState.TELEPORTING, InstanceState.QUEUED -> Color.parseColor("#38BDF8")
        InstanceState.DISCONNECTED, InstanceState.ERROR -> Color.parseColor("#F87171")
        InstanceState.STOPPED -> Color.parseColor("#94A3B8")
    }

    fun updateData(newItems: List<InstanceConfig>, newMode: LiveViewMode = viewMode) {
        items = newItems
        viewMode = newMode
        notifyDataSetChanged()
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
