package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.root.DisplaySurfaceBridge
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState

/**
 * Zero-flicker in-window Fullscreen interactive controller Dialog.
 * Runs inside MainActivity's Window so orientation never spins or flashes Display 0.
 * Streams live 30-60 FPS GPU frames via TextureView + DisplaySurfaceBridge and supports
 * Prev/Next instance cycling, Virtual Keyboard bar, and draggable Auto-Tap bullseye.
 */
class FullscreenSessionDialog(
    private val context: Context,
    private val repository: InstanceRepository,
    initialInstanceId: String,
    private val onSwitchInstanceFocus: (String) -> Unit,
    private val onClosedRebindUi: () -> Unit
) {

    private var currentId: String = initialInstanceId
    private val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var tvTitle: TextView
    private lateinit var btnPrev: Button
    private lateinit var btnNext: Button
    private lateinit var btnKeyboard: Button
    private lateinit var btnRotate: Button
    private lateinit var btnAutoTap: Button
    private lateinit var btnInterval: Button
    private lateinit var btnExit: Button
    private lateinit var stage: FrameLayout
    private lateinit var aspectFrame: AspectRatioFrameLayout
    private lateinit var textureView: TextureView
    private lateinit var tvFallback: TextView
    private lateinit var tapOverlay: TapTargetOverlayView
    private lateinit var keyboardBar: LinearLayout
    private lateinit var etKeyInput: EditText

    private var boundSurface: Surface? = null
    private var attachedInstanceId: String? = null
    private var lastPulseSeenAtMs: Long = 0L

    private val refreshTick = object : Runnable {
        override fun run() {
            if (dialog.isShowing) {
                bindCurrentState()
                mainHandler.postDelayed(this, 600L)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#040811"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top floating toolbar
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0D1526"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        fun makeBtn(label: String, bgHex: String, fgHex: String = "#E2E8F0"): Button {
            return Button(context).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                setSingleLine(true)
                includeFontPadding = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(9), dp(4), dp(9), dp(4))
                backgroundTintList = ColorStateList.valueOf(Color.parseColor(bgHex))
                setTextColor(Color.parseColor(fgHex))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32)
                ).apply { marginEnd = dp(4) }
            }
        }

        btnPrev = makeBtn("< Prev", "#1E293B")
        btnNext = makeBtn("Next >", "#1E293B")
        tvTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11.5f
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
        btnKeyboard = makeBtn("Keyboard", "#1E293B")
        btnRotate = makeBtn("Rotate", "#1E293B")
        btnAutoTap = makeBtn("Tap: OFF", "#1E293B")
        btnInterval = makeBtn("180s", "#1E293B")
        btnExit = makeBtn("Exit", "#991B1B", "#FFFFFF").apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }

        topBar.addView(btnPrev)
        topBar.addView(btnNext)
        topBar.addView(tvTitle)
        topBar.addView(btnKeyboard)
        topBar.addView(btnRotate)
        topBar.addView(btnAutoTap)
        topBar.addView(btnInterval)
        topBar.addView(btnExit)
        root.addView(topBar)

        // Center Stage
        stage = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        aspectFrame = AspectRatioFrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#050911"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        textureView = TextureView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        tvFallback = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        tapOverlay = TapTargetOverlayView(context).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        aspectFrame.addView(textureView)
        aspectFrame.addView(tvFallback)
        aspectFrame.addView(tapOverlay)
        stage.addView(aspectFrame)
        root.addView(stage)

        // Bottom collapsible Virtual Keyboard bar
        keyboardBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0D1526"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
        }
        etKeyInput = EditText(context).apply {
            hint = "Type text for Roblox, Enter to send"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val btnSendText = makeBtn("Send", "#0891B2", "#FFFFFF")
        val btnEnterKey = makeBtn("Enter", "#1E293B")
        val btnBackspace = makeBtn("Bksp", "#1E293B")
        val btnHideKb = makeBtn("Hide", "#1E293B").apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }
        keyboardBar.addView(etKeyInput)
        keyboardBar.addView(btnSendText)
        keyboardBar.addView(btnEnterKey)
        keyboardBar.addView(btnBackspace)
        keyboardBar.addView(btnHideKb)
        root.addView(keyboardBar)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        // Actions
        btnExit.setOnClickListener { dialog.dismiss() }
        btnPrev.setOnClickListener { cycleInstance(-1) }
        btnNext.setOnClickListener { cycleInstance(+1) }

        btnRotate.setOnClickListener {
            InstanceMonitorService.sendCommand(context, InstanceMonitorService.ACTION_ROTATE_ONE, currentId)
            mainHandler.postDelayed({ bindCurrentState() }, 200L)
        }

        btnAutoTap.setOnClickListener {
            val updated = repository.updateInstance(currentId) { cur -> cur.copy(autoTapEnabled = !cur.autoTapEnabled) }
            if (updated?.autoTapEnabled == true) {
                Toast.makeText(context, "Drag the blue circle to set tap target", Toast.LENGTH_SHORT).show()
            }
            bindCurrentState()
        }

        btnInterval.setOnClickListener {
            AutoTapIntervalDialog.show(context, repository, currentId) { bindCurrentState() }
        }

        tapOverlay.onTargetMoved = { pt ->
            val rtPlace = SessionRuntimeState.runtimeById[currentId]?.currentPlaceId.orEmpty()
            repository.updateInstance(currentId) { cur ->
                cur.copy(tapPoints = listOf(pt), tapRecordedPlaceId = rtPlace.ifBlank { cur.tapRecordedPlaceId })
            }
            Toast.makeText(
                context,
                "Target saved (${(pt.xRatio * 100).toInt()}%, ${(pt.yRatio * 100).toInt()}%)",
                Toast.LENGTH_SHORT
            ).show()
        }

        fun sendCurrentInputText(sendEnterToo: Boolean) {
            val txt = etKeyInput.text.toString()
            val dispId = SessionRuntimeState.runtimeById[currentId]?.displayId ?: 0
            if (dispId <= 0) return
            if (txt.isNotEmpty()) {
                DisplaySurfaceBridge.sendTextOrKey(dispId, text = txt)
                etKeyInput.setText("")
            }
            if (sendEnterToo) {
                DisplaySurfaceBridge.sendTextOrKey(dispId, keyCode = KeyEvent.KEYCODE_ENTER)
            }
        }

        btnSendText.setOnClickListener { sendCurrentInputText(sendEnterToo = false) }
        btnEnterKey.setOnClickListener { sendCurrentInputText(sendEnterToo = true) }
        btnBackspace.setOnClickListener {
            val dispId = SessionRuntimeState.runtimeById[currentId]?.displayId ?: 0
            if (dispId > 0) DisplaySurfaceBridge.sendTextOrKey(dispId, keyCode = KeyEvent.KEYCODE_DEL)
        }
        etKeyInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendCurrentInputText(sendEnterToo = true)
                true
            } else {
                false
            }
        }

        btnKeyboard.setOnClickListener {
            val showKb = keyboardBar.visibility != View.VISIBLE
            keyboardBar.visibility = if (showKb) View.VISIBLE else View.GONE
            if (showKb) {
                etKeyInput.requestFocus()
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(etKeyInput, InputMethodManager.SHOW_IMPLICIT)
            } else {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(etKeyInput.windowToken, 0)
            }
            stage.post { updateStageFit() }
        }
        btnHideKb.setOnClickListener {
            keyboardBar.visibility = View.GONE
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(etKeyInput.windowToken, 0)
            stage.post { updateStageFit() }
        }

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                val s = Surface(surface)
                boundSurface = s
                attachedInstanceId = currentId
                DisplaySurfaceBridge.attachSurface(currentId, s)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                attachedInstanceId?.let { DisplaySurfaceBridge.detachSurface(it) }
                runCatching { boundSurface?.release() }
                boundSurface = null
                attachedInstanceId = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                DisplaySurfaceBridge.recordUiFrame(currentId)
            }
        }

        textureView.setOnTouchListener(object : View.OnTouchListener {
            private var downTime = 0L
            private var lastMove = 0L

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (v.width <= 0 || v.height <= 0) return false
                val rt = SessionRuntimeState.runtimeById[currentId] ?: return false
                if (rt.displayId <= 0) return false
                SessionRuntimeState.markUserTouched(currentId)
                val rx = (event.x / v.width.toFloat()).coerceIn(0.005f, 0.995f)
                val ry = (event.y / v.height.toFloat()).coerceIn(0.005f, 0.995f)
                val tx = (rx * rt.frameWidth.coerceAtLeast(1)).coerceAtLeast(1f)
                val ty = (ry * rt.frameHeight.coerceAtLeast(1)).coerceAtLeast(1f)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downTime = SystemClock.uptimeMillis()
                        DisplaySurfaceBridge.injectTouch(rt.displayId, "down", tx, ty, downTime)
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastMove >= 22L) {
                            lastMove = now
                            DisplaySurfaceBridge.injectTouch(rt.displayId, "move", tx, ty, downTime)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        DisplaySurfaceBridge.injectTouch(rt.displayId, "up", tx, ty, downTime)
                        return true
                    }
                }
                return false
            }
        })

        dialog.setOnDismissListener {
            mainHandler.removeCallbacks(refreshTick)
            attachedInstanceId?.let { DisplaySurfaceBridge.detachSurface(it) }
            runCatching { boundSurface?.release() }
            boundSurface = null
            onClosedRebindUi()
        }

        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateStageFit() }
        dialog.show()
        bindCurrentState()
        mainHandler.postDelayed(refreshTick, 500L)
    }

    private fun cycleInstance(delta: Int) {
        val list = repository.loadInstances()
        if (list.size <= 1) return
        val idx = list.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        val nextIdx = ((idx + delta) % list.size + list.size) % list.size
        val next = list[nextIdx]

        attachedInstanceId?.let { DisplaySurfaceBridge.detachSurface(it) }
        currentId = next.id
        onSwitchInstanceFocus(next.id)
        val surf = boundSurface
        if (surf != null && surf.isValid) {
            attachedInstanceId = currentId
            DisplaySurfaceBridge.attachSurface(currentId, surf)
        }
        bindCurrentState()
    }

    private fun updateStageFit() {
        val w = stage.width
        val h = stage.height
        if (w > 0 && h > 0) {
            aspectFrame.setFitBounds(w, h)
        }
    }

    private fun bindCurrentState() {
        val inst: InstanceConfig = repository.loadInstances().find { it.id == currentId } ?: return
        val rt: InstanceRuntime = SessionRuntimeState.runtimeById[currentId] ?: InstanceRuntime(currentId)

        aspectFrame.setAspectRatio(rt.frameWidth.coerceAtLeast(320), rt.frameHeight.coerceAtLeast(180))
        updateStageFit()

        val user = inst.robloxUsername.ifBlank { rt.detectedUsername }
        val userTag = if (user.isNotBlank()) "@$user" else inst.accountLabel
        tvTitle.text = "$userTag • ${rt.state.label} • CPU ${rt.cpuPercent}% • FPS ${rt.fps}"

        val isPortrait = rt.frameHeight > rt.frameWidth
        btnRotate.text = if (isPortrait) "9:16" else "16:9"

        btnAutoTap.text = if (inst.autoTapEnabled) "Tap: ON" else "Tap: OFF"
        btnAutoTap.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (inst.autoTapEnabled) "#10B981" else "#1E293B")
        )
        btnInterval.text = "${inst.tapIntervalSec}s"
        btnInterval.visibility = if (inst.autoTapEnabled) View.VISIBLE else View.GONE

        if (inst.autoTapEnabled) {
            tapOverlay.visibility = View.VISIBLE
            tapOverlay.isTapActive = inst.isRunning
            tapOverlay.setTarget(inst.tapPoints.firstOrNull() ?: TapPoint(0.50f, 0.50f))
            if (rt.lastAutoTapAtMs > lastPulseSeenAtMs) {
                lastPulseSeenAtMs = rt.lastAutoTapAtMs
                tapOverlay.triggerTapPulse()
            }
        } else {
            tapOverlay.visibility = View.GONE
        }

        if (inst.isRunning && rt.displayId > 0) {
            textureView.visibility = View.VISIBLE
            tvFallback.visibility = View.GONE
            val surf = boundSurface
            if (surf != null && surf.isValid && attachedInstanceId != currentId) {
                attachedInstanceId = currentId
                DisplaySurfaceBridge.attachSurface(currentId, surf)
            }
        } else {
            textureView.visibility = View.INVISIBLE
            tvFallback.visibility = View.VISIBLE
            tvFallback.text = if (inst.isRunning) rt.statusNote else "Instance Stopped"
        }
    }
}
