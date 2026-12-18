package com.kenshi.multimanager.session

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Embedded anchor Activity placed on each VirtualDisplay so the display stays active,
 * properly sized, and receives focus cleanly while virtualized instances load.
 */
class DisplayAnchorActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0E14"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                TextView(this@DisplayAnchorActivity).apply {
                    text = "Starting Roblox..."
                    textSize = 13f
                    setTextColor(Color.parseColor("#6B7280"))
                    gravity = Gravity.CENTER
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Keep anchor pinned on its VirtualDisplay
    }
}
