package io.conah.mta

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 零第三方依赖的 Google Material You 3 (Monet 动态取色) 设计系统：
 *  - 直接读取 Android 12+ 系统壁纸 Monet 调色板 (android.R.color.system_accent1/2/3 & system_neutral1/2)
 *  - 自动适配浅色与深色主题，与系统设置/Pixel 原生应用视觉完全一致
 */
class M3Theme(private val context: Context) {

    val isDark: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun sys(resId: Int, fallback: Int): Int =
        runCatching { context.getColor(resId) }.getOrDefault(fallback)

    val primary: Int = if (isDark) sys(android.R.color.system_accent1_200, 0xFFA8C7FA.toInt())
    else sys(android.R.color.system_accent1_600, 0xFF0B57D0.toInt())

    val onPrimary: Int = if (isDark) sys(android.R.color.system_accent1_800, 0xFF062E6F.toInt())
    else Color.WHITE

    val primaryContainer: Int = if (isDark) sys(android.R.color.system_accent1_700, 0xFF0842A0.toInt())
    else sys(android.R.color.system_accent1_100, 0xFFD3E3FD.toInt())

    val onPrimaryContainer: Int = if (isDark) sys(android.R.color.system_accent1_100, 0xFFD3E3FD.toInt())
    else sys(android.R.color.system_accent1_900, 0xFF041E49.toInt())

    val secondaryContainer: Int = if (isDark) sys(android.R.color.system_accent2_700, 0xFF33495E.toInt())
    else sys(android.R.color.system_accent2_100, 0xFFC2E7FF.toInt())

    val onSecondaryContainer: Int = if (isDark) sys(android.R.color.system_accent2_100, 0xFFD2E5F5.toInt())
    else sys(android.R.color.system_accent2_900, 0xFF001D35.toInt())

    val tertiaryContainer: Int = if (isDark) sys(android.R.color.system_accent3_700, 0xFF0F5223.toInt())
    else sys(android.R.color.system_accent3_100, 0xFFC4EED0.toInt())

    val onTertiaryContainer: Int = if (isDark) sys(android.R.color.system_accent3_100, 0xFFC4EED0.toInt())
    else sys(android.R.color.system_accent3_900, 0xFF072711.toInt())

    val errorContainer: Int = if (isDark) 0xFF8C1D18.toInt() else 0xFFF9DEDC.toInt()
    val onErrorContainer: Int = if (isDark) 0xFFF9DEDC.toInt() else 0xFF410E0B.toInt()

    val surface: Int = if (isDark) sys(android.R.color.system_neutral1_900, 0xFF111318.toInt())
    else sys(android.R.color.system_neutral1_10, 0xFFF7F9FC.toInt())

    val surfaceContainerLow: Int = if (isDark) blend(surface, Color.WHITE, 0.05f)
    else sys(android.R.color.system_neutral1_50, 0xFFF0F4F9.toInt())

    val surfaceContainer: Int = if (isDark) blend(surface, Color.WHITE, 0.09f)
    else Color.WHITE

    val surfaceContainerHigh: Int = if (isDark) blend(surface, Color.WHITE, 0.14f)
    else sys(android.R.color.system_neutral1_100, 0xFFE9EEF6.toInt())

    val onSurface: Int = if (isDark) sys(android.R.color.system_neutral1_100, 0xFFE2E2E9.toInt())
    else sys(android.R.color.system_neutral1_900, 0xFF1F1F1F.toInt())

    val onSurfaceVariant: Int = if (isDark) sys(android.R.color.system_neutral2_200, 0xFFC4C6D0.toInt())
    else sys(android.R.color.system_neutral2_700, 0xFF444746.toInt())

    val outline: Int = if (isDark) sys(android.R.color.system_neutral2_400, 0xFF8E9099.toInt())
    else sys(android.R.color.system_neutral2_500, 0xFF747775.toInt())

    val outlineVariant: Int = if (isDark) sys(android.R.color.system_neutral2_700, 0xFF44474F.toInt())
    else sys(android.R.color.system_neutral2_200, 0xFFC4C7C5.toInt())

    fun dp(v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    fun roundedBg(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0 && strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    fun rippleBg(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): RippleDrawable {
        val rippleColor = if (isDark) 0x33FFFFFF else 0x22000000
        return RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            roundedBg(fill, radiusDp, strokeColor, strokeDp),
            roundedBg(Color.BLACK, radiusDp)
        )
    }

    fun card(fill: Int = surfaceContainer, padH: Int = 18, padV: Int = 16): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(fill, 24, withAlpha(outlineVariant, 90), 1)
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
        }

    fun pillButton(
        text: String,
        filled: Boolean = true,
        tonal: Boolean = false,
        outlined: Boolean = false,
        danger: Boolean = false,
        small: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        val (bg, fg, stroke) = when {
            danger -> Triple(errorContainer, onErrorContainer, 0)
            outlined -> Triple(Color.TRANSPARENT, primary, outline)
            tonal -> Triple(secondaryContainer, onSecondaryContainer, 0)
            filled -> Triple(primary, onPrimary, 0)
            else -> Triple(Color.TRANSPARENT, primary, 0)
        }
        return TextView(context).apply {
            this.text = text
            textSize = if (small) 12.5f else 14f
            setTextColor(fg)
            setTypeface(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = rippleBg(bg, 999, stroke, if (stroke != 0) 1 else 0)
            val ph = dp(if (small) 14 else 20)
            val pv = dp(if (small) 8 else 11)
            setPadding(ph, pv, ph, pv)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun chip(text: String, bg: Int = secondaryContainer, fg: Int = onSecondaryContainer): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(fg)
            setTypeface(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
            background = roundedBg(bg, 999)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }

    fun divider(): View = View(context).apply {
        setBackgroundColor(withAlpha(outlineVariant, 90))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        }
    }

    companion object {
        fun withAlpha(color: Int, alpha: Int): Int =
            (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

        fun blend(c1: Int, c2: Int, ratio: Float): Int {
            val inv = 1f - ratio
            val r = (Color.red(c1) * inv + Color.red(c2) * ratio).toInt()
            val g = (Color.green(c1) * inv + Color.green(c2) * ratio).toInt()
            val b = (Color.blue(c1) * inv + Color.blue(c2) * ratio).toInt()
            return Color.rgb(r, g, b)
        }
    }
}
