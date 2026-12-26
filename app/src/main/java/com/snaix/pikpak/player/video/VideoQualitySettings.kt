package com.snaix.pikpak.player.video

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatRadioButton
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.edit
import com.snaix.pikpak.player.PlaybackQuality
import com.snaix.pikpak.player.PlaybackSource
import com.snaix.pikpak.player.qualityChoice
import com.snaix.pikpak.settings.PLAYBACK_DEFAULT_QUALITY
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*

internal data class VideoTarget(val shortEdge: Int) {
    val name get() = shortEdge.toString()
    fun title(context: Context) = when (this) {
        None -> context.getString(R.string.video_none)
        Window -> context.getString(R.string.video_window)
        Source -> context.getString(R.string.video_source)
        else -> "${shortEdge}p"
    }

    companion object {
        private val standardSizes = listOf(480, 720, 1080, 1440, 2160)
        val None = VideoTarget(-2)
        val Window = VideoTarget(-1)
        val Source = VideoTarget(0)

        fun suggested(edge: Int?): VideoTarget? {
            if (edge == null) return null
            return standardSizes.firstOrNull { it >= 1080 && it > edge }?.let(::VideoTarget) ?: Source
        }

        fun choices(edge: Int?, saved: VideoTarget?, supported: Boolean): List<VideoTarget> {
            if (!supported) return listOf(None)
            return listOf(None, Window, Source) + (standardSizes.filter { it != edge } +
                listOfNotNull(saved?.shortEdge?.takeIf { it > 0 })).distinct().sorted().map(::VideoTarget)
        }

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
    var defaultQuality: PlaybackQuality
        get() = PlaybackQuality.read(prefs.getString(PLAYBACK_DEFAULT_QUALITY, null))
        set(value) { prefs.edit { putString(PLAYBACK_DEFAULT_QUALITY, value.value) } }

    val mode: VideoPreset
        get() = when (val saved = prefs.getString("video_processing_mode", null)) {
            VideoPreset.Native.name, "Efficient" -> VideoPreset.PowerSave
            VideoPreset.Balanced.name -> VideoPreset.Auto
            else -> VideoPreset.entries.find { it.name == saved } ?: VideoPreset.Auto
        }
    val frameMultiplier get() = prefs.getInt("video_frame_multiplier", 1).coerceIn(1, 4)
    val sharpen get() = prefs.getBoolean("video_sharpen", false)

    fun target(sourceKey: String): VideoTarget? = VideoTarget.read(prefs.getString("video_output.$sourceKey", null))
    fun save(sourceKey: String, target: VideoTarget) { prefs.edit().putString("video_output.$sourceKey", target.name).apply() }

    fun saveProcessing(mode: VideoPreset, frameMultiplier: Int, targets: Map<String, VideoTarget> = emptyMap(),
        sharpen: Boolean = this.sharpen) {
        prefs.edit().putString("video_processing_mode", mode.name).putInt("video_frame_multiplier", frameMultiplier)
            .putBoolean("video_sharpen", sharpen)
            .apply { targets.forEach { (key, target) -> putString("video_output.$key", target.name) } }.apply()
    }
}

internal fun Context.frameInterpolationLabel(multiplier: Int): String =
    if (multiplier <= 1) getString(R.string.video_none) else getString(R.string.video_frame_multiplier, multiplier)

private fun VideoPreset.description() = when (this) {
    VideoPreset.Native -> R.string.video_none
    VideoPreset.PowerSave -> R.string.video_mode_power_detail
    VideoPreset.Auto -> R.string.video_mode_auto_detail
    VideoPreset.Balanced -> R.string.video_mode_balanced_detail
    VideoPreset.Cinema -> R.string.video_mode_cinema_detail
    VideoPreset.Animation -> R.string.video_mode_animation_detail
}

private fun chooseProcessingMode(context: Context, current: VideoPreset, changed: (VideoPreset) -> Unit) {
    val modes = listOf(VideoPreset.Auto, VideoPreset.PowerSave, VideoPreset.Cinema, VideoPreset.Animation)
    val rows = object : ArrayAdapter<VideoPreset>(context, android.R.layout.simple_list_item_2, modes) {
        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val row = convertView ?: android.view.LayoutInflater.from(context).inflate(android.R.layout.simple_list_item_2, parent, false)
            val mode = getItem(position)!!
            row.findViewById<TextView>(android.R.id.text1).apply {
                text = context.getString(mode.label)
                setTextColor(if (mode == current) context.accentColor() else context.themeColor(android.R.attr.textColorPrimary))
            }
            row.findViewById<TextView>(android.R.id.text2).apply { setText(mode.description()); isSingleLine = false; maxLines = 5 }
            row.isSelected = mode == current
            row.minimumHeight = context.dp(64)
            row.layoutParams?.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            row.setPadding(context.dp(20), context.dp(8), context.dp(16), context.dp(8))
            return row
        }
    }
    AlertDialog.Builder(context).setTitle(R.string.video_processing_mode)
        .setAdapter(rows) { _, index -> changed(modes[index]) }
        .setNegativeButton(android.R.string.cancel, null).show()
}

internal data class QualityInput(val source: PlaybackSource, val title: String, val edge: Int?,
    val key: String, val supported: Boolean, val supportsInterpolation: Boolean = supported,
    val dimensions: String? = null)

private fun Context.videoChoiceColors() = ColorStateList(
    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
    intArrayOf(accentColor(), themeColor(android.R.attr.textColorSecondary)),
)

private class FrameRateChoices(context: Context) : RadioGroup(context) {
    init {
        orientation = HORIZONTAL
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (childCount > 0 && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val cellWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight) / childCount
            val fits = (0 until childCount).all { index ->
                val button = getChildAt(index) as RadioButton
                val textWidth = Layout.getDesiredWidth(button.text, button.paint)
                cellWidth >= context.controlTouchSize &&
                    cellWidth >= button.compoundPaddingLeft + textWidth + button.compoundPaddingRight
            }
            val next = if (fits) HORIZONTAL else VERTICAL
            if (orientation != next) {
                orientation = next
                for (index in 0 until childCount) {
                    val params = getChildAt(index).layoutParams as LayoutParams
                    params.width = if (fits) 0 else LayoutParams.MATCH_PARENT
                    params.weight = if (fits) 1f else 0f
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

private class VideoProcessingControls(
    context: Context,
    settings: VideoQualitySettings,
    private val frameStatus: (Int) -> String,
) : LinearLayout(context) {
    var mode = settings.mode
        private set
    var frameMultiplier = settings.frameMultiplier
        private set
    var sharpen = settings.sharpen
        private set
    private val frameHint = context.label(size = 13f, secondary = true)

    private fun modeLabel() = context.getString(R.string.video_mode_button, context.getString(mode.label))

    init {
        orientation = VERTICAL
        val modeButton = AppCompatButton(context).apply {
            isAllCaps = false
            text = modeLabel()
            setOnClickListener {
                chooseProcessingMode(context, mode) { chosen ->
                    mode = chosen
                    text = modeLabel()
                }
            }
        }
        addView(modeButton, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addFullWidth(SwitchCompat(context).apply {
            setText(R.string.video_sharpen)
            minHeight = context.controlTouchSize
            isChecked = sharpen
            setOnCheckedChangeListener { _, checked -> sharpen = checked }
        })
        addFullWidth(context.label(context.getString(R.string.video_frame_interpolation), 14f).apply {
            setPaddingRelative(0, context.dp(8), 0, 0)
        })
        val choices = FrameRateChoices(context)
        val tint = context.videoChoiceColors()
        for (multiplier in 1..4) {
            val choice = AppCompatRadioButton(context).apply {
                id = View.generateViewId()
                text = if (multiplier == 1) context.getString(R.string.video_none)
                else context.getString(R.string.video_frame_multiplier_short, multiplier)
                contentDescription = context.frameInterpolationLabel(multiplier)
                minHeight = context.controlTouchSize
                buttonTintList = tint
            }
            choices.addView(choice, RadioGroup.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            if (multiplier == frameMultiplier) choices.check(choice.id)
        }
        choices.setOnCheckedChangeListener { group, id ->
            group.findViewById<RadioButton>(id)?.let { choice ->
                frameMultiplier = group.indexOfChild(choice) + 1
                refreshFrameStatus()
            }
        }
        addFullWidth(choices)
        addFullWidth(frameHint)
        refreshFrameStatus()
    }

    fun refreshFrameStatus() {
        val text = frameStatus(frameMultiplier)
        if (frameHint.text != text) frameHint.text = text
        frameHint.showWhen(text.isNotEmpty())
    }
}

internal fun showVideoProcessingDefaults(context: Context, settings: VideoQualitySettings, changed: () -> Unit) {
    val form = VideoProcessingControls(context, settings) { context.getString(R.string.video_frame_interpolation_detail) }
        .apply { setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8)) }
    AlertDialog.Builder(context).setTitle(R.string.video_processing_title)
        .setView(ScrollView(context).apply { addView(form) })
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            settings.saveProcessing(form.mode, form.frameMultiplier, sharpen = form.sharpen)
            changed()
        }.show()
}

private class RoutingColumns(context: Context) : LinearLayout(context) {
    val left = LinearLayout(context).apply { orientation = VERTICAL }
    val right = LinearLayout(context).apply { orientation = VERTICAL }
    var from: RadioButton? = null
    var to: RadioButton? = null
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = context.dp(2).toFloat()
        color = context.accentColor()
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
    settings: VideoQualitySettings, currentStatus: () -> String, frameStatus: (QualityInput, Int) -> String,
    apply: (QualityInput, VideoTarget?) -> Unit) {
    if (inputs.isEmpty()) return
    var current = inputs.find { it.source == active } ?: inputs.first()
    var selected = VideoTarget.None
    var expanded = false
    val changes = mutableMapOf<String, VideoTarget>()
    val columns = RoutingColumns(context)
    val tint = context.videoChoiceColors()
    val actionGap = context.resources.getDimensionPixelSize(R.dimen.action_button_spacing)
    val status = context.label(currentStatus(), 14f).apply { setPadding(0, 0, 0, context.dp(10)) }
    val processing = VideoProcessingControls(context, settings) { frameStatus(current, it) }
    val makeDefault = AppCompatCheckBox(context).apply {
        minHeight = context.controlTouchSize
        buttonTintList = tint
    }
    var displayedChoice: PlaybackQuality? = null
    val form = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
        addView(status)
        addView(columns)
        addView(makeDefault)
        addView(processing, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(10)
        })
    }
    fun button(parent: LinearLayout, title: String, checked: Boolean, click: () -> Unit): RadioButton {
        return AppCompatRadioButton(context).apply {
            text = title
            minHeight = context.controlTouchSize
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
    fun addResolutionAction(label: Int, click: () -> Unit) {
        val action = context.button(context.getString(label), click)
        columns.right.addView(action, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = actionGap
        })
    }
    fun render() {
        columns.from = null; columns.to = null
        columns.left.removeAllViews(); columns.right.removeAllViews()
        columns.left.addView(context.label(context.getString(R.string.video_source_column), 14f, true))
        columns.right.addView(context.label(context.getString(R.string.video_target), 14f, true))
        inputs.forEach { input ->
            val row = button(columns.left, input.title, input == current) { current = input; render() }.apply {
                tooltipText = input.dimensions
            }
            if (input == current) columns.from = row
        }
        val choice = current.source.qualityChoice()
        makeDefault.showWhen(choice != null && current.source.uri.scheme == "https")
        if (displayedChoice != choice) {
            displayedChoice = choice
            makeDefault.isChecked = choice != null && choice == settings.defaultQuality
            makeDefault.isEnabled = !makeDefault.isChecked
            if (choice != null) {
                val template = if (makeDefault.isChecked) R.string.playback_quality_is_default
                    else R.string.playback_quality_set_default
                makeDefault.text = context.getString(template, choice.label(context))
            }
        }
        val saved = changes[current.key] ?: settings.target(current.key)
        val targets = VideoTarget.choices(current.edge, saved, current.supported)
        selected = saved?.takeIf(targets::contains) ?: VideoTarget.None
        val suggested = VideoTarget.suggested(current.edge)
        val basic = listOfNotNull(VideoTarget.None, VideoTarget.Window, suggested, selected)
            .distinct().filter(targets::contains)
        val visible = if (expanded) targets else basic
        visible.forEach { output ->
            val title = output.title(context)
            val label = if (!expanded && output == suggested) context.getString(R.string.video_suggested_size, title) else title
            val row = button(columns.right, label, selected == output) {
                changes[current.key] = output; render()
            }
            if (output != VideoTarget.None && selected == output) columns.to = row
        }
        if (targets.size > 1) addResolutionAction(if (expanded) R.string.video_fewer_resolutions else R.string.video_more_resolutions) {
            expanded = !expanded
            render()
        }
        if (targets.size > 1 && expanded) addResolutionAction(R.string.video_custom_size) {
            AlertDialog.Builder(context).setTitle(R.string.video_custom_size)
                .positiveIntegerDialog(R.string.video_custom_hint, R.string.video_custom_hint, android.R.string.ok,
                    validRange = 1..2160,
                ) { edge ->
                    changes[current.key] = VideoTarget(edge)
                    render()
                }.show()
        }
        columns.invalidate()
        processing.refreshFrameStatus()
    }
    render()
    val dialog = AlertDialog.Builder(context).setTitle(R.string.video_processing_title).setView(ScrollView(context).apply { addView(form) })
        .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
            settings.saveProcessing(processing.mode, processing.frameMultiplier, changes, processing.sharpen)
            if (makeDefault.isEnabled && makeDefault.isChecked) displayedChoice?.let { settings.defaultQuality = it }
            apply(current, changes[current.key])
        }.show()
    val refresh = object : Runnable {
        override fun run() {
            val text = currentStatus()
            if (status.text.toString() != text) status.text = text
            processing.refreshFrameStatus()
            status.postDelayed(this, 500)
        }
    }
    dialog.setOnDismissListener { status.removeCallbacks(refresh) }
    status.post(refresh)
}
