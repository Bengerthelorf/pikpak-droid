package com.snaix.pikpak.player

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import com.snaix.pikpak.*
import com.snaix.pikpak.ui.*

internal class PlaybackControlRows(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private lateinit var primaryControls: LinearLayout
    private lateinit var secondaryControls: LinearLayout
    private lateinit var spacer: View

    override fun onFinishInflate() {
        super.onFinishInflate()
        primaryControls = findViewById(R.id.playback_primary_controls)
        secondaryControls = findViewById(R.id.playback_secondary_controls)
        spacer = findViewById(R.id.playback_controls_spacer)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val buttons = primaryControls.children + secondaryControls.children
        // Media3 inserts the seek interval at runtime. At a large font size the number and
        // arrow need more than 48 dp, even though the remaining icon buttons stay fixed.
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val buttonsWidth = buttons.filter { it.visibility != GONE }.sumOf { child ->
            if (child.layoutParams.width >= 0) child.layoutParams.width
            else {
                child.measure(natural, natural)
                child.measuredWidth
            }
        }
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val stacked = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && availableWidth < buttonsWidth
        val nextOrientation = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != nextOrientation) {
            orientation = nextOrientation
            gravity = if (stacked) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            spacer.showWhen(!stacked)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal class PlaybackTimeline(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private lateinit var clocks: List<TextView>
    private lateinit var duration: TextView
    private lateinit var fallback: TextView
    private lateinit var seekBar: PlaybackSeekBar
    private val longestClock = elapsedPlaybackTime(35_999_999_000L) // 9999:59:59

    override fun onFinishInflate() {
        super.onFinishInflate()
        duration = findViewById(androidx.media3.ui.R.id.exo_duration)
        fallback = findViewById(R.id.playback_unknown_duration)
        seekBar = findViewById(androidx.media3.ui.R.id.exo_progress)
        clocks = listOf(findViewById(androidx.media3.ui.R.id.exo_position), duration, fallback)
    }

    fun showDuration(measured: Long?, hint: Long?) {
        seekBar.setDurationHint(hint)
        val known = measured != null && measured > 0L
        duration.showWhen(known)
        fallback.showWhen(!known)
        if (known) return
        // Let Media3 own exo_duration. Its clock rounds to the nearest second.
        if (hint != null && hint > 0) {
            fallback.text = elapsedPlaybackTime(hint)
            fallback.contentDescription = null
        } else {
            fallback.setText(R.string.playback_unknown_duration)
            fallback.contentDescription = context.getString(R.string.playback_unknown_duration_description)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        // Leave at least half of a narrow timeline for seeking even at large text sizes.
        val limit = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else availableWidth / 4
        // Use font metrics and a multi-day clock, so an episode or source never determines the slot width.
        val width = clocks.maxOf { clock ->
            kotlin.math.ceil(clock.paint.measureText(longestClock)).toInt() + clock.compoundPaddingLeft + clock.compoundPaddingRight
        }.coerceAtMost(limit)
        clocks.forEach { it.layoutParams.width = width }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
