package com.kenshi.multimanager.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.kenshi.multimanager.model.UiLookTheme

class Palette(
    val bg: Int,
    val surface: Int,
    val surface2: Int,
    val border: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val onAccent: Int,
    val green: Int,
    val red: Int,
    val amber: Int,
    val blue: Int
)

object Themes {
    fun of(look: UiLookTheme): Palette = when (look) {
        UiLookTheme.NIGHT -> Palette(
            bg = Color.parseColor("#0C0E13"),
            surface = Color.parseColor("#14171E"),
            surface2 = Color.parseColor("#1A1E27"),
            border = Color.parseColor("#232834"),
            text = Color.parseColor("#F1F3F7"),
            muted = Color.parseColor("#8B93A4"),
            accent = Color.parseColor("#EAE3D2"),
            onAccent = Color.parseColor("#14161B"),
            green = Color.parseColor("#34D399"),
            red = Color.parseColor("#F87171"),
            amber = Color.parseColor("#FBBF24"),
            blue = Color.parseColor("#5B8CFF")
        )
        UiLookTheme.CLASSIC -> Palette(
            bg = Color.parseColor("#0A0C1B"),
            surface = Color.parseColor("#12152B"),
            surface2 = Color.parseColor("#191D3A"),
            border = Color.parseColor("#262B52"),
            text = Color.parseColor("#F4F5FF"),
            muted = Color.parseColor("#8E94C0"),
            accent = Color.parseColor("#6366F1"),
            onAccent = Color.parseColor("#FFFFFF"),
            green = Color.parseColor("#34D399"),
            red = Color.parseColor("#F87171"),
            amber = Color.parseColor("#FBBF24"),
            blue = Color.parseColor("#818CF8")
        )
    }
}

/** Small programmatic view kit: no Material insets, no clipped button text. */
class UiKit(val ctx: Context, val p: Palette) {

    private val density = ctx.resources.displayMetrics.density

    fun dp(v: Int): Int = (v * density).toInt()

    fun rounded(fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(strokeDp), stroke)
        }
    }

    fun lp(w: Int, h: Int, weight: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight)

    fun match() = ViewGroup.LayoutParams.MATCH_PARENT
    fun wrap() = ViewGroup.LayoutParams.WRAP_CONTENT

    fun vbox(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun hbox(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun text(
        s: CharSequence,
        sizeSp: Float = 13f,
        color: Int = p.text,
        bold: Boolean = false
    ): TextView = TextView(ctx).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun muted(s: CharSequence, sizeSp: Float = 11.5f): TextView = text(s, sizeSp, p.muted)

    fun sectionLabel(s: String): TextView = text(s.uppercase(), 10.5f, p.muted, true).apply {
        letterSpacing = 0.08f
        setPadding(dp(4), dp(18), 0, dp(8))
    }

    fun title(s: String): TextView = text(s, 22f, p.text, true)

    /** Text-based button (never clips). kind: 0 = filled accent, 1 = outlined, 2 = danger, 3 = ghost */
    fun button(label: String, kind: Int = 1, onClick: () -> Unit): TextView {
        val fill: Int
        val fg: Int
        val stroke: Int
        when (kind) {
            0 -> { fill = p.accent; fg = p.onAccent; stroke = 0 }
            2 -> { fill = Color.parseColor("#3A1A1D"); fg = p.red; stroke = Color.parseColor("#5A2428") }
            3 -> { fill = Color.TRANSPARENT; fg = p.muted; stroke = 0 }
            else -> { fill = p.surface2; fg = p.text; stroke = p.border }
        }
        return TextView(ctx).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            minHeight = dp(38)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rounded(fill, 10, stroke)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun card(padDp: Int = 14): LinearLayout = vbox().apply {
        background = rounded(p.surface, 14, p.border)
        setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
    }

    /** Tappable settings row: title + subtitle + trailing value. */
    fun settingRow(title: String, sub: String?, value: String?, onClick: () -> Unit): LinearLayout {
        return hbox().apply {
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isClickable = true
            setOnClickListener { onClick() }
            val col = vbox()
            col.addView(text(title, 13.5f, p.text, true))
            if (!sub.isNullOrBlank()) {
                col.addView(muted(sub, 11f).apply { setPadding(0, dp(2), 0, 0) })
            }
            addView(col, lp(0, wrap(), 1f))
            if (!value.isNullOrBlank()) {
                addView(muted(value + "  \u203A", 11.5f))
            } else {
                addView(muted("\u203A", 14f))
            }
        }
    }

    fun divider(): View = View(ctx).apply {
        setBackgroundColor(p.border)
        layoutParams = lp(match(), 1)
    }

    fun switchRow(
        title: String,
        sub: String?,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        return hbox().apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            val col = vbox()
            col.addView(text(title, 13.5f, p.text, true))
            if (!sub.isNullOrBlank()) {
                col.addView(muted(sub, 11f).apply { setPadding(0, dp(2), 0, 0) })
            }
            addView(col, lp(0, wrap(), 1f))
            val sw = SwitchCompat(ctx).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, v -> onChange(v) }
            }
            addView(sw)
        }
    }

    fun input(hint: String, value: String = "", numeric: Boolean = false, multiline: Boolean = false): EditText {
        return EditText(ctx).apply {
            setText(value)
            setHint(hint)
            setHintTextColor(p.muted)
            setTextColor(p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = rounded(p.bg, 10, p.border)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (numeric) {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else if (multiline) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 4
                gravity = Gravity.TOP or Gravity.START
            } else {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setSingleLine(true)
            }
        }
    }

    /** Segmented selector. Returns the container; onSelect(index). */
    fun segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit): View {
        val container = hbox().apply {
            background = rounded(p.surface, 12, p.border)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val tabs = ArrayList<TextView>()
        fun paint(sel: Int) {
            tabs.forEachIndexed { i, t ->
                if (i == sel) {
                    t.background = rounded(p.surface2, 9, p.border)
                    t.setTextColor(p.text)
                } else {
                    t.background = null
                    t.setTextColor(p.muted)
                }
            }
        }
        options.forEachIndexed { i, label ->
            val t = TextView(ctx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                includeFontPadding = false
                setSingleLine(true)
                setPadding(dp(14), dp(9), dp(14), dp(9))
                setOnClickListener {
                    paint(i)
                    onSelect(i)
                }
            }
            tabs.add(t)
            container.addView(t, lp(0, wrap(), 1f))
        }
        paint(selected)
        return container
    }

    fun hscroll(child: View): HorizontalScrollView = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(child)
    }

    fun vscroll(child: View): ScrollView = ScrollView(ctx).apply {
        isVerticalScrollBarEnabled = false
        addView(child)
    }

    /**
     * Midnight-style sheet dialog. actions are (label, kind, handler returning true to dismiss).
     */
    fun sheet(
        title: String,
        subtitle: String? = null,
        body: View? = null,
        actions: List<SheetAction> = listOf(SheetAction("Done", 0) { true })
    ): Dialog {
        val dialog = Dialog(ctx)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = vbox().apply {
            background = rounded(p.surface, 18, p.border)
            setPadding(dp(18), dp(18), dp(18), dp(14))
        }
        root.addView(text(title, 18f, p.text, true))
        if (!subtitle.isNullOrBlank()) {
            root.addView(muted(subtitle, 12f).apply { setPadding(0, dp(4), 0, 0) })
        }
        if (body != null) {
            val holder = vbox()
            holder.setPadding(0, dp(14), 0, dp(4))
            holder.addView(body)
            val sv = vscroll(holder)
            root.addView(sv, lp(match(), wrap()))
        }
        val bar = hbox().apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        for (a in actions) {
            val b = button(a.label, a.kind) {
                if (a.handler()) dialog.dismiss()
            }
            val params = lp(wrap(), wrap())
            params.marginStart = dp(8)
            bar.addView(b, params)
        }
        root.addView(bar, lp(match(), wrap()))
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val maxW = dp(440)
            val screenW = ctx.resources.displayMetrics.widthPixels - dp(28)
            setLayout(minOf(maxW, screenW), ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return dialog
    }

    fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        lateinit var dlg: Dialog
        val box = vbox()
        items.forEachIndexed { i, (label, action) ->
            val isDanger = label.startsWith("Remove") || label.startsWith("Delete")
            val row = text(label, 14f, if (isDanger) p.red else p.text).apply {
                setPadding(dp(4), dp(13), dp(4), dp(13))
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            box.addView(row)
            if (i < items.lastIndex) box.addView(divider())
        }
        dlg = sheet(title, null, box, listOf(SheetAction("Cancel", 3) { true }))
        dlg.show()
    }
}

class SheetAction(val label: String, val kind: Int = 1, val handler: () -> Boolean)
