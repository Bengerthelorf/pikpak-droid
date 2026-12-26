package com.snaix.pikpak.player

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.annotation.OptIn
import androidx.appcompat.widget.SeslSeekBar
import androidx.core.view.ViewCompat
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.TimeBar
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Move upward while scrubbing for finer adjustment. Only a completed gesture sends a seek. */
@OptIn(UnstableApi::class)
internal class PlaybackSeekBar(context: Context, attrs: AttributeSet?) : SeslSeekBar(context, attrs), TimeBar {
    private val scrubListeners = linkedSetOf<TimeBar.OnScrubListener>()
    private var mediaDuration = C.TIME_UNSET
    private var reportedDuration = C.TIME_UNSET
    private var durationHint = C.TIME_UNSET
    private var playhead = 0L
    private var buffered = 0L
    private var pointer = -1
    private var previousX = 0f
    private var startY = 0f
    private var draft: Double? = null
    val isScrubbing get() = draft != null
    private var keyTimeMs = 5_000L
    private var keySteps = 20
    private val applyKeySeek = Runnable { finishScrub(cancelled = false) }
    var showPreview: ((Long?, Int) -> Unit)? = null

    init {
        max = 10_000
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeslSeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeslSeekBar) = Unit
            override fun onProgressChanged(seekBar: SeslSeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && mediaDuration > 0 && pointer < 0) {
                    adjustWithoutTouch(positionAt(progress))
                }
            }
        })
        ViewCompat.addAccessibilityAction(this, context.getString(R.string.gesture_seek_back_five)) { _, _ -> step(-5_000) }
        ViewCompat.addAccessibilityAction(this, context.getString(R.string.gesture_seek_forward_five)) { _, _ -> step(5_000) }
        updateKeyStep()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || mediaDuration <= 0) return false
        val width = trackWidth.takeIf { it > 0 } ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelScrub()
                pointer = event.getPointerId(0)
                previousX = event.x
                startY = event.y
                parent.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                updatePreview((event.x - paddingLeft).toDouble() / width * mediaDuration, 1)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) {
                    cancelScrub()
                } else {
                    val x = event.getX(index)
                    val factor = precision(startY - event.getY(index))
                    val position = draft ?: playhead.toDouble()
                    updatePreview(position + (x - previousX).toDouble() * mediaDuration / width / factor, factor)
                    previousX = x
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancelScrub()
            MotionEvent.ACTION_UP -> {
                if (pointer >= 0) {
                    val factor = precision(startY - event.y)
                    val position = draft ?: playhead.toDouble()
                    if (event.x != previousX) {
                        updatePreview(position + (event.x - previousX).toDouble() * mediaDuration / width / factor, factor)
                    }
                    if (abs(event.y - startY) < ViewConfiguration.get(context).scaledTouchSlop &&
                        abs(event.x - previousX) < ViewConfiguration.get(context).scaledTouchSlop) performClick()
                    finishScrub(cancelled = false)
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun precision(up: Float): Int = when {
        up >= context.dp(72) -> 16
        up >= context.dp(32) -> 4
        else -> 1
    }

    private fun updatePreview(position: Double, factor: Int) {
        val started = draft == null
        val target = position.coerceIn(0.0, mediaDuration.toDouble())
        draft = target
        val ms = target.roundToLong()
        progress = levelAt(ms)
        if (started) scrubListeners.forEach { it.onScrubStart(this, ms) }
        else scrubListeners.forEach { it.onScrubMove(this, ms) }
        showPreview?.invoke(ms, factor)
        showAccessibilityPosition(ms)
    }

    private fun adjustWithoutTouch(position: Long) {
        removeCallbacks(applyKeySeek)
        updatePreview(position.toDouble(), 1)
        postDelayed(applyKeySeek, 120L)
    }

    private fun step(offset: Long): Boolean {
        if (!isEnabled || mediaDuration <= 0L || pointer >= 0) return false
        adjustWithoutTouch((draft?.roundToLong() ?: playhead) + offset)
        return true
    }

    fun cancelScrub() {
        removeCallbacks(applyKeySeek)
        finishScrub(cancelled = true)
    }

    private fun finishScrub(cancelled: Boolean) {
        pointer = -1
        isPressed = false
        parent?.requestDisallowInterceptTouchEvent(false)
        val target = draft?.roundToLong() ?: return
        draft = null
        showPreview?.invoke(null, 1)
        if (cancelled) {
            progress = levelAt(playhead)
            showAccessibilityPosition(playhead)
        }
        scrubListeners.forEach { it.onScrubStop(this, target, cancelled) }
    }

    override fun onDetachedFromWindow() {
        cancelScrub()
        super.onDetachedFromWindow()
    }

    override fun addListener(listener: TimeBar.OnScrubListener) { scrubListeners.add(listener) }
    override fun removeListener(listener: TimeBar.OnScrubListener) { scrubListeners.remove(listener) }

    override fun setPosition(position: Long) {
        playhead = position
        if (draft == null) {
            progress = levelAt(position)
            showAccessibilityPosition(position)
        }
    }

    override fun setBufferedPosition(bufferedPosition: Long) {
        buffered = bufferedPosition
        secondaryProgress = levelAt(bufferedPosition)
    }

    override fun setDuration(duration: Long) {
        reportedDuration = duration
        updateDuration()
    }

    // Media3 may publish 0 or TIME_UNSET again after a controller redraw.
    // Keep its seekability decision and only supply a scale for the timeline.
    fun setDurationHint(durationMs: Long?) {
        durationHint = durationMs?.takeIf { it > 0 } ?: C.TIME_UNSET
        updateDuration()
    }

    private fun updateDuration() {
        val duration = reportedDuration.takeIf { it > 0 } ?: durationHint
        if (mediaDuration == duration) return
        cancelScrub()
        mediaDuration = duration
        setPosition(playhead)
        setBufferedPosition(buffered)
        updateKeyStep()
    }

    override fun setKeyTimeIncrement(time: Long) {
        require(time > 0L)
        keyTimeMs = time
        updateKeyStep()
    }

    override fun setKeyCountIncrement(count: Int) {
        require(count > 0)
        keyTimeMs = C.TIME_UNSET
        keySteps = count
        updateKeyStep()
    }

    override fun getPreferredUpdateDelay(): Long =
        if (trackWidth > 0 && mediaDuration > 0) (mediaDuration / trackWidth).coerceAtLeast(1) else Long.MAX_VALUE

    // Cloud files do not supply ad schedules.
    override fun setAdGroupTimesMs(timesMs: LongArray?, played: BooleanArray?, count: Int) = Unit

    private val trackWidth get() = width - paddingLeft - paddingRight

    private fun levelAt(position: Long): Int =
        if (mediaDuration > 0) (position.coerceIn(0, mediaDuration).toDouble() / mediaDuration * max).roundToInt()
        else 0

    private fun positionAt(level: Int): Long =
        if (mediaDuration > 0) (level.toDouble() / max * mediaDuration).roundToLong() else 0L

    private fun updateKeyStep() {
        keyProgressIncrement = (if (keyTimeMs == C.TIME_UNSET) max / keySteps else levelAt(keyTimeMs)).coerceAtLeast(1)
    }

    private fun showAccessibilityPosition(position: Long) {
        val label = elapsedPlaybackTime(position)
        if (ViewCompat.getStateDescription(this) != label) ViewCompat.setStateDescription(this, label)
    }
}

// Match the Media3 transport clock in scrub previews, accessibility and resume labels.
internal fun elapsedPlaybackTime(position: Long): String =
    android.text.format.DateUtils.formatElapsedTime((position.coerceIn(0L, Long.MAX_VALUE - 500L) + 500L) / 1_000L)
