package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.kenshi.multimanager.R
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.service.InstanceMonitorService
import com.kenshi.multimanager.service.InstanceRuntime
import com.kenshi.multimanager.service.SessionRuntimeState
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class FullControlActivity : AppCompatActivity() {

    private lateinit var repository: InstanceRepository
    private var instanceId: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameExecutor = Executors.newSingleThreadScheduledExecutor()
    private val touchExecutor = Executors.newSingleThreadExecutor()
    private var frameFuture: ScheduledFuture<*>? = null

    private lateinit var tvTitle: TextView
    private lateinit var btnRotate: Button
    private lateinit var btnAutoTap: Button
    private lateinit var btnInterval: Button
    private lateinit var btnTestTap: Button
    private lateinit var btnClose: Button
    private lateinit var stage: FrameLayout
    private lateinit var viewport: AspectRatioFrameLayout
    private lateinit var ivPreview: ImageView
    private lateinit var tvFallback: TextView
    private lateinit var tapOverlay: TapTargetOverlayView

    private var currentIsPortrait: Boolean = false
    private var lastAppliedPortraitOri: Boolean? = null
    private var lastPulseSeenAtMs: Long = 0L

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_full_control)
        applyImmersiveMode()

        repository = InstanceRepository(this)
        instanceId = intent.getStringExtra(EXTRA_INSTANCE_ID).orEmpty()
        if (instanceId.isBlank()) {
            finish()
            return
        }

        tvTitle = findViewById(R.id.tvControlTitle)
        btnRotate = findViewById(R.id.btnControlRotate)
        btnAutoTap = findViewById(R.id.btnControlAutoTap)
        btnInterval = findViewById(R.id.btnControlInterval)
        btnTestTap = findViewById(R.id.btnControlTestTap)
        btnClose = findViewById(R.id.btnControlClose)
        stage = findViewById(R.id.layoutControlStage)
        viewport = findViewById(R.id.frameControlViewport)
        ivPreview = findViewById(R.id.ivControlPreview)
        tvFallback = findViewById(R.id.tvControlFallback)
        tapOverlay = findViewById(R.id.tapTargetControlOverlay)

        val initRt = SessionRuntimeState.runtimeById[instanceId]
        val initInst = repository.loadInstances().find { it.id == instanceId }
        currentIsPortrait = when {
            initRt != null && initRt.frameHeight > 0 && initRt.frameWidth > 0 -> initRt.frameHeight > initRt.frameWidth
            initInst?.orientationMode == 1 -> true
            else -> false
        }
        applyHostOrientationPreference()

        btnClose.setOnClickListener { finish() }

        btnRotate.setOnClickListener {
            currentIsPortrait = !currentIsPortrait
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_ROTATE_ONE, instanceId)
            updateViewportFitBounds()
            updateHeaderAndFrame()
        }

        btnAutoTap.setOnClickListener {
            val updated = repository.updateInstance(instanceId) { cur ->
                cur.copy(autoTapEnabled = !cur.autoTapEnabled)
            }
            if (updated?.autoTapEnabled == true) {
                Toast.makeText(this, "Drag the blue circle to set tap target", Toast.LENGTH_SHORT).show()
            }
            updateHeaderAndFrame()
        }

        btnInterval.setOnClickListener {
            AutoTapIntervalDialog.show(this, repository, instanceId) {
                updateHeaderAndFrame()
            }
        }

        btnTestTap.setOnClickListener {
            tapOverlay.triggerTapPulse()
            InstanceMonitorService.sendCommand(this, InstanceMonitorService.ACTION_TEST_TAP_ONE, instanceId)
        }

        tapOverlay.onTargetMoved = { pt ->
            repository.updateInstance(instanceId) { cur ->
                cur.copy(tapPoints = listOf(pt))
            }
            Toast.makeText(
                this,
                "Target saved (${(pt.xRatio * 100).toInt()}%, ${(pt.yRatio * 100).toInt()}%)",
                Toast.LENGTH_SHORT
            ).show()
        }

        ivPreview.setOnTouchListener(object : View.OnTouchListener {
            private var activeDownTime = 0L
            private var lastMoveSentMs = 0L

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (v.width <= 0 || v.height <= 0) return false
                val rt = SessionRuntimeState.runtimeById[instanceId] ?: return false
                if (rt.displayId <= 0) return false

                SessionRuntimeState.markUserTouched(instanceId)
                val rx = (event.x / v.width.toFloat()).coerceIn(0.005f, 0.995f)
                val ry = (event.y / v.height.toFloat()).coerceIn(0.005f, 0.995f)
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

        stage.post { updateViewportFitBounds() }
        updateHeaderAndFrame()
    }

    override fun onResume() {
        super.onResume()
        applyHostOrientationPreference()
        applyImmersiveMode()
        SessionRuntimeState.activeFocusedInstanceId = instanceId
        startPoller()
    }

    override fun onPause() {
        stopPoller()
        if (SessionRuntimeState.activeFocusedInstanceId == instanceId) {
            SessionRuntimeState.activeFocusedInstanceId = null
        }
        super.onPause()
    }

    override fun onDestroy() {
        stopPoller()
        frameExecutor.shutdownNow()
        touchExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveMode()
        stage.post { updateViewportFitBounds() }
    }

    private fun updateViewportFitBounds() {
        val w = stage.width
        val h = stage.height
        if (w > 0 && h > 0) {
            viewport.setFitBounds(w, h)
        } else {
            val dm = resources.displayMetrics
            viewport.setFitBounds((dm.widthPixels * 0.96f).toInt(), (dm.heightPixels * 0.84f).toInt())
        }
    }

    private fun applyHostOrientationPreference() {
        val mode = repository.loadGlobalSettings().screenOrientationMode
        val desired = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_USER
        }
        val portraitFlag = mode == 1
        if (lastAppliedPortraitOri != portraitFlag || requestedOrientation != desired) {
            lastAppliedPortraitOri = portraitFlag
            requestedOrientation = desired
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveMode() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    private fun startPoller() {
        stopPoller()
        frameFuture = frameExecutor.scheduleWithFixedDelay({
            runCatching {
                val rt = SessionRuntimeState.runtimeById[instanceId] ?: return@runCatching
                if (rt.displayId <= 0) {
                    mainHandler.post { updateHeaderAndFrame() }
                    return@runCatching
                }
                val bmp = DaemonClient.fetchFrame(instanceId, thumbnail = false)
                if (bmp != null) {
                    SessionRuntimeState.runtimeById[instanceId] = rt.copy(
                        latestFrame = bmp,
                        frameWidth = bmp.width,
                        frameHeight = bmp.height,
                        isPortrait = bmp.height > bmp.width
                    )
                }
                mainHandler.post { updateHeaderAndFrame() }
            }
        }, 40L, 150L, TimeUnit.MILLISECONDS)
    }

    private fun stopPoller() {
        frameFuture?.cancel(true)
        frameFuture = null
    }

    private fun updateHeaderAndFrame() {
        val inst: InstanceConfig = repository.loadInstances().find { it.id == instanceId } ?: return
        val rt: InstanceRuntime = SessionRuntimeState.runtimeById[instanceId] ?: InstanceRuntime(instanceId)

        val isPortraitFrame = rt.frameHeight > rt.frameWidth
        if (rt.frameWidth > 0 && rt.frameHeight > 0) {
            currentIsPortrait = isPortraitFrame
        }

        val userPart = inst.robloxUsername.ifBlank { rt.detectedUsername }
        val baseTitle = userPart.ifBlank { inst.accountLabel }
        val tapSummary = if (inst.autoTapEnabled) " • Tap #${rt.tapCount} (${rt.nextTapInSec}s)" else ""
        tvTitle.text = "$baseTitle • CPU ${rt.cpuPercent}%$tapSummary"

        btnRotate.text = if (currentIsPortrait) "Rotate (9:16)" else "Rotate (16:9)"

        btnAutoTap.text = if (inst.autoTapEnabled) "Auto-Tap: ON" else "Auto-Tap: OFF"
        btnAutoTap.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (inst.autoTapEnabled) "#10B981" else "#1E293B")
        )
        btnInterval.text = "${inst.tapIntervalSec}s"
        btnInterval.visibility = if (inst.autoTapEnabled) View.VISIBLE else View.GONE
        btnTestTap.visibility = if (inst.autoTapEnabled) View.VISIBLE else View.GONE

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

    companion object {
        const val EXTRA_INSTANCE_ID = "extra_instance_id"
    }
}
