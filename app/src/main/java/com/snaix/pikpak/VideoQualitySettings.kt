package com.snaix.pikpak

import android.content.res.ColorStateList
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

internal data class VideoTarget(val shortEdge: Int) {
    val name get() = shortEdge.toString()
    fun title(context: Context) = when (this) {
        None -> context.getString(R.string.video_none)
        Window -> context.getString(R.string.video_window)
        Source -> context.getString(R.string.video_source)
        else -> "${shortEdge}p"
    }

    companion object {
        val None = VideoTarget(-2)
        val Window = VideoTarget(-1)
        val Source = VideoTarget(0)

        fun read(value: String?): VideoTarget? = when (value) {
            "Window" -> Window
            "Source" -> Source
            "Hd" -> VideoTarget(1080)
            "Qhd" -> VideoTarget(1440)
            "Uhd" -> VideoTarget(2160)
            else -> value?.toIntOrNull()?.takeIf { it in -2..2160 }?.let(::VideoTarget)
        }
    }
}

internal class VideoQualitySettings(private val prefs: SharedPreferences) {
    var mode: VideoPreset
        get() = when (val saved = prefs.getString("video_processing_mode", null)) {
            VideoPreset.Native.name -> VideoPreset.PowerSave
            else -> VideoPreset.entries.find { it.name == saved } ?: VideoPreset.Auto
        }
        set(value) { prefs.edit().putString("video_processing_mode", value.name).apply() }

    fun target(sourceKey: String): VideoTarget? = VideoTarget.read(prefs.getString("video_output.$sourceKey", null))
    fun save(sourceKey: String, target: VideoTarget) { prefs.edit().putString("video_output.$sourceKey", target.name).apply() }

    fun targets(edge: Int?, saved: VideoTarget?, supported: Boolean): List<VideoTarget> {
        if (!supported) return listOf(VideoTarget.None)
        return buildList {
            add(VideoTarget.None)
            add(VideoTarget.Window)
            if (mode !in setOf(VideoPreset.Efficient, VideoPreset.PowerSave)) add(VideoTarget.Source)
            val edges = listOf(480, 720, 1080, 1440, 2160).filter {
                edge == null || it > edge || mode == VideoPreset.PowerSave && it < edge
            }
            (edges + listOfNotNull(saved?.shortEdge?.takeIf { it > 0 })).distinct().sorted().mapTo(this, ::VideoTarget)
        }
    }
}

internal fun VideoPreset.description() = when (this) {
    VideoPreset.Native -> R.string.video_none
    VideoPreset.PowerSave -> R.string.video_mode_power_detail
    VideoPreset.Auto -> R.string.video_mode_auto_detail
    VideoPreset.Efficient -> R.string.video_mode_efficient_detail
    VideoPreset.Balanced -> R.string.video_mode_balanced_detail
    VideoPreset.Cinema -> R.string.video_mode_cinema_detail
    VideoPreset.Animation -> R.string.video_mode_animation_detail
}

internal fun chooseProcessingMode(context: Context, settings: VideoQualitySettings, changed: () -> Unit) {
    val modes = VideoPreset.entries.filter { it != VideoPreset.Native }
    val rows = object : ArrayAdapter<VideoPreset>(context, android.R.layout.simple_list_item_2, modes) {
        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val row = convertView ?: android.view.LayoutInflater.from(context).inflate(android.R.layout.simple_list_item_2, parent, false)
            val mode = getItem(position)!!
            row.findViewById<TextView>(android.R.id.text1).apply {
                text = context.getString(mode.label)
                setTextColor(context.themeColor(if (mode == settings.mode) androidx.appcompat.R.attr.colorAccent else android.R.attr.textColorPrimary))
            }
            row.findViewById<TextView>(android.R.id.text2).apply { setText(mode.description()); isSingleLine = false; maxLines = 5 }
            row.isSelected = mode == settings.mode
            row.minimumHeight = context.dp(64)
            row.layoutParams?.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            row.setPadding(context.dp(20), context.dp(8), context.dp(16), context.dp(8))
            return row
        }
    }
    AlertDialog.Builder(context).setTitle(R.string.video_processing_mode).setAdapter(rows) { _, index ->
        settings.mode = modes[index]
        changed()
    }.setNegativeButton(android.R.string.cancel, null).show()
}

internal data class QualityInput(val source: PlaybackSource, val title: String, val edge: Int?,
    val key: String, val supported: Boolean)

private class RoutingColumns(context: Context) : LinearLayout(context) {
    val left = LinearLayout(context).apply { orientation = VERTICAL }
    val right = LinearLayout(context).apply { orientation = VERTICAL }
    var from: RadioButton? = null
    var to: RadioButton? = null
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = context.dp(2).toFloat()
        color = context.themeColor(androidx.appcompat.R.attr.colorAccent)
    }
    private val curve = Path()
    private val bounds = Rect()

    init {
        orientation = HORIZONTAL
        addView(left, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(View(context), LayoutParams(context.dp(40), 1))
        addView(right, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }

    override fun dispatchDraw(canvas: Canvas) {
        val start = from
        val end = to
        if (start != null && end != null && start.isLaidOut && end.isLaidOut) {
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            start.getDrawingRect(bounds)
            offsetDescendantRectToMyCoords(start, bounds)
            val radius = context.dp(9).toFloat()
            val marker = start.compoundDrawablesRelative[2]
            val inset = start.paddingEnd + (marker?.intrinsicWidth ?: 0) / 2f - radius
            val x1 = if (rtl) bounds.left + inset else bounds.right - inset
            val y1 = bounds.exactCenterY()
            end.getDrawingRect(bounds)
            offsetDescendantRectToMyCoords(end, bounds)
            val endInset = (end.buttonDrawable?.intrinsicWidth ?: 0) / 2f - radius
            val x2 = if (rtl) bounds.right - endInset else bounds.left + endInset
            val mid = (x1 + x2) / 2
            curve.reset()
            curve.moveTo(x1, y1)
            curve.cubicTo(mid, y1, mid, bounds.exactCenterY(), x2, bounds.exactCenterY())
            canvas.drawPath(curve, ink)
        }
        super.dispatchDraw(canvas)
    }
}

internal fun showQualityRouting(context: Context, inputs: List<QualityInput>, active: PlaybackSource,
    settings: VideoQualitySettings, apply: (QualityInput, VideoTarget?) -> Unit) {
    if (inputs.isEmpty()) return
    var current = inputs.find { it.source == active } ?: inputs.first()
    var selected = VideoTarget.None
    val changes = mutableMapOf<String, VideoTarget>()
    val columns = RoutingColumns(context)
    val form = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
        addView(columns)
    }
    fun button(parent: LinearLayout, title: String, checked: Boolean, click: () -> Unit): RadioButton {
        return RadioButton(context).apply {
            text = title
            minHeight = context.dp(48)
            val accent = context.themeColor(androidx.appcompat.R.attr.colorAccent)
            val tint = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, context.themeColor(android.R.attr.textColorSecondary)))
            if (parent === columns.left) {
                val marker = buttonDrawable?.mutate()
                buttonDrawable = null
                marker?.setTintList(tint)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, marker, null)
            } else buttonTintList = tint
            isChecked = checked
            setOnClickListener { click() }
            parent.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
    }
    fun render() {
        columns.from = null; columns.to = null
        columns.left.removeAllViews(); columns.right.removeAllViews()
        columns.left.addView(context.label(context.getString(R.string.video_source_column), 14f, true))
        columns.right.addView(context.label(context.getString(R.string.video_target), 14f, true))
        inputs.forEach { input ->
            val row = button(columns.left, input.title, input == current) { current = input; render() }
            if (input == current) columns.from = row
        }
        val saved = changes[current.key] ?: settings.target(current.key)
        val targets = settings.targets(current.edge, saved, current.supported)
        selected = saved?.takeIf(targets::contains) ?: VideoTarget.None
        targets.forEach { output ->
            val row = button(columns.right, output.title(context), selected == output) {
                changes[current.key] = output; render()
            }
            if (output != VideoTarget.None && selected == output) columns.to = row
        }
        if (targets.size > 1) columns.right.addView(android.widget.Button(context).apply {
            setText(R.string.video_custom_size)
            setOnClickListener {
                val field = EditText(context).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER
                    hint = context.getString(R.string.video_custom_hint)
                    isSingleLine = true
                }
                val box = AlertDialog.Builder(context).setTitle(R.string.video_custom_size).setView(field)
                    .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, null).show()
                box.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val edge = field.text.toString().toIntOrNull()
                    if (edge == null || edge !in 1..2160) field.error = context.getString(R.string.video_custom_hint)
                    else { changes[current.key] = VideoTarget(edge); box.dismiss(); render() }
                }
            }
        })
        columns.invalidate()
    }
    val modeButton = android.widget.Button(context)
    fun updateMode() { modeButton.text = context.getString(settings.mode.label) }
    updateMode()
    modeButton.setOnClickListener { chooseProcessingMode(context, settings) { render(); updateMode() } }
    form.addView(modeButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
    render()
    AlertDialog.Builder(context).setTitle(R.string.ui_quality).setView(ScrollView(context).apply { addView(form) })
        .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
            changes.forEach(settings::save)
            apply(current, changes[current.key])
        }.show()
}
