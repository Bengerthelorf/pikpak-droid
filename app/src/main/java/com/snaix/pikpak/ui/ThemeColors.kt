package com.snaix.pikpak.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.R

internal fun Context.themeColor(attr: Int, fallback: Int = Color.BLACK): Int {
    val value = TypedValue()
    if (!theme.resolveAttribute(attr, value, true)) return fallback
    return if (value.resourceId != 0) runCatching { getColor(value.resourceId) }.getOrDefault(fallback) else value.data
}

internal fun Context.accentColor(fallback: Int = Color.BLACK): Int = themeColor(androidx.appcompat.R.attr.colorAccent, fallback)

internal fun Context.contentTextColors(secondary: Boolean = false): ColorStateList? {
    val colors = obtainStyledAttributes(R.styleable.WorkspaceText)
    return try {
        val primary = colors.getColorStateList(R.styleable.WorkspaceText_android_textColorPrimary)
        val muted = colors.getColorStateList(R.styleable.WorkspaceText_android_textColorSecondary)
        if (!secondary || primary == null || muted == null) return if (secondary) muted ?: primary else primary
        // Small supporting text keeps the theme's neutral hue with more contrast.
        val enabled = ColorUtils.blendARGB(muted.defaultColor, primary.defaultColor, 0.24f)
        val disabled = intArrayOf(-android.R.attr.state_enabled)
        ColorStateList(arrayOf(disabled, intArrayOf()), intArrayOf(muted.getColorForState(disabled, enabled), enabled))
    } finally {
        colors.recycle()
    }
}

internal fun Context.raisedSurfaceColor(): Int {
    val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val background = themeColor(android.R.attr.colorBackground)
    val ink = contentTextColors()?.defaultColor ?: themeColor(android.R.attr.textColorPrimary)
    return ColorUtils.blendARGB(background, ink, if (dark) 0.065f else 0.035f)
}

internal fun Context.themedCardBackground(accented: Boolean = false): GradientDrawable {
    val surface = raisedSurfaceColor()
    val ink = contentTextColors()?.defaultColor ?: themeColor(android.R.attr.textColorPrimary)
    val tint = ColorUtils.blendARGB(surface, accentColor(), if (accented) 0.16f else 0.025f)
    return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(tint, surface)).apply {
        cornerRadius = dp(26).toFloat()
        setStroke(dp(1), ColorUtils.blendARGB(surface, ink, 0.085f))
    }
}
