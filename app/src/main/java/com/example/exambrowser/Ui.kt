package com.example.exambrowser

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Gaya tampilan: warna dan komponen sederhana yang dibuat lewat kode. */
object Ui {
    val PRIMARY = Color.parseColor("#4F46E5")
    val VIOLET = Color.parseColor("#7C3AED")
    val DARK = Color.parseColor("#312E81")
    val TEAL = Color.parseColor("#0D9488")
    val GREEN = Color.parseColor("#16A34A")
    val RED = Color.parseColor("#DC2626")
    val AMBER = Color.parseColor("#F59E0B")
    val BG = Color.parseColor("#EEF2FF")
    val INK = Color.parseColor("#1E1B4B")
    val MUTED = Color.parseColor("#6B7280")
    val LINE = Color.parseColor("#C7D2FE")

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(ctx: Context, fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(fill)
        d.cornerRadius = dp(ctx, radiusDp).toFloat()
        if (stroke != null) d.setStroke(dp(ctx, 1), stroke)
        return d
    }

    fun circle(fill: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(fill)
        return d
    }

    fun gradient(a: Int, b: Int, radiusDp: Int = 0, ctx: Context? = null): GradientDrawable {
        val d = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a, b))
        if (ctx != null && radiusDp > 0) d.cornerRadius = dp(ctx, radiusDp).toFloat()
        return d
    }

    /** Latar header dengan sudut bawah membulat. */
    fun headerBg(ctx: Context, a: Int = PRIMARY, b: Int = VIOLET): GradientDrawable {
        val d = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a, b))
        val r = dp(ctx, 28).toFloat()
        d.cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
        return d
    }

    fun card(ctx: Context): LinearLayout {
        val c = LinearLayout(ctx)
        c.orientation = LinearLayout.VERTICAL
        c.background = rounded(ctx, Color.WHITE, 20)
        c.setPadding(dp(ctx, 18), dp(ctx, 18), dp(ctx, 18), dp(ctx, 18))
        c.elevation = dp(ctx, 3).toFloat()
        return c
    }

    fun label(ctx: Context, text: String, sizeSp: Float = 15f, color: Int = INK, bold: Boolean = false): TextView {
        val t = TextView(ctx)
        t.text = text
        t.textSize = sizeSp
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        return t
    }

    fun button(ctx: Context, label: String, fill: Int = PRIMARY, textColor: Int = Color.WHITE, outlined: Boolean = false): Button {
        val b = Button(ctx)
        b.text = label
        b.setAllCaps(false)
        b.textSize = 16f
        b.setTextColor(if (outlined) fill else textColor)
        b.background = if (outlined) rounded(ctx, Color.TRANSPARENT, 14, fill) else rounded(ctx, fill, 14)
        b.stateListAnimator = null
        b.minimumHeight = dp(ctx, 48)
        b.setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10))
        b.gravity = Gravity.CENTER
        return b
    }

    fun smallButton(ctx: Context, label: String, fill: Int): Button {
        val b = button(ctx, label, fill)
        b.textSize = 12f
        b.minimumHeight = dp(ctx, 32)
        b.setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4))
        return b
    }

    fun field(ctx: Context, hint: String, uri: Boolean = false, password: Boolean = false): EditText {
        val e = EditText(ctx)
        e.hint = hint
        e.setHintTextColor(Color.parseColor("#9CA3AF"))
        e.setTextColor(INK)
        e.textSize = 16f
        e.inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            uri -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            else -> InputType.TYPE_CLASS_TEXT
        }
        e.setSingleLine()
        e.background = rounded(ctx, Color.parseColor("#F5F7FF"), 12, LINE)
        e.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        return e
    }
}
