package dev.personal.sessionhub

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

object Ui {
    val BG = 0xFF14101C.toInt()
    val SURFACE = 0xFF1F1A2B.toInt()
    val SURFACE2 = 0xFF2C2540.toInt()
    val ACCENT = 0xFFFF8FC8.toInt()
    val ON_ACCENT = 0xFF2A0B1C.toInt()
    val TEXT = 0xFFF3EDF7.toInt()
    val MUTED = 0xFFA99DB8.toInt()
    val OK = 0xFF81C995.toInt()
    val BAD = 0xFFF28B82.toInt()

    fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun round(ctx: Context, color: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(ctx, radiusDp).toFloat()
        return d
    }

    fun text(
        ctx: Context,
        s: String,
        size: Float = 14f,
        color: Int = TEXT,
        bold: Boolean = false
    ): TextView {
        val t = TextView(ctx)
        t.text = s
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    fun button(ctx: Context, label: String, filled: Boolean = false, onClick: () -> Unit): Button {
        val b = Button(ctx)
        b.text = label
        b.isAllCaps = false
        b.setTextColor(if (filled) ON_ACCENT else TEXT)
        b.background = round(ctx, if (filled) ACCENT else SURFACE2, 12)
        b.setPadding(dp(ctx, 6), dp(ctx, 8), dp(ctx, 6), dp(ctx, 8))
        b.textSize = 13f
        b.minHeight = 0
        b.minimumHeight = 0
        b.setOnClickListener { onClick() }
        return b
    }

    fun card(ctx: Context): LinearLayout {
        val c = LinearLayout(ctx)
        c.orientation = LinearLayout.VERTICAL
        c.background = round(ctx, SURFACE, 16)
        c.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        return c
    }
}
