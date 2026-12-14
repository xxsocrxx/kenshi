package com.kenshi.multimanager.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * Measures exact 16:9 / 9:16 (or live bitmap) dimensions with zero letterbox black bars.
 */
class AspectRatioFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private var ratioW: Int = 16
    private var ratioH: Int = 9
    private var maxHeightPx: Int = 0
    private var maxWidthPx: Int = 0
    private var fitWithinBounds: Boolean = false

    fun setAspectRatio(width: Int, height: Int) {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        if (ratioW != safeW || ratioH != safeH) {
            ratioW = safeW
            ratioH = safeH
            requestLayout()
        }
    }

    fun setMaxHeightPx(maxPx: Int) {
        if (maxHeightPx != maxPx) {
            maxHeightPx = maxPx
            requestLayout()
        }
    }

    fun setFitBounds(maxW: Int, maxH: Int) {
        fitWithinBounds = true
        maxWidthPx = maxW.coerceAtLeast(100)
        maxHeightPx = maxH.coerceAtLeast(100)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (fitWithinBounds && maxWidthPx > 0 && maxHeightPx > 0) {
            var outW = maxWidthPx
            var outH = (outW * ratioH.toLong() / ratioW.toLong()).toInt()
            if (outH > maxHeightPx) {
                outH = maxHeightPx
                outW = (outH * ratioW.toLong() / ratioH.toLong()).toInt()
            }
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(outW.coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(outH.coerceAtLeast(1), MeasureSpec.EXACTLY)
            )
            return
        }

        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        if (widthMode != MeasureSpec.UNSPECIFIED && availW > 0) {
            var targetW = availW
            var targetH = (targetW * ratioH.toLong() / ratioW.toLong()).toInt().coerceAtLeast(1)
            if (maxHeightPx > 0 && targetH > maxHeightPx) {
                targetH = maxHeightPx
                targetW = (targetH * ratioW.toLong() / ratioH.toLong()).toInt().coerceAtLeast(1)
            }
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY)
            )
            return
        }

        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
