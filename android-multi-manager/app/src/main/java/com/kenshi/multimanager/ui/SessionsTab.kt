package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.model.LiveViewMode
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.root.DisplaySurfaceBridge
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionHost
import com.kenshi.multimanager.service.SessionRuntimeState
import java.util.Locale

class SessionsTab(
    private val host: MainActivity,
    private val core: KenshiCore,
    private val kit: UiKit
) {

    private var mode: LiveViewMode = LiveViewMode.GRID
    private var focusedId: String? = null
    private var showDetails = true

    private lateinit var root: LinearLayout
    private lateinit var tvCounter: TextView
    private lateinit var body: FrameLayout
    private var adapter: LiveInstanceAdapter? = null
    private var recycler: RecyclerView? = null

    // Focus widgets
    private var focusTexture: TextureView? = null
    private var focusSurface: Surface? = null
    private var focusAttachedId: String? = null
    private var focusAspect: AspectRatioFrameLayout? = null
    private var focusOverlay: TapTargetOverlayView? = null
    private var focusDetailsHost: LinearLayout? = null
    private var focusFallback: TextView? = null

    fun build(): View {
        root = kit.vbox()
        root.setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(10))

        val header = kit.hbox()
        val titleCol = kit.vbox()
        titleCol.addView(kit.title("Sessions"))
        tvCounter = kit.muted("", 12f).apply { setPadding(0, kit.dp(3), 0, 0) }
        titleCol.addView(tvCounter)
        header.addView(titleCol, kit.lp(0, kit.wrap(), 1f))

        val gap = kit.dp(8)
        header.addView(kit.button("\u21BB", 1) {
            SessionHost.dispatchAction(host, SessionHost.ACTION_REJOIN_ALL)
        }, kit.lp(kit.wrap(), kit.wrap()).apply { marginEnd = gap })
        header.addView(kit.button("\u25A0", 1) {
            SessionHost.dispatchAction(host, SessionHost.ACTION_STOP_ALL)
        }, kit.lp(kit.wrap(), kit.wrap()).apply { marginEnd = gap })
        header.addView(kit.button("\u25B6  Start accounts", 0) { showStartAccounts() })
        root.addView(header)

        val modeRow = kit.hbox().apply { setPadding(0, kit.dp(12), 0, kit.dp(10)) }
        val labels = LiveViewMode.values().map { it.label }
        modeRow.addView(
            kit.segmented(labels, mode.ordinal) {
                mode = LiveViewMode.values()[it]
                rebuildBody()
            },
            kit.lp(0, kit.wrap(), 1f)
        )
        modeRow.addView(kit.button("Customize", 3) { showCustomize() }, kit.lp(kit.wrap(), kit.wrap()).apply {
            marginStart = kit.dp(8)
        })
        root.addView(modeRow)

        body = FrameLayout(host)
        root.addView(body, kit.lp(kit.match(), 0, 1f))
        rebuildBody()
        return root
    }

    fun onPause() {
        adapter?.detachAllSurfaces()
        detachFocusSurface()
    }

    fun onResume() {
        adapter?.reattachVisibleSurfaces()
        if (mode == LiveViewMode.FOCUS) updateFocusSurface()
    }

    fun openFocus(id: String) {
        focusedId = id
        mode = LiveViewMode.FOCUS
        host.runOnUiThread { host.showTab(MainActivity.Tab.SESSIONS) }
    }

    private fun columnsFor(): Int {
        val g = core.settings()
        val wDp = host.resources.configuration.screenWidthDp
        val base = if (mode == LiveViewMode.WALL) g.gridColumns + 2 else g.gridColumns
        val maxByWidth = (wDp / 150).coerceAtLeast(2)
        return base.coerceAtMost(maxByWidth).coerceAtLeast(2)
    }

    private fun rebuildBody() {
        body.removeAllViews()
        adapter?.detachAllSurfaces()
        adapter = null
        recycler = null
        detachFocusSurface()
        focusTexture = null
        SessionRuntimeState.activeFocusedInstanceId = null

        val items = core.repo.loadInstances()
        if (items.isEmpty()) {
            val empty = kit.vbox().apply { gravity = Gravity.CENTER }
            empty.addView(kit.text("No instances yet", 16f, kit.p.text, true))
            empty.addView(kit.muted("Add one in Library, then press Start accounts.", 12f).apply {
                setPadding(0, kit.dp(6), 0, kit.dp(14))
            })
            empty.addView(kit.button("Open Library", 1) { host.showTab(MainActivity.Tab.LIBRARY) })
            body.addView(empty, FrameLayout.LayoutParams(kit.match(), kit.match()))
            updateCounter(items)
            return
        }

        if (mode == LiveViewMode.FOCUS) {
            buildFocus(items)
        } else {
            val rv = RecyclerView(host)
            rv.layoutManager = if (mode == LiveViewMode.LIST) {
                LinearLayoutManager(host)
            } else {
                GridLayoutManager(host, columnsFor())
            }
            val ad = LiveInstanceAdapter(
                items,
                mode,
                onSelectFocus = { inst -> openFocus(inst.id) },
                onToggleStartStop = { inst ->
                    SessionHost.dispatchAction(
                        host,
                        if (inst.isRunning) SessionHost.ACTION_STOP_ONE else SessionHost.ACTION_START_ONE,
                        inst.id
                    )
                },
                onOpenOptions = { inst -> host.libraryTab.showInstanceMenu(inst) }
            )
            rv.adapter = ad
            rv.itemAnimator = null
            body.addView(rv, FrameLayout.LayoutParams(kit.match(), kit.match()))
            adapter = ad
            recycler = rv
        }
        updateCounter(items)
    }

    private fun updateCounter(items: List<InstanceConfig>) {
        var inGame = 0
        var starting = 0
        var attention = 0
        for (i in items) {
            if (!i.isRunning) continue
            when (SessionRuntimeState.runtimeById[i.id]?.state) {
                InstanceState.IN_GAME -> inGame++
                InstanceState.DISCONNECTED, InstanceState.ERROR, InstanceState.UPDATE_REQUIRED -> attention++
                else -> starting++
            }
        }
        val parts = ArrayList<String>()
        parts.add("\u25CF $inGame in game")
        if (starting > 0) parts.add("$starting starting")
        if (attention > 0) parts.add("$attention needs attention")
        tvCounter.text = parts.joinToString("   ")
    }

    /** Called from MainActivity on each throttled runtime update. */
    fun refresh() {
        val items = core.repo.loadInstances()
        updateCounter(items)
        if (mode == LiveViewMode.FOCUS) {
            val f = focusedId
            if (f != null && items.none { it.id == f }) {
                rebuildBody()
            } else {
                refreshFocusDetails(items)
                updateFocusSurface()
            }
        } else {
            val ad = adapter
            if (ad != null) {
                if (items.size != (recycler?.adapter?.itemCount ?: 0)) {
                    ad.updateData(items, mode)
                } else {
                    ad.refreshMetricsOnly(items)
                }
                val idle = SessionRuntimeState.isIdleDrawPaused(core.settings().idleDrawStop3Min)
                ad.setIdleDrawPaused(idle)
            }
        }
    }

    // ------------------------------------------------------------------ Focus

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFocus(items: List<InstanceConfig>) {
        val currentId = focusedId?.takeIf { id -> items.any { it.id == id } } ?: items.first().id
        focusedId = currentId
        SessionRuntimeState.activeFocusedInstanceId = currentId

        val wide = host.resources.configuration.screenWidthDp >= 600
        val outer = kit.vbox()

        val main = LinearLayout(host).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }

        // Left: live stage
        val stageCol = kit.vbox()
        val stageHolder = FrameLayout(host).apply {
            background = kit.rounded(kit.p.bg, 12, kit.p.border)
            setPadding(kit.dp(2), kit.dp(2), kit.dp(2), kit.dp(2))
        }
        val aspect = AspectRatioFrameLayout(host)
        aspect.setAspectRatio(16, 9)
        val tv = TextureView(host)
        aspect.addView(tv, FrameLayout.LayoutParams(kit.match(), kit.match()))
        val fallback = kit.muted("", 12f).apply { gravity = Gravity.CENTER }
        aspect.addView(fallback, FrameLayout.LayoutParams(kit.match(), kit.match()))
        val overlay = TapTargetOverlayView(host)
        aspect.addView(overlay, FrameLayout.LayoutParams(kit.match(), kit.match()))
        stageHolder.addView(aspect, FrameLayout.LayoutParams(kit.match(), kit.wrap(), Gravity.CENTER))
        stageCol.addView(stageHolder, kit.lp(kit.match(), kit.wrap()))

        focusTexture = tv
        focusAspect = aspect
        focusOverlay = overlay
        focusFallback = fallback

        var downTime = 0L
        tv.setOnTouchListener { v, ev ->
            val id = focusedId ?: return@setOnTouchListener false
            val rt = SessionRuntimeState.runtimeById[id] ?: return@setOnTouchListener false
            if (rt.displayId <= 0 || v.width <= 0 || v.height <= 0) return@setOnTouchListener false
            val tx = (ev.x / v.width.toFloat()).coerceIn(0f, 1f) * rt.frameWidth
            val ty = (ev.y / v.height.toFloat()).coerceIn(0f, 1f) * rt.frameHeight
            SessionRuntimeState.markUserTouched(id)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downTime = SystemClock.uptimeMillis()
                    DisplaySurfaceBridge.injectTouch(rt.displayId, "down", tx, ty, downTime)
                }
                MotionEvent.ACTION_MOVE ->
                    DisplaySurfaceBridge.injectTouch(rt.displayId, "move", tx, ty, downTime)
                MotionEvent.ACTION_UP ->
                    DisplaySurfaceBridge.injectTouch(rt.displayId, "up", tx, ty, downTime)
                MotionEvent.ACTION_CANCEL ->
                    DisplaySurfaceBridge.injectTouch(rt.displayId, "cancel", tx, ty, downTime)
            }
            true
        }
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                updateFocusSurface()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                detachFocusSurface()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                focusedId?.let { DisplaySurfaceBridge.recordUiFrame(it) }
            }
        }
        overlay.onTargetMoved = { point ->
            val id = focusedId
            if (id != null) {
                core.repo.updateInstance(id) { it.copy(tapPoints = listOf(point)) }
            }
        }

        val toolbar = kit.hbox().apply { setPadding(0, kit.dp(8), 0, 0) }
        toolbar.addView(kit.button("\u2328  Keyboard", 1) { showKeyboard() }, kit.lp(0, kit.wrap(), 1f))
        toolbar.addView(kit.button("\u26F6  Fullscreen", 1) {
            val id = focusedId ?: return@button
            FullscreenSessionDialog(
                host, core.repo, id,
                onSwitchInstanceFocus = { newId -> focusedId = newId },
                onClosedRebindUi = { rebuildBody() }
            ).show()
        }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        toolbar.addView(kit.button(if (showDetails) "Hide details \u203A" else "\u2039 Show details", 3) {
            showDetails = !showDetails
            rebuildBody()
        }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        stageCol.addView(toolbar)

        val stageParams = if (wide) {
            kit.lp(0, kit.wrap(), if (showDetails) 1.55f else 1f)
        } else {
            kit.lp(kit.match(), kit.wrap())
        }
        main.addView(stageCol, stageParams)

        // Right: details
        if (showDetails) {
            val details = kit.vbox().apply {
                background = kit.rounded(kit.p.surface, 14, kit.p.border)
                setPadding(kit.dp(14), kit.dp(14), kit.dp(14), kit.dp(10))
            }
            focusDetailsHost = details
            val detailParams = if (wide) {
                kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(12) }
            } else {
                kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(12) }
            }
            main.addView(details, detailParams)
        } else {
            focusDetailsHost = null
        }

        outer.addView(main)

        // Switcher strip
        outer.addView(kit.sectionLabel("Other instances"))
        val strip = kit.hbox()
        for (inst in items) {
            val rt = SessionRuntimeState.runtimeById[inst.id]
            val st = if (!inst.isRunning) InstanceState.STOPPED else (rt?.state ?: InstanceState.STARTING)
            val chip = kit.vbox().apply {
                val active = inst.id == currentId
                background = kit.rounded(if (active) kit.p.surface2 else kit.p.surface, 12, if (active) kit.p.accent else kit.p.border)
                setPadding(kit.dp(14), kit.dp(9), kit.dp(14), kit.dp(9))
                setOnClickListener {
                    focusedId = inst.id
                    rebuildBody()
                }
            }
            chip.addView(kit.text(inst.accountLabel, 12.5f, kit.p.text, true))
            chip.addView(kit.text("\u25CF ${st.label}", 10.5f, stateColor(st)).apply {
                setPadding(0, kit.dp(3), 0, 0)
            })
            strip.addView(chip, kit.lp(kit.wrap(), kit.wrap()).apply { marginEnd = kit.dp(8) })
        }
        outer.addView(kit.hscroll(strip))

        body.addView(kit.vscroll(outer), FrameLayout.LayoutParams(kit.match(), kit.match()))
        refreshFocusDetails(items)
    }

    private fun stateColor(st: InstanceState): Int = when (st) {
        InstanceState.IN_GAME -> kit.p.green
        InstanceState.DISCONNECTED, InstanceState.ERROR, InstanceState.UPDATE_REQUIRED -> kit.p.red
        InstanceState.STOPPED -> kit.p.muted
        InstanceState.TELEPORTING -> kit.p.amber
        else -> kit.p.blue
    }

    private fun refreshFocusDetails(items: List<InstanceConfig>) {
        val id = focusedId ?: return
        val inst = items.find { it.id == id } ?: return
        val rt = SessionRuntimeState.runtimeById[id] ?: InstanceRuntime(id)
        val running = inst.isRunning && rt.displayId > 0

        focusAspect?.setAspectRatio(rt.frameWidth.coerceAtLeast(160), rt.frameHeight.coerceAtLeast(90))
        focusFallback?.text = when {
            !inst.isRunning -> "Stopped"
            rt.displayId <= 0 -> rt.statusNote
            else -> ""
        }
        focusFallback?.visibility = if (running) View.GONE else View.VISIBLE
        focusOverlay?.apply {
            visibility = if (inst.isRunning && inst.autoTapEnabled) View.VISIBLE else View.GONE
            isTapActive = inst.autoTapEnabled
            inst.tapPoints.firstOrNull()?.let { setTarget(it) }
        }

        val host0 = focusDetailsHost ?: return
        host0.removeAllViews()
        val st = if (!inst.isRunning) InstanceState.STOPPED else rt.state
        val user = inst.robloxUsername.ifBlank { rt.detectedUsername }

        host0.addView(kit.text(inst.accountLabel, 16f, kit.p.text, true))
        host0.addView(kit.text("\u25CF ${st.label}", 12f, stateColor(st)).apply {
            setPadding(0, kit.dp(4), 0, 0)
        })
        if (user.isNotBlank()) host0.addView(kit.muted("@$user", 12f).apply { setPadding(0, kit.dp(2), 0, 0) })

        val ram = if (rt.ramUsedMb in 1..999) "${rt.ramUsedMb} MB" else String.format(Locale.US, "%.2f GB", rt.ramUsedMb / 1024f)
        val upMin = if (inst.isRunning && inst.startedAtEpochMs > 0L) {
            ((System.currentTimeMillis() - inst.startedAtEpochMs) / 60_000L).coerceAtLeast(0L)
        } else 0L
        host0.addView(
            kit.muted("RAM $ram   CPU ${rt.cpuPercent}%   FPS ${rt.fps}   Up ${upMin}m   Rejoins ${inst.rejoinCount}", 11f)
                .apply { setPadding(0, kit.dp(8), 0, kit.dp(10)) }
        )

        val actions = kit.hbox()
        actions.addView(kit.button("Rejoin", 1) {
            SessionHost.dispatchAction(host, SessionHost.ACTION_REJOIN_ONE, id)
        }, kit.lp(0, kit.wrap(), 1f))
        actions.addView(
            kit.button(if (inst.isRunning) "Stop" else "Start", if (inst.isRunning) 2 else 0) {
                SessionHost.dispatchAction(
                    host,
                    if (inst.isRunning) SessionHost.ACTION_STOP_ONE else SessionHost.ACTION_START_ONE,
                    id
                )
            },
            kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) }
        )
        actions.addView(kit.button("\u2699", 1) { host.libraryTab.showInstanceMenu(inst) },
            kit.lp(kit.wrap(), kit.wrap()).apply { marginStart = kit.dp(8) })
        host0.addView(actions)

        host0.addView(kit.divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = kit.dp(12) })
        val rejoinVal = if (inst.autoRejoin) "On" + if (inst.rejoinLastPlace) " \u00B7 to place" else " \u00B7 to start" else "Off"
        host0.addView(kit.settingRow("Auto-rejoin", "Brings it back, or restarts it on a timer", rejoinVal) {
            host.settingsTab.showAutoRejoin(inst.id)
        })
        host0.addView(kit.divider())
        host0.addView(kit.settingRow("Game", "Where it goes on start and rejoin", inst.gameName.ifBlank { "Roblox Home" }) {
            host.libraryTab.showGameDialog(inst)
        })
        host0.addView(kit.divider())
        val tapVal = if (inst.autoTapEnabled) {
            "Every ${formatSec(inst.tapIntervalMs)} \u00B7 ${inst.tapPoints.size} point"
        } else "Off"
        host0.addView(kit.settingRow("Auto-clicker", "Taps a point you set, on a timer", tapVal) {
            host.settingsTab.showAutoClicker(inst.id)
        })
        host0.addView(kit.divider())
        val cpuVal = "${inst.performanceProfile.label} \u00B7 ${inst.cpuCapPercent}%"
        host0.addView(kit.settingRow("CPU & RAM limit", "Priority, or a hard cap", cpuVal) {
            host.libraryTab.showInstanceSettings(inst)
        })
    }

    private fun formatSec(ms: Long): String {
        val s = ms / 1000.0
        return if (s % 1.0 == 0.0) "${s.toInt()}s" else String.format(Locale.US, "%.1fs", s)
    }

    private fun updateFocusSurface() {
        val tv = focusTexture ?: return
        val id = focusedId ?: return
        val inst = core.repo.loadInstances().find { it.id == id } ?: return
        val rt = SessionRuntimeState.runtimeById[id] ?: return
        val should = inst.isRunning && rt.displayId > 0
        if (!should) {
            detachFocusSurface()
            return
        }
        val st = tv.surfaceTexture ?: return
        if (focusSurface == null || focusAttachedId != id) {
            detachFocusSurface()
            val s = Surface(st)
            focusSurface = s
            focusAttachedId = id
            DisplaySurfaceBridge.attachSurface(id, s)
        }
    }

    private fun detachFocusSurface() {
        val id = focusAttachedId
        if (id != null) DisplaySurfaceBridge.detachSurface(id)
        runCatching { focusSurface?.release() }
        focusSurface = null
        focusAttachedId = null
    }

    private fun showKeyboard() {
        val id = focusedId ?: return
        val rt = SessionRuntimeState.runtimeById[id] ?: return
        if (rt.displayId <= 0) return
        val et = kit.input("Type text to send")
        kit.sheet(
            "Keyboard", "Sends text to the instance screen.", et,
            listOf(
                SheetAction("Close", 3) { true },
                SheetAction("Backspace", 1) {
                    DisplaySurfaceBridge.sendTextOrKey(rt.displayId, keyCode = android.view.KeyEvent.KEYCODE_DEL)
                    false
                },
                SheetAction("Send", 0) {
                    val txt = et.text.toString()
                    if (txt.isNotEmpty()) DisplaySurfaceBridge.sendTextOrKey(rt.displayId, text = txt)
                    DisplaySurfaceBridge.sendTextOrKey(rt.displayId, keyCode = android.view.KeyEvent.KEYCODE_ENTER)
                    true
                }
            )
        ).show()
    }

    // ------------------------------------------------------------------ Dialogs

    fun showCustomize() {
        val g = core.settings()
        val box = kit.vbox()
        box.addView(kit.muted("Grid columns", 11.5f).apply { setPadding(0, 0, 0, kit.dp(6)) })
        var cols = g.gridColumns
        box.addView(kit.segmented(listOf("2", "3", "4"), (g.gridColumns - 2).coerceIn(0, 2)) { cols = it + 2 })
        kit.sheet(
            "Customize", "How many cards fit per row in Grid and Wall.", box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Apply", 0) {
                    core.saveSettings { it.copy(gridColumns = cols) }
                    rebuildBody()
                    true
                }
            )
        ).show()
    }

    fun showStartAccounts() {
        val accs = core.accounts.loadAccounts()
        val instances = core.repo.loadInstances()
        val box = kit.vbox()
        if (accs.isEmpty()) {
            box.addView(kit.muted("No accounts saved yet. Add some in Accounts, or start the instances you already have.", 12f))
            kit.sheet(
                "Start accounts", "They open one at a time.", box,
                listOf(
                    SheetAction("Cancel", 3) { true },
                    SheetAction("Start all instances", 0) {
                        if (instances.isNotEmpty()) SessionHost.dispatchAction(host, SessionHost.ACTION_START_ALL)
                        true
                    }
                )
            ).show()
            return
        }
        val checked = HashSet<String>()
        val boxes = ArrayList<androidx.appcompat.widget.AppCompatCheckBox>()
        accs.forEach { acc ->
            val inst = instances.find { it.assignedAccountId == acc.id }
            val sub = buildString {
                append("@").append(acc.username)
                append(" \u00B7 ")
                append(if (inst != null) inst.accountLabel else "free instance")
            }
            val row = kit.hbox().apply { setPadding(0, kit.dp(7), 0, kit.dp(7)) }
            val col = kit.vbox()
            col.addView(kit.text(acc.displayName.ifBlank { acc.username }, 13.5f, kit.p.text, true))
            col.addView(kit.muted(sub, 11f))
            row.addView(col, kit.lp(0, kit.wrap(), 1f))
            val cb = androidx.appcompat.widget.AppCompatCheckBox(host).apply {
                setOnCheckedChangeListener { _, v -> if (v) checked.add(acc.id) else checked.remove(acc.id) }
            }
            boxes.add(cb)
            row.addView(cb)
            row.setOnClickListener { cb.isChecked = !cb.isChecked }
            box.addView(row)
        }
        val g = core.settings()
        box.addView(kit.divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = kit.dp(8) })
        box.addView(kit.settingRow("Auto-rejoin", "For every instance", if (g.globalAutoRejoin) "On" else "Off") {
            host.settingsTab.showAutoRejoin(null)
        })
        box.addView(kit.settingRow("Auto-clicker", "For every instance", if (g.globalAutoTap) "Every ${g.globalTapIntervalSec}s" else "Off") {
            host.settingsTab.showAutoClicker(null)
        })
        kit.sheet(
            "Start accounts", "They open one at a time. An account without an instance gets a free one.", box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Select all", 1) {
                    boxes.forEach { it.isChecked = true }
                    false
                },
                SheetAction("Start", 0) {
                    if (checked.isEmpty()) {
                        host.toast("Pick at least one account")
                        false
                    } else {
                        val ids = ArrayList(checked)
                        core.io.execute {
                            val pkg = instances.firstOrNull()?.packageName ?: "com.roblox.client"
                            val instIds = core.prepareInstancesForAccounts(ids, pkg)
                            core.runMain {
                                core.startInstances(instIds)
                                rebuildBody()
                            }
                        }
                        true
                    }
                }
            )
        ).show()
    }
}
