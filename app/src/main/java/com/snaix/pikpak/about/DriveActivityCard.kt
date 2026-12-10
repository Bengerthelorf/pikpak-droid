package com.snaix.pikpak.about

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*

internal class DriveActivityCard @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    private val summary = context.label(size = 22f).apply { setTypeface(typeface, Typeface.BOLD) }
    private val range = context.label(size = 13f, secondary = true)
    internal val heatmap = DriveActivityHeatmap(context)
    private val selection = context.label(size = 14f).apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val source = context.label(size = 12f, secondary = true)
    private val cache = context.button(context.getString(R.string.ui_directory_cache)) { openDirectoryCache() }
    private val legend = context.row().apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(context.label(context.getString(R.string.about_activity_less), 12f, secondary = true),
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(5) })
        for (level in 0..4) {
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(2).toFloat()
                    setColor(heatmap.tone(level))
                }
            }, LayoutParams(context.dp(9), context.dp(9)).apply { marginEnd = context.dp(3) })
        }
        addView(context.label(context.getString(R.string.about_activity_more), 12f, secondary = true),
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(2) })
    }
    var openDirectoryCache: () -> Unit = {}

    init {
        orientation = VERTICAL
        background = context.themedCardBackground()
        val padding = context.dp(16)
        setPaddingRelative(padding, padding, padding, padding)
        addRow(context.label(context.getString(R.string.about_activity_title), 17f).apply {
            setTypeface(typeface, Typeface.BOLD)
        }, 0)
        addRow(summary, 10)
        addRow(range, 2)
        addRow(FrameLayout(context).apply {
            addView(heatmap, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(cache, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }, 12)
        addRow(legend, 9)
        addRow(selection, 5)
        addRow(source, 4)
        listOf(summary, range, selection).forEach { it.reserveTextLines(1) }
        source.reserveTextLines(2)
        heatmap.onDaySelected = { selection.text = it }
        showMessage(R.string.about_activity_sign_in)
    }

    private fun addRow(view: View, marginTop: Int) {
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(marginTop)
        })
    }

    fun showMessage(message: Int, showCache: Boolean = false) {
        listOf(summary, range, heatmap, legend, selection).forEach { it.visibility = INVISIBLE }
        source.setText(message)
        cache.showWhen(showCache)
    }

    fun showActivity(activity: DriveActivity) {
        summary.text = resources.getQuantityString(R.plurals.about_activity_count, activity.total, activity.total)
        range.text = resources.getQuantityString(R.plurals.about_activity_range, activity.activeDays,
            DRIVE_ACTIVITY_WEEKS, activity.activeDays)
        source.setText(if (activity.incomplete) R.string.about_activity_incomplete else R.string.about_activity_source)
        listOf(summary, range, heatmap, legend, selection).forEach { it.visibility = VISIBLE }
        cache.visibility = GONE
        heatmap.display(activity)
    }
}
