package dev.nzvora.linkora.extension.hooklab

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

data class HookLabPalette(
    val bg: Int,
    val fg: Int,
    val muted: Int,
    val card: Int,
    val cardAlt: Int,
    val border: Int,
    val primary: Int,
    val primaryFg: Int,
    val primarySoft: Int,
    val success: Int,
    val successBg: Int,
    val warn: Int,
    val warnBg: Int,
    val err: Int,
    val errBg: Int,
) {
    fun statusColors(code: Int): Pair<Int, Int> = when {
        code >= 500 -> err to errBg
        code >= 400 -> warn to warnBg
        else -> success to successBg
    }

    fun methodColors(method: String): Pair<Int, Int> = when (method) {
        "POST" -> primary to primarySoft
        "GET" -> success to successBg
        "DELETE" -> err to errBg
        else -> warn to warnBg
    }

    companion object {
        fun forDarkMode(dark: Boolean): HookLabPalette = if (dark) {
            HookLabPalette(
                bg = 0xFF111318.toInt(),
                fg = 0xFFE2E2E9.toInt(),
                muted = 0xFF9EA3B0.toInt(),
                card = 0xFF1D1F24.toInt(),
                cardAlt = 0xFF262930.toInt(),
                border = 0xFF363944.toInt(),
                primary = 0xFFC97A81.toInt(),
                primaryFg = 0xFF1B0B0D.toInt(),
                primarySoft = 0xFF3A1F22.toInt(),
                success = 0xFF81C995.toInt(),
                successBg = 0xFF173322.toInt(),
                warn = 0xFFFDD663.toInt(),
                warnBg = 0xFF362C12.toInt(),
                err = 0xFFF2B8B5.toInt(),
                errBg = 0xFF4B1D1B.toInt(),
            )
        } else {
            HookLabPalette(
                bg = 0xFFF7F8F6.toInt(),
                fg = 0xFF202421.toInt(),
                muted = 0xFF687169.toInt(),
                card = 0xFFFFFFFF.toInt(),
                cardAlt = 0xFFF0F2EF.toInt(),
                border = 0xFFD8DDD8.toInt(),
                primary = 0xFF813C42.toInt(),
                primaryFg = 0xFFFFFFFF.toInt(),
                primarySoft = 0xFFF5E9EA.toInt(),
                success = 0xFF267553.toInt(),
                successBg = 0xFFE6F3EC.toInt(),
                warn = 0xFF8F5400.toInt(),
                warnBg = 0xFFFFF3DC.toInt(),
                err = 0xFFB3261E.toInt(),
                errBg = 0xFFFDECEC.toInt(),
            )
        }
    }
}

class HookLabUiKit(private val context: Context) {
    fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics,
    ).toInt()

    fun roundedBox(
        fillColor: Int,
        strokeColor: Int? = null,
        radiusDp: Int = 16,
        strokeDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    fun card(p: HookLabPalette, bgColor: Int = p.card, strokeColor: Int = p.border): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(bgColor, strokeColor, radiusDp = 16)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

    fun row(gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
    }

    fun label(
        text: String,
        color: Int,
        sizeSp: Float = 13f,
        bold: Boolean = false,
        mono: Boolean = false,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = when {
            mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            mono -> Typeface.MONOSPACE
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
    }

    fun singleLine(tv: TextView): TextView = tv.apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    fun pill(text: String, fg: Int, bg: Int, mono: Boolean = false): TextView =
        label(text, fg, sizeSp = 12f, bold = true, mono = mono).apply {
            background = roundedBox(bg, radiusDp = 999)
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }

    fun button(
        text: String,
        fg: Int,
        bg: Int,
        strokeColor: Int? = null,
        radiusDp: Int = 12,
        onClick: () -> Unit,
    ): Button = Button(context).apply {
        this.text = text
        isAllCaps = false
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        background = roundedBox(bg, strokeColor, radiusDp = radiusDp)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    fun input(
        p: HookLabPalette,
        hint: String,
        initial: String,
        mono: Boolean = false,
        minLines: Int = 1,
        maxLines: Int = 1,
    ): EditText = EditText(context).apply {
        this.hint = hint
        setText(initial)
        setTextColor(p.fg)
        setHintTextColor(p.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        background = roundedBox(p.cardAlt, p.border, radiusDp = 12)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        this.minLines = minLines
        this.maxLines = maxLines
        gravity = if (minLines > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL
    }

    fun spacer(heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    fun hSpacer(widthDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }
}
