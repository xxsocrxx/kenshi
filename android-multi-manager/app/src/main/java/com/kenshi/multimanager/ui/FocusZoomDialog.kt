package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.kenshi.multimanager.R
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class FocusZoomDialog(
    context: Context,
    private val instanceId: String,
    private val repository: InstanceRepository,
    private val onTapToggled: () -> Unit
) : Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameExecutor = Executors.newSingleThreadScheduledExecutor()
    private val touchExecutor = Executors.newSingleThreadExecutor()
    private var frameFuture: ScheduledFuture<*>? = null

    private lateinit var tvTitle: TextView
    private lateinit var tvStats: TextView
    private lateinit var btnRecTap: Button
    private lateinit var btnTestTap: Button
    private lateinit var btnToggleTap: Button
    private lateinit var btnRotate: Button
    private lateinit var btnMinimize: Button
    private lateinit var viewport: AspectRatioFrameLayout
    private lateinit var ivPreview: ImageView
    private lateinit var tvFallback: TextView

    private var isRecordingTap: Boolean = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_focus_zoom)

        window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        tvTitle = findViewById(R.id.tvZoomTitle)
        tvStats = findViewById(R.id.tvZoomStats)
        btnRecTap = findViewById(R.id.btnZoomRecTap)
        btnTestTap = findViewById(R.id.btnZoomTestTap)
        btnToggleTap = findViewById(R.id.btnZoomToggleTap)
        btnRotate = findViewById(R.id.btnZoomRotate)
        btnMinimize = findViewById(R.id.btnZoomMinimize)
        viewport = findViewById(R.id.frameZoomViewport)
        ivPreview = findViewById(R.id.ivZoomPreview)
        tvFallback = findViewById(R.id.tvZoomFallback)

        val dm = context.resources.displayMetrics
        val maxW = (dm.widthPixels * 0.90f).toInt()
        val maxH = (dm.heightPixels * 0.78f).toInt()
        viewport.setFitBounds(maxW, maxH)

        btnMinimize.setOnClickListener { dismiss() }

        btnRecTap.setOnClickListener {
            isRecordingTap = !isRecordingTap
            updateRecButtonState()
            if (isRecordingTap) {
                Toast.makeText(context, "Sentuh titik tombol di layar game untuk rekam Anti-AFK", Toast.LENGTH_SHORT).show()
            }
        }

        btnTestTap.setOnClickListener {
            InstanceMonitorService.sendCommand(context, InstanceMonitorService.ACTION_TEST_TAP_ONE, instanceId)
            Toast.makeText(context, "Tes Tap + Jump dikirim ke instance", Toast.LENGTH_SHORT).show()
        }

        btnRotate.setOnClickListener {
            InstanceMonitorService.sendCommand(context, InstanceMonitorService.ACTION_ROTATE_ONE, instanceId)
        }

        btnToggleTap.setOnClickListener {
            repository.updateInstance(instanceId) { cur ->
                cur.copy(autoTapEnabled = !cur.autoTapEnabled)
            }
            updateUiHeader()
            onTapToggled()
        }

        ivPreview.setOnTouchListener(object : View.OnTouchListener {
            private var activeDownTime = 0L
            private var lastMoveSentMs = 0L

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (v.width <= 0 || v.height <= 0) return false
                val rx = (event.x / v.width.toFloat()).coerceIn(0.005f, 0.995f)
                val ry = (event.y / v.height.toFloat()).coerceIn(0.005f, 0.995f)

                if (isRecordingTap) {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        repository.updateInstance(instanceId) { cur ->
                            cur.copy(tapPoints = listOf(TapPoint(rx, ry)))
                        }
                        isRecordingTap = false
                        updateRecButtonState()
                        updateUiHeader()
                        onTapToggled()
                        Toast.makeText(
                            context,
                            "Titik Anti-AFK diset: ${(rx * 100).toInt()}%, ${(ry * 100).toInt()}%",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return true
                }

                val rt = SessionRuntimeState.runtimeById[instanceId] ?: return false
                if (rt.displayId <= 0) return false

                SessionRuntimeState.markUserTouched(instanceId)
                val targetX = (rx * rt.frameWidth.coerceAtLeast(1)).coerceAtLeast(1f)
                val targetY = (ry * rt.frameHeight.coerceAtLeast(1)).coerceAtLeast(1f)

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        activeDownTime = SystemClock.uptimeMillis()
                        touchExecutor.execute {
                            DaemonClient.injectTouch(rt.displayId, "down", targetX, targetY, activeDownTime)
                        }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastMoveSentMs >= 28L) {
                            lastMoveSentMs = now
                            touchExecutor.execute {
                                DaemonClient.injectTouch(rt.displayId, "move", targetX, targetY, activeDownTime)
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        touchExecutor.execute {
                            DaemonClient.injectTouch(rt.displayId, "up", targetX, targetY, activeDownTime)
                        }
                        return true
                    }
                }
                return false
            }
        })

        updateUiHeader()
        startZoomPoller()
    }

    override fun dismiss() {
        frameFuture?.cancel(true)
        frameExecutor.shutdownNow()
        touchExecutor.shutdownNow()
        super.dismiss()
    }

    private fun startZoomPoller() {
        frameFuture = frameExecutor.scheduleWithFixedDelay({
            runCatching {
                val rt = SessionRuntimeState.runtimeById[instanceId] ?: return@runCatching
                if (rt.displayId <= 0) {
                    mainHandler.post { updateUiHeader() }
                    return@runCatching
                }
                val bmp = DaemonClient.fetchFrame(instanceId)
                if (bmp != null) {
                    SessionRuntimeState.runtimeById[instanceId] = rt.copy(
                        latestFrame = bmp,
                        frameWidth = bmp.width,
                        frameHeight = bmp.height,
                        isPortrait = bmp.height > bmp.width
                    )
                }
                mainHandler.post { updateUiHeader() }
            }
        }, 50L, 100L, TimeUnit.MILLISECONDS)
    }

    private fun updateUiHeader() {
        val inst: InstanceConfig = repository.loadInstances().find { it.id == instanceId } ?: return
        val rt: InstanceRuntime = SessionRuntimeState.runtimeById[instanceId] ?: InstanceRuntime(instanceId)

        val userPart = inst.robloxUsername.ifBlank { rt.detectedUsername }
        tvTitle.text = if (userPart.isNotBlank()) "${inst.accountLabel} (@$userPart)" else inst.accountLabel

        val ramGb = rt.ramUsedMb / 1024f
        val oriLabel = if (rt.isPortrait || rt.frameHeight > rt.frameWidth) "Portrait" else "Landscape"
        val tapLabel = if (inst.autoTapEnabled && inst.isRunning) {
            " • Tap #${rt.tapCount} (${rt.nextTapInSec}s)"
        } else {
            ""
        }
        tvStats.text = String.format(
            Locale.US,
            "RAM %.2f GB • CPU %d%% • %s (%dx%d)%s",
            ramGb,
            rt.cpuPercent,
            oriLabel,
            rt.frameWidth,
            rt.frameHeight,
            tapLabel
        )
        updateRecButtonState()

        btnToggleTap.text = if (inst.autoTapEnabled) "⚡ Tap ON" else "⚡ Tap OFF"
        btnToggleTap.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (inst.autoTapEnabled) "#10B981" else "#475569")
        )

        val bmp = rt.latestFrame
        if (bmp != null && !bmp.isRecycled && inst.isRunning) {
            viewport.setAspectRatio(bmp.width, bmp.height)
            ivPreview.setImageBitmap(bmp)
            ivPreview.visibility = View.VISIBLE
            tvFallback.visibility = View.GONE
        } else {
            viewport.setAspectRatio(rt.frameWidth, rt.frameHeight)
            ivPreview.setImageDrawable(null)
            ivPreview.visibility = View.GONE
            tvFallback.visibility = View.VISIBLE
            tvFallback.text = if (inst.isRunning) rt.statusNote else "Instance Stopped"
        }
    }

    private fun updateRecButtonState() {
        btnRecTap.text = if (isRecordingTap) "Tap Layar!" else "🎯 Rec"
        btnRecTap.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (isRecordingTap) "#F59E0B" else "#0F766E")
        )
    }
}
