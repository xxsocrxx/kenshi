package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.kenshi.multimanager.model.TapPoint
import kotlin.math.hypot

/**
 * Lightweight visual target bullseye (blue auto-clicker circle) drawn over Fokus/FullControl preview.
 * Dragging the circle moves the target coordinate; touches outside pass straight through to Roblox.
 */
class TapTargetOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var xRatio: Float = 0.50f
        private set
    var yRatio: Float = 0.50f
        private set
    var isTapActive: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var onTargetMoved: ((TapPoint) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val ringRadius = 19f * density
    private val grabRadius = 34f * density
    private val centerDotRadius = 4.5f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.parseColor("#38BDF8")
    }

    private var dragging = false
    private var pulseStartMs = 0L

    fun setTarget(point: TapPoint) {
        if (dragging) return
        val nx = point.xRatio.coerceIn(0.03f, 0.97f)
        val ny = point.yRatio.coerceIn(0.03f, 0.97f)
        if (nx != xRatio || ny != yRatio) {
            xRatio = nx
            yRatio = ny
            invalidate()
        }
    }

    fun triggerTapPulse() {
        pulseStartMs = System.currentTimeMillis()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = xRatio * w
        val cy = yRatio * h

        if (isTapActive) {
            fillPaint.color = Color.parseColor("#4038BDF8")
            ringPaint.color = Color.parseColor("#0284C7")
            dotPaint.color = Color.parseColor("#0284C7")
        } else {
            fillPaint.color = Color.parseColor("#2494A3B8")
            ringPaint.color = Color.parseColor("#64748B")
            dotPaint.color = Color.parseColor("#64748B")
        }

        if (dragging) {
            fillPaint.color = Color.parseColor("#6638BDF8")
            ringPaint.color = Color.parseColor("#38BDF8")
        }

        val elapsed = System.currentTimeMillis() - pulseStartMs
        if (pulseStartMs > 0L && elapsed in 0..420L) {
            val progress = elapsed / 420f
            pulsePaint.alpha = ((1f - progress) * 220).toInt().coerceIn(0, 220)
            canvas.drawCircle(cx, cy, ringRadius + (20f * density * progress), pulsePaint)
            postInvalidateOnAnimation()
        }

        canvas.drawCircle(cx, cy, ringRadius, fillPaint)
        canvas.drawCircle(cx, cy, ringRadius, ringPaint)
        canvas.drawCircle(cx, cy, centerDotRadius, dotPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visibility != VISIBLE || width <= 0 || height <= 0) return false
        val cx = xRatio * width.toFloat()
        val cy = yRatio * height.toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dist = hypot(event.x - cx, event.y - cy)
                if (dist <= grabRadius) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                xRatio = (event.x / width.toFloat()).coerceIn(0.03f, 0.97f)
                yRatio = (event.y / height.toFloat()).coerceIn(0.03f, 0.97f)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                onTargetMoved?.invoke(TapPoint(xRatio, yRatio))
                return true
            }
        }
        return false
    }
}
