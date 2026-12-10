package com.snaix.pikpak.player

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.AccelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.animation.doOnEnd
import androidx.core.view.ViewCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.ui.PlayerView
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.button
import com.snaix.pikpak.ui.dp
import dev.oneuiproject.oneui.R as OneUIIcons
import kotlin.math.abs
import kotlin.math.hypot

/** Media3 draws its transport above this overlay, so its buttons and seek bar keep native touch handling. */
@OptIn(UnstableApi::class)
internal class PlaybackGestures(
    private val surface: PlayerView,
    private val onPull: (Float) -> Unit = {},
    private val onCancelPull: () -> Unit = {},
    private val readBrightness: () -> Float,
    private val setBrightness: (Float) -> Unit,
    private val seekBy: (Long) -> Boolean,
    private val cancelQueuedSeek: () -> Unit,
    private val minimize: () -> Unit,
) : FrameLayout(surface.context) {
    private val config = ViewConfiguration.get(context)
    private val tapInterval = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val swipeDistance = context.dp(64)
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private enum class Touch { Undecided, Pull, Brightness, Volume, Pinch, Ignored }
    private var touch = Touch.Undecided
    private var moved = false
    private var pinchStart = 1f
    private var pinchDistance = 0f
    private var zoom = 1f
    private var adjustmentStart = 0f
    private var adjustmentOrigin = 0f
    private var originalBrightness = readBrightness()
    private var originalVolume = surface.player?.volume ?: 1f
    private var continuesTap = false
    private var lastUp = -1L
    private var lastX = 0f
    private var lastY = 0f
    private var seekCount = 0
    private var listening: Player? = null
    private var heldPlayer: Player? = null
    private var beforeHold = 1f
    private val accelerate = Runnable {
        val player = surface.player
        if (player != null && player.isPlaying && !moved && touch == Touch.Undecided) {
            beforeHold = player.playbackParameters.speed
            heldPlayer = player
            val speed = maxOf(2f, beforeHold)
            player.setPlaybackSpeed(speed)
            removeCallbacks(hideFeedback)
            showFeedback("${speed}×")
            removeCallbacks(hideFeedback)
        }
    }

    private fun releaseHold() {
        removeCallbacks(accelerate)
        heldPlayer?.let {
            it.setPlaybackSpeed(beforeHold)
            feedback.visibility = View.GONE
        }
        heldPlayer = null
    }

    private val confirmTap = Runnable {
        lastUp = -1L
        performClick()
    }

    private val buttons = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    private val back = button(R.id.playback_center_back, androidx.media3.ui.R.drawable.exo_icon_rewind,
        R.string.gesture_seek_back, 48) { seek(-1) }
    private val playPause = button(R.id.playback_center_play_pause, OneUIIcons.drawable.ic_oui_control_play,
        androidx.media3.ui.R.string.exo_controls_play_description, 64) {
        surface.player?.let { Util.handlePlayPauseButtonAction(it) }
    }
    private val forward = button(R.id.playback_center_forward, androidx.media3.ui.R.drawable.exo_icon_fastforward,
        R.string.gesture_seek_forward, 48) { seek(1) }
    private val edgeHighlight = SeekEdgeHighlight(context)
    private val feedback = TextView(context).apply {
        id = R.id.playback_seek_feedback
        gravity = Gravity.CENTER
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
        background = GradientDrawable().apply {
            cornerRadius = context.dp(24).toFloat()
            setColor(0xC0202020.toInt())
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val feedbackArea = FrameLayout(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(feedback, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }
    private val hideFeedback = Runnable { feedback.visibility = View.GONE }
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_AVAILABLE_COMMANDS_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED)) updateButtons(player)
        }
    }

    init {
        id = R.id.playback_gestures
        isClickable = true
        isFocusable = true
        addView(edgeHighlight, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(feedbackArea, LayoutParams(0, WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.LEFT))
        addView(buttons, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        ViewCompat.addAccessibilityAction(this, context.getString(R.string.gesture_minimize)) { _, _ ->
            minimize()
            true
        }
        ViewCompat.addAccessibilityAction(this, context.getString(R.string.gesture_reset_zoom)) { _, _ ->
            resetZoom()
            true
        }
        checkNotNull(surface.overlayFrameLayout).addView(this, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        update(true, surface.isControllerFullyVisible)
    }

    private fun button(id: Int, image: Int, description: Int, size: Int, action: () -> Unit) =
        AppCompatImageButton(context).apply {
            this.id = id
            setImageResource(image)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            contentDescription = context.getString(description)
            val inset = context.dp(if (size == 64) 17 else 11)
            setPadding(inset, inset, inset, inset)
            background = RippleDrawable(ColorStateList.valueOf(0x55FFFFFF), GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xB0202020.toInt())
            }, null)
            isFocusable = true
            setOnClickListener {
                action()
                surface.showController()
            }
            buttons.addView(this, LinearLayout.LayoutParams(context.dp(size), context.dp(size)).apply {
                marginStart = context.dp(4)
                marginEnd = context.dp(4)
            })
        }

    fun update(enabled: Boolean, controlsVisible: Boolean) {
        visibility = if (enabled) View.VISIBLE else View.GONE
        buttons.visibility = if (controlsVisible) View.VISIBLE else View.GONE
        feedbackArea.translationY = if (controlsVisible) -context.dp(48).toFloat() else 0f
        val description = if (controlsVisible) R.string.gesture_hide_controls else R.string.gesture_show_controls
        contentDescription = context.getString(description)
        val player = surface.player.takeIf { enabled }
        if (player !== listening) {
            listening?.removeListener(listener)
            listening = player
            player?.addListener(listener)
            player?.let(::updateButtons)
        }
        if (!enabled && touch != Touch.Ignored) cancelInteraction()
    }

    private fun updateButtons(player: Player) {
        val showPlay = Util.shouldShowPlayButton(player)
        playPause.setImageResource(if (showPlay) OneUIIcons.drawable.ic_oui_control_play else OneUIIcons.drawable.ic_oui_control_pause)
        val description = if (showPlay) androidx.media3.ui.R.string.exo_controls_play_description
            else androidx.media3.ui.R.string.exo_controls_pause_description
        playPause.contentDescription = context.getString(description)
        playPause.isEnabled = Util.shouldEnablePlayPauseButton(player)
        back.isEnabled = player.isCommandAvailable(Player.COMMAND_SEEK_BACK)
        forward.isEnabled = player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD)
        for (button in listOf(back, playPause, forward)) button.alpha = if (button.isEnabled) 1f else 0.4f
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downRawX = event.rawX
                downRawY = event.rawY
                moved = false
                touch = Touch.Undecided
                continuesTap = lastUp >= 0 && event.eventTime - lastUp <= tapInterval &&
                    side(downX) == side(lastX) && abs(downX - lastX) <= config.scaledDoubleTapSlop &&
                    abs(downY - lastY) <= config.scaledDoubleTapSlop
                if (continuesTap) removeCallbacks(confirmTap)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                beginPinch(event)
                return true
            }
            MotionEvent.ACTION_MOVE -> return trackVertical(event)
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = abs(event.rawX - downRawX)
        val dy = event.rawY - downRawY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (!continuesTap) postDelayed(accelerate, ViewConfiguration.getLongPressTimeout().toLong())
            MotionEvent.ACTION_POINTER_DOWN -> beginPinch(event)
            MotionEvent.ACTION_POINTER_UP -> if (touch == Touch.Pinch) touch = Touch.Ignored
            MotionEvent.ACTION_MOVE -> {
                if (touch == Touch.Pinch && event.pointerCount == 2 && pinchDistance > 0f) {
                    setZoom(pinchStart * distance(event) / pinchDistance)
                    showFeedback(context.getString(R.string.gesture_zoom_percent, (zoom * 100).toInt()))
                } else if (touch != Touch.Ignored && maxOf(dx, abs(dy)) > config.scaledTouchSlop) {
                    releaseHold()
                    moved = true
                    removeCallbacks(confirmTap)
                    trackVertical(event)
                }
            }
            MotionEvent.ACTION_CANCEL -> cancelInteraction()
            MotionEvent.ACTION_UP -> {
                releaseHold()
                when {
                    touch == Touch.Pull && dy >= swipeDistance && dy > 1.5f * dx -> {
                        touch = Touch.Undecided
                        minimize()
                    }
                    touch == Touch.Undecided && !moved && maxOf(dx, abs(dy)) <= config.scaledTouchSlop &&
                        event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout() -> onTap(event)
                    touch == Touch.Pull -> cancelInteraction()
                }
                touch = Touch.Undecided
            }
        }
        return true
    }

    private fun trackVertical(event: MotionEvent): Boolean {
        val dy = event.rawY - downRawY
        val dx = abs(event.rawX - downRawX)
        if (touch == Touch.Undecided && abs(dy) > config.scaledTouchSlop && abs(dy) > 1.5f * dx) {
            touch = when (side(downX)) {
                -1 -> Touch.Brightness
                1 -> Touch.Volume
                else -> if (dy > 0) Touch.Pull else Touch.Ignored
            }
            adjustmentStart = when (touch) {
                Touch.Brightness -> readBrightness()
                Touch.Volume -> surface.player?.volume ?: 1f
                else -> 0f
            }
            adjustmentOrigin = if (touch == Touch.Brightness && adjustmentStart < 0f) {
                android.provider.Settings.System.getInt(context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(0, 255) / 255f
            } else adjustmentStart
            moved = true
            releaseHold()
            cancelQueuedSeek()
            removeCallbacks(confirmTap)
            lastUp = -1L
        }
        when (touch) {
            Touch.Pull -> onPull(dy.coerceAtLeast(0f))
            Touch.Brightness, Touch.Volume -> {
                val brightness = touch == Touch.Brightness
                val value = (adjustmentOrigin - dy / height.coerceAtLeast(1) * 1.75f)
                    .coerceIn(if (brightness) 0.03f else 0f, 1f)
                if (brightness) setBrightness(value) else surface.player?.volume = value
                showFeedback(context.getString(if (brightness) R.string.gesture_brightness_percent
                    else R.string.gesture_volume_percent, (value * 100).toInt()))
            }
            else -> return false
        }
        return true
    }

    private fun beginPinch(event: MotionEvent) {
        if (touch == Touch.Pinch && event.pointerCount == 2) return
        cancelInteraction()
        cancelQueuedSeek()
        if (event.pointerCount != 2) {
            touch = Touch.Ignored
            return
        }
        pinchDistance = distance(event)
        pinchStart = zoom
        touch = Touch.Pinch
    }

    private fun distance(event: MotionEvent) =
        hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    private fun setZoom(value: Float) {
        zoom = value.coerceIn(1f, 3f)
        surface.videoSurfaceView?.apply {
            scaleX = zoom
            scaleY = zoom
        }
    }

    fun resetZoom() = setZoom(1f)

    private fun showFeedback(text: String) {
        feedback.text = text
        feedbackArea.layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)
        feedback.visibility = View.VISIBLE
        removeCallbacks(hideFeedback)
        postDelayed(hideFeedback, 700)
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (surface.isControllerFullyVisible) surface.hideController() else surface.showController()
        return true
    }

    private fun side(x: Float): Int = when {
        x < width / 3f -> -1
        x > width * 2f / 3f -> 1
        else -> 0
    }

    private fun onTap(event: MotionEvent) {
        removeCallbacks(confirmTap)
        val direction = side(downX)
        if (direction == 0) {
            lastUp = -1L
            performClick()
            return
        }
        lastUp = event.eventTime
        lastX = downX
        lastY = downY
        if (!continuesTap) {
            seekCount = 0
            postDelayed(confirmTap, tapInterval)
            return
        }
        if (!seek(direction)) return
        seekCount++
        val label = if (direction < 0) R.string.gesture_seconds_back else R.string.gesture_seconds_forward
        val player = surface.player ?: return
        val step = if (direction < 0) player.seekBackIncrement else player.seekForwardIncrement
        feedback.text = context.getString(label, seekCount * step / 1000)
        feedbackArea.layoutParams = LayoutParams(width / 2, WRAP_CONTENT, Gravity.CENTER_VERTICAL or
            if (direction < 0) Gravity.LEFT else Gravity.RIGHT)
        edgeHighlight.flash(direction)
        feedback.visibility = View.VISIBLE
        removeCallbacks(hideFeedback)
        postDelayed(hideFeedback, 650)
    }

    private fun seek(direction: Int): Boolean {
        val player = surface.player ?: return false
        val command = if (direction < 0) Player.COMMAND_SEEK_BACK else Player.COMMAND_SEEK_FORWARD
        if (!player.isCommandAvailable(command)) return false
        return seekBy(if (direction < 0) -player.seekBackIncrement else player.seekForwardIncrement)
    }

    fun cancelInteraction() {
        releaseHold()
        when (touch) {
            Touch.Pull -> onCancelPull()
            Touch.Pinch -> setZoom(pinchStart)
            Touch.Brightness -> setBrightness(adjustmentStart)
            Touch.Volume -> surface.player?.volume = adjustmentStart
            else -> Unit
        }
        touch = Touch.Ignored
        removeCallbacks(confirmTap)
        removeCallbacks(hideFeedback)
        feedback.visibility = View.GONE
        edgeHighlight.clear()
        lastUp = -1L
        seekCount = 0
    }

    fun resetMedia() {
        cancelInteraction()
        resetZoom()
        setBrightness(originalBrightness)
        surface.player?.volume = originalVolume
    }

    fun dispose() {
        resetMedia()
        listening?.removeListener(listener)
        listening = null
        surface.overlayFrameLayout?.removeView(this)
    }
}

/** One fixed arc per physical edge. Repeated seeks brighten the same area. */
private class SeekEdgeHighlight(context: Context) : View(context) {
    private val arc = Path()
    private val area = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(115, 115, 115) }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(195, 195, 195)
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.5f
    }
    private var right = false
    private val hide = Runnable { visibility = INVISIBLE }
    private val fade = ValueAnimator.ofFloat(1f, 0f).apply {
        duration = 300L
        interpolator = AccelerateInterpolator()
        addUpdateListener { setIntensity(it.animatedValue as Float) }
        doOnEnd { visibility = INVISIBLE }
    }

    init {
        id = R.id.playback_seek_edge
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = INVISIBLE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        arc.rewind()
        arc.moveTo(w * .34f, 0f)
        arc.quadTo(w * .56f, h * .5f, w * .34f, h.toFloat())
        area.set(arc)
        area.lineTo(0f, h.toFloat())
        area.lineTo(0f, 0f)
        area.close()
    }

    fun flash(direction: Int) {
        fade.cancel()
        removeCallbacks(hide)
        right = direction > 0
        setIntensity(1f)
        visibility = VISIBLE
        if (ValueAnimator.areAnimatorsEnabled()) fade.start() else postDelayed(hide, 220L)
    }

    private fun setIntensity(value: Float) {
        fillPaint.alpha = (56 * value).toInt()
        arcPaint.alpha = (105 * value).toInt()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val checkpoint = canvas.save()
        if (right) canvas.scale(-1f, 1f, width / 2f, 0f)
        canvas.drawPath(area, fillPaint)
        canvas.drawPath(arc, arcPaint)
        canvas.restoreToCount(checkpoint)
    }

    fun clear() {
        fade.cancel()
        removeCallbacks(hide)
        visibility = INVISIBLE
    }
}
