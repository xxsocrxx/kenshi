package com.kenshi.multimanager.ui

import android.content.res.ColorStateList
import android.graphics.Color
import androidx.appcompat.widget.SwitchCompat

object UiSwitchStyler {

    private val states = arrayOf(
        intArrayOf(android.R.attr.state_checked),
        intArrayOf(-android.R.attr.state_checked)
    )

    private val thumbColors = ColorStateList(
        states,
        intArrayOf(
            Color.parseColor("#10B981"),
            Color.parseColor("#94A3B8")
        )
    )

    private val trackColors = ColorStateList(
        states,
        intArrayOf(
            Color.parseColor("#6610B981"),
            Color.parseColor("#33475569")
        )
    )

    fun style(vararg switches: SwitchCompat) {
        for (sw in switches) {
            sw.thumbTintList = thumbColors
            sw.trackTintList = trackColors
        }
    }
}
