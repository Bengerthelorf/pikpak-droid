package com.snaix.pikpak.player.danmaku

import android.content.Context
import android.content.SharedPreferences
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.controlTouchSize
import com.snaix.pikpak.ui.dp

internal fun Context.danmakuPreferences(): SharedPreferences =
    getSharedPreferences("danmaku_display", Context.MODE_PRIVATE)

internal data class DanmakuAppearance(
    val scrolling: Boolean,
    val top: Boolean,
    val bottom: Boolean,
    val fontSize: Int,
    val opacity: Int,
    val area: Int,
    val seconds: Int,
) {
    fun shows(mode: Int): Boolean = when (mode) {
        1 -> scrolling
        4 -> bottom
        5 -> top
        else -> false
    }

    companion object {
        fun read(prefs: SharedPreferences) = DanmakuAppearance(
            prefs.getBoolean("scrolling", true),
            prefs.getBoolean("top", true),
            prefs.getBoolean("bottom", true),
            prefs.getInt("font_size", 18).coerceIn(12, 30),
            prefs.getInt("opacity", 100).coerceIn(10, 100),
            prefs.getInt("area", 55).coerceIn(20, 100),
            prefs.getInt("scroll_seconds", 6).coerceIn(3, 10),
        )
    }
}

internal const val AUTO_DANMAKU = "auto_library_danmaku"

internal fun addDanmakuSettings(screen: PreferenceScreen) {
    val context = screen.context
    val prefs = context.danmakuPreferences()
    screen.addPreference(SwitchPreferenceCompat(context).apply {
        key = AUTO_DANMAKU
        isPersistent = false
        isIconSpaceReserved = false
        setTitle(R.string.danmaku_auto)
        setSummary(R.string.danmaku_auto_summary)
        isChecked = prefs.getBoolean(AUTO_DANMAKU, true)
        setOnPreferenceChangeListener { _, value ->
            prefs.edit().putBoolean(AUTO_DANMAKU, value as Boolean).apply()
            true
        }
    })
    screen.addPreference(Preference(context).apply {
        key = "danmaku_appearance"
        setTitle(R.string.danmaku_appearance)
        setSummary(R.string.danmaku_appearance_summary)
        isPersistent = false
        isIconSpaceReserved = false
        setOnPreferenceClickListener { showDanmakuAppearance(context); true }
    })
}

internal fun showDanmakuAppearance(context: Context) {
    val prefs = context.danmakuPreferences()
    val current = DanmakuAppearance.read(prefs)
    val form = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(24), context.dp(8), context.dp(24), context.dp(8))
    }
    fun check(label: Int, value: Boolean) = AppCompatCheckBox(context).apply {
        setText(label)
        isChecked = value
        minHeight = context.dp(48)
        form.addView(this)
    }
    fun slider(label: Int, summary: Int, range: IntRange, value: Int): AppCompatSeekBar {
        val title = TextView(context).apply {
            text = context.getString(summary, value)
            setPadding(0, context.dp(12), 0, 0)
        }
        form.addView(title)
        val control = AppCompatSeekBar(context).apply {
            contentDescription = context.getString(label)
            max = range.last - range.first
            progress = value - range.first
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    title.text = context.getString(summary, progress + range.first)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        form.addView(control, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.controlTouchSize))
        return control
    }
    val scrolling = check(R.string.danmaku_scrolling, current.scrolling)
    val top = check(R.string.danmaku_top, current.top)
    val bottom = check(R.string.danmaku_bottom, current.bottom)
    val fontSize = slider(R.string.danmaku_font_size, R.string.danmaku_font_size_value, 12..30, current.fontSize)
    val opacity = slider(R.string.danmaku_opacity, R.string.danmaku_opacity_value, 10..100, current.opacity)
    val area = slider(R.string.danmaku_area, R.string.danmaku_area_value, 20..100, current.area)
    val seconds = slider(R.string.danmaku_scroll_duration, R.string.danmaku_scroll_duration_value, 3..10, current.seconds)
    AlertDialog.Builder(context).setTitle(R.string.danmaku_appearance)
        .setView(ScrollView(context).apply { addView(form) })
        .setNegativeButton(R.string.ui_cancel, null)
        .setPositiveButton(R.string.ui_done) { _, _ ->
            prefs.edit().putBoolean("scrolling", scrolling.isChecked)
                .putBoolean("top", top.isChecked).putBoolean("bottom", bottom.isChecked)
                .putInt("font_size", fontSize.progress + 12).putInt("opacity", opacity.progress + 10)
                .putInt("area", area.progress + 20).putInt("scroll_seconds", seconds.progress + 3).apply()
        }.show()
}
