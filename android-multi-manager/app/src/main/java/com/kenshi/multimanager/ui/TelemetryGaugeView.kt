package com.kenshi.multimanager.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class TelemetryGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var ramPercent: Int = 0
    private var cpuPercent: Int = 0

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#6366F1")
    }

    private val coreCutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#111726")
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val oval = RectF()

    fun setTelemetry(ramPct: Int, cpuPct: Int) {
        ramPercent = ramPct.coerceIn(0, 100)
        cpuPercent = cpuPct.coerceIn(0, 100)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val size = min(w, h)
        if (size <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val outerR = size * 0.45f
        val innerR = size * 0.30f

        // Two concentric segmented rings (outer = RAM, inner = CPU)
        drawRingTicks(canvas, cx, cy, outerR, size * 0.06f, 28, ramPercent, "#F59E0B")
        drawRingTicks(canvas, cx, cy, innerR, size * 0.05f, 22, cpuPercent, "#38BDF8")

        // Center crescent / core emblem
        val coreR = size * 0.14f
        canvas.drawCircle(cx, cy, coreR, corePaint)
        canvas.drawCircle(cx + coreR * 0.38f, cy - coreR * 0.18f, coreR * 0.78f, coreCutPaint)

        // Small percentage hint below center
        textPaint.textSize = size * 0.11f
        oval.set(cx - coreR, cy - coreR, cx + coreR, cy + coreR)
    }

    private fun drawRingTicks(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        strokeWidth: Float,
        segments: Int,
        percent: Int,
        activeHex: String
    ) {
        tickPaint.strokeWidth = strokeWidth * 0.78f
        val activeColor = Color.parseColor(activeHex)
        val inactiveColor = Color.parseColor("#243047")
        val litCount = ((percent / 100f) * segments).toInt().coerceIn(0, segments)
        val startAngleDeg = -90f
        val stepDeg = 360f / segments

        for (i in 0 until segments) {
            tickPaint.color = if (i < litCount) activeColor else inactiveColor
            val rad = Math.toRadians((startAngleDeg + i * stepDeg).toDouble())
            val r1 = radius - strokeWidth * 0.45f
            val r2 = radius + strokeWidth * 0.45f
            val x1 = cx + (r1 * cos(rad)).toFloat()
            val y1 = cy + (r1 * sin(rad)).toFloat()
            val x2 = cx + (r2 * cos(rad)).toFloat()
            val y2 = cy + (r2 * sin(rad)).toFloat()
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }
    }
}
