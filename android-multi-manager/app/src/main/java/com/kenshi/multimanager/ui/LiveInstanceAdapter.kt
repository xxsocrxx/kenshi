package com.kenshi.multimanager.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.databinding.ItemLiveCardBinding
import com.kenshi.multimanager.databinding.ItemLiveListBinding
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.root.DisplaySurfaceBridge
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.util.RobloxLinkParser
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Hardware GPU TextureView adapter for Grid, Wall, and List live views (Zero-JPEG direct Surface handoff).
 */
class LiveInstanceAdapter(
    private var items: List<InstanceConfig>,
    private var viewMode: LiveViewMode,
    private val onSelectFocus: (InstanceConfig) -> Unit,
    private val onToggleStartStop: (InstanceConfig) -> Unit,
    private val onOpenOptions: (InstanceConfig) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var idleDrawPaused: Boolean = false
    private val activeHolderSurfaces = ConcurrentHashMap<String, Surface>()

    inner class CardVH(val binding: ItemLiveCardBinding) : RecyclerView.ViewHolder(binding.root) {
        var boundInstanceId: String? = null
        var activeSurface: Surface? = null
    }

    inner class ListVH(val binding: ItemLiveListBinding) : RecyclerView.ViewHolder(binding.root) {
        var boundInstanceId: String? = null
        var activeSurface: Surface? = null
    }

    override fun getItemViewType(position: Int): Int =
        if (viewMode == LiveViewMode.LIST) VIEW_LIST else VIEW_CARD

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_LIST) {
            ListVH(ItemLiveListBinding.inflate(inflater, parent, false))
        } else {
            CardVH(ItemLiveCardBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = items[position]
        val rt = SessionRuntimeState.runtimeById[item.id] ?: InstanceRuntime(item.id)
        if (holder is ListVH) {
            bindList(holder, item, rt)
        } else if (holder is CardVH) {
            bindCard(holder, item, rt)
        }
    }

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
        if (holder is CardVH) {
            bindCardMetricsAndState(holder, item, rt)
        } else if (holder is ListVH) {
            bindListMetricsAndState(holder, item, rt)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is CardVH -> detachHolderSurface(holder.boundInstanceId, holder.activeSurface).also {
                holder.activeSurface = null
                holder.boundInstanceId = null
            }
            is ListVH -> detachHolderSurface(holder.boundInstanceId, holder.activeSurface).also {
                holder.activeSurface = null
                holder.boundInstanceId = null
            }
        }
        super.onViewRecycled(holder)
    }

    private fun detachHolderSurface(instanceId: String?, surface: Surface?) {
        if (!instanceId.isNullOrBlank()) {
            activeHolderSurfaces.remove(instanceId)
            DisplaySurfaceBridge.detachSurface(instanceId)
        }
        runCatching { surface?.release() }
    }

    fun detachAllSurfaces() {
        for (id in activeHolderSurfaces.keys.toList()) {
            val s = activeHolderSurfaces.remove(id)
            DisplaySurfaceBridge.detachSurface(id)
            runCatching { s?.release() }
        }
    }

    fun reattachVisibleSurfaces() {
        for ((id, surf) in activeHolderSurfaces) {
            if (surf.isValid && !idleDrawPaused) {
                DisplaySurfaceBridge.attachSurface(id, surf)
            }
        }
    }

    fun setIdleDrawPaused(paused: Boolean) {
        if (idleDrawPaused != paused) {
            idleDrawPaused = paused
            if (paused) {
                detachAllSurfaces()
            }
            notifyDataSetChanged()
        }
    }

    fun updateData(newItems: List<InstanceConfig>, mode: LiveViewMode) {
        val modeChanged = this.viewMode != mode
        this.viewMode = mode
        this.items = newItems.toList()
        if (modeChanged) {
            detachAllSurfaces()
            notifyDataSetChanged()
        } else {
            notifyDataSetChanged()
        }
    }

    fun refreshMetricsOnly(newItems: List<InstanceConfig>) {
        if (newItems.size != items.size || newItems.map { it.id } != items.map { it.id }) {
            items = newItems.toList()
            notifyDataSetChanged()
            return
        }
        items = newItems.toList()
        notifyItemRangeChanged(0, items.size, PAYLOAD_METRICS)
    }

    private fun bindCard(holder: CardVH, item: InstanceConfig, rt: InstanceRuntime) {
        with(holder.binding) {
            holder.itemView.setOnClickListener { onSelectFocus(item) }
            layoutCardDetails.visibility = if (viewMode == LiveViewMode.WALL) View.GONE else View.VISIBLE

            val prevId = holder.boundInstanceId
            if (prevId != null && prevId != item.id) {
                detachHolderSurface(prevId, holder.activeSurface)
                holder.activeSurface = null
            }
            holder.boundInstanceId = item.id

            bindTextureView(
                textureView = tvLiveSurface,
                instanceId = item.id,
                shouldRender = item.isRunning && rt.displayId > 0 && !idleDrawPaused,
                currentSurfaceGetter = { holder.activeSurface },
                currentSurfaceSetter = { holder.activeSurface = it }
            )
            bindCardMetricsAndState(holder, item, rt)
        }
    }

    private fun bindCardMetricsAndState(holder: CardVH, item: InstanceConfig, rt: InstanceRuntime) {
        with(holder.binding) {
            val shouldDraw = item.isRunning && rt.displayId > 0 && !idleDrawPaused
            frameLiveAspect.setAspectRatio(rt.frameWidth.coerceAtLeast(320), rt.frameHeight.coerceAtLeast(180))

            if (shouldDraw) {
                tvLiveSurface.visibility = View.VISIBLE
                tvLiveFallback.visibility = View.GONE
                val st = tvLiveSurface.surfaceTexture
                if (st != null && holder.activeSurface == null) {
                    val surf = Surface(st)
                    holder.activeSurface = surf
                    activeHolderSurfaces[item.id] = surf
                    DisplaySurfaceBridge.attachSurface(item.id, surf)
                }
            } else {
                tvLiveSurface.visibility = View.INVISIBLE
                tvLiveFallback.visibility = View.VISIBLE
                tvLiveFallback.text = when {
                    !item.isRunning -> "Stopped"
                    idleDrawPaused -> "Eco Paused\n${rt.state.label}"
                    else -> rt.statusNote
                }
            }

            if (item.isRunning && item.autoTapEnabled) {
                tvCardAutoTapBadge.visibility = View.VISIBLE
                tvCardAutoTapBadge.text = if (rt.nextTapInSec > 0) "Auto-tap • ${rt.nextTapInSec}s" else "Auto-tap"
            } else {
                tvCardAutoTapBadge.visibility = View.GONE
            }

            val effectiveState = if (!item.isRunning) InstanceState.STOPPED else rt.state
            tvCardTitle.text = item.accountLabel
            tvCardState.text = effectiveState.label
            tvCardState.setTextColor(stateColor(effectiveState))

            if (viewMode != LiveViewMode.WALL) {
                val user = item.robloxUsername.ifBlank { rt.detectedUsername }
                val userPart = if (user.isNotBlank()) "@$user" else item.packageName.substringAfterLast('.')
                val targetPart = item.gameName.ifBlank { RobloxLinkParser.parse(item.placeIdOrLink).displaySummary }
                tvCardSub.text = "$userPart • $targetPart"
                val ramGb = rt.ramUsedMb / 1024f
                val upMin = if (item.isRunning && item.startedAtEpochMs > 0L) {
                    ((System.currentTimeMillis() - item.startedAtEpochMs) / 60_000L).coerceAtLeast(0L)
                } else {
                    0L
                }
                tvCardMetrics.text = String.format(
                    Locale.US,
                    "RAM %.2fG • CPU %d%% • FPS %d • Up %dm",
                    ramGb,
                    rt.cpuPercent,
                    rt.fps,
                    upMin
                )
            }
        }
    }

    private fun bindList(holder: ListVH, item: InstanceConfig, rt: InstanceRuntime) {
        with(holder.binding) {
            holder.itemView.setOnClickListener { onSelectFocus(item) }
            btnListLiveStartStop.setOnClickListener { onToggleStartStop(item) }
            btnListLiveConfig.setOnClickListener { onOpenOptions(item) }

            val prevId = holder.boundInstanceId
            if (prevId != null && prevId != item.id) {
                detachHolderSurface(prevId, holder.activeSurface)
                holder.activeSurface = null
            }
            holder.boundInstanceId = item.id

            bindTextureView(
                textureView = tvListSurface,
                instanceId = item.id,
                shouldRender = item.isRunning && rt.displayId > 0 && !idleDrawPaused,
                currentSurfaceGetter = { holder.activeSurface },
                currentSurfaceSetter = { holder.activeSurface = it }
            )
            bindListMetricsAndState(holder, item, rt)
        }
    }

    private fun bindListMetricsAndState(holder: ListVH, item: InstanceConfig, rt: InstanceRuntime) {
        with(holder.binding) {
            val shouldDraw = item.isRunning && rt.displayId > 0 && !idleDrawPaused
            if (shouldDraw) {
                tvListSurface.visibility = View.VISIBLE
                tvListFallback.visibility = View.GONE
                val st = tvListSurface.surfaceTexture
                if (st != null && holder.activeSurface == null) {
                    val surf = Surface(st)
                    holder.activeSurface = surf
                    activeHolderSurfaces[item.id] = surf
                    DisplaySurfaceBridge.attachSurface(item.id, surf)
                }
            } else {
                tvListSurface.visibility = View.INVISIBLE
                tvListFallback.visibility = View.VISIBLE
                tvListFallback.text = if (!item.isRunning) "OFF" else if (idleDrawPaused) "ECO" else "..."
            }

            val effectiveState = if (!item.isRunning) InstanceState.STOPPED else rt.state
            tvListLiveTitle.text = item.accountLabel
            tvListLiveState.text = effectiveState.label
            tvListLiveState.setTextColor(stateColor(effectiveState))

            val user = item.robloxUsername.ifBlank { rt.detectedUsername }
            val userPart = if (user.isNotBlank()) "@$user" else "User ${item.userId}"
            val targetPart = item.gameName.ifBlank { RobloxLinkParser.parse(item.placeIdOrLink).displaySummary }
            tvListLiveSub.text = "$userPart • $targetPart"

            val ramStr = if (rt.ramUsedMb in 1..999) "${rt.ramUsedMb} MB" else String.format(Locale.US, "%.2f GB", rt.ramUsedMb / 1024f)
            val upMin = if (item.isRunning && item.startedAtEpochMs > 0L) {
                ((System.currentTimeMillis() - item.startedAtEpochMs) / 60_000L).coerceAtLeast(0L)
            } else {
                0L
            }
            tvListLiveMetrics.text = "RAM $ramStr • CPU ${rt.cpuPercent}% • FPS ${rt.fps} • Up ${upMin}m • Rejoins ${item.rejoinCount}"

            btnListLiveStartStop.text = if (item.isRunning) "Stop" else "Start"
            btnListLiveStartStop.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (item.isRunning) "#991B1B" else "#0891B2")
            )
        }
    }

    private fun bindTextureView(
        textureView: TextureView,
        instanceId: String,
        shouldRender: Boolean,
        currentSurfaceGetter: () -> Surface?,
        currentSurfaceSetter: (Surface?) -> Unit
    ) {
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (shouldRender) {
                    val s = Surface(surface)
                    currentSurfaceSetter(s)
                    activeHolderSurfaces[instanceId] = s
                    DisplaySurfaceBridge.attachSurface(instanceId, s)
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                val old = currentSurfaceGetter()
                currentSurfaceSetter(null)
                detachHolderSurface(instanceId, old)
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                DisplaySurfaceBridge.recordUiFrame(instanceId)
            }
        }
    }

    private fun stateColor(state: InstanceState): Int = when (state) {
        InstanceState.IN_GAME -> Color.parseColor("#10B981")
        InstanceState.STARTING, InstanceState.JOINING, InstanceState.REJOINING, InstanceState.QUEUED -> Color.parseColor("#38BDF8")
        InstanceState.ON_HOME -> Color.parseColor("#A78BFA")
        InstanceState.TELEPORTING -> Color.parseColor("#F59E0B")
        InstanceState.DISCONNECTED, InstanceState.ERROR, InstanceState.UPDATE_REQUIRED -> Color.parseColor("#EF4444")
        InstanceState.STOPPED -> Color.parseColor("#64748B")
    }

    companion object {
        private const val VIEW_CARD = 0
        private const val VIEW_LIST = 1
        private const val PAYLOAD_METRICS = "metrics"
    }
}
