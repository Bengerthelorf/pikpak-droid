package com.snaix.pikpak.about

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.accentColor
import com.snaix.pikpak.ui.dp
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal class AboutGlassPanel @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    FrameLayout(context, attrs) {
    private val glass = AboutGlassSurface(context)
    private val origin = IntArray(2)
    private val visibleArtwork = Rect()
    private val buttonRect = Rect()
    private val buttonBounds = Rect()
    private val renderedButton = RectF()
    private val artwork: View by lazy { findViewById(R.id.about_artwork) }
    private val artworkControls: View by lazy { findViewById(R.id.about_artwork_controls) }
    private val details: View by lazy { findViewById(R.id.about_glass_details) }
    private val updateButton: Button by lazy { findViewById(R.id.about_check_updates) }
    private val updateStatus: View by lazy { findViewById(R.id.about_update_status) }
    private var expandButtonOnLayout = false
    private var buttonAnimation: ValueAnimator? = null
    private val travel = context.dp(14).toFloat()
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var pressureAnimation: ValueAnimator? = null
    private var scrollOffset = 0f
    private var driftTime = 0L
    private var lastFrame = 0L
    private val drift = object : Runnable {
        override fun run() {
            if (!motionAvailable()) {
                stopMotion()
                return
            }
            val now = SystemClock.uptimeMillis()
            driftTime += (now - lastFrame).coerceIn(0L, 60L)
            lastFrame = now
            val angle = (driftTime % 13_000L) * (2.0 * Math.PI / 13_000.0)
            glass.driftX = (sin(angle) * travel).toFloat()
            glass.driftY = ((cos(angle) - 1.0) * travel * .62).toFloat() - scrollOffset
            glass.animateButterfly(driftTime)
            glass.invalidateSelf()
            postDelayed(this, 33L)
        }
    }

    init {
        background = glass
        clipToOutline = true
    }

    fun bindMark(icon: View) {
        val accent = context.accentColor()
        val cool = ColorUtils.blendARGB(accent, Color.rgb(22, 27, 56), .58f)
        val deep = ColorUtils.blendARGB(accent, Color.BLACK, .78f)
        val edge = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(accent, Color.WHITE, .85f), accent, deep,
        )).apply { cornerRadius = context.dp(16).toFloat() }
        val face = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(cool, Color.WHITE, .25f), cool, deep, ColorUtils.blendARGB(deep, accent, .28f),
        )).apply { cornerRadius = context.dp(15).toFloat() }
        icon.background = LayerDrawable(arrayOf(edge, face)).apply {
            val inset = context.dp(1)
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    val primaryInk get() = glass.primaryInk
    val secondaryInk get() = glass.secondaryInk
    val buttonInk get() = glass.buttonInk
    val buttonSecondaryInk get() = glass.buttonSecondaryInk

    private fun refreshMaterial() {
        // Galaxy's Reduce transparency and blur accessibility switch.
        val reduced = Settings.Global.getInt(context.contentResolver, "accessibility_reduce_transparency", 0) != 0
        glass.setReduceTransparency(reduced)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val footer = details.measuredHeight
        val height = resolveSize(maxOf(suggestedMinimumHeight, footer + context.dp(180)), heightMeasureSpec)
        artwork.layoutParams.height = minOf((height * .75f).roundToInt(), (height - footer).coerceAtLeast(0))
        artworkControls.layoutParams.width = (measuredWidth + 1) / 2
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        glass.setArtworkHeight(artwork.height.toFloat())
        updateStatus.translationY = (updateButton.height + updateStatus.height) * .5f + context.dp(8)
        updateButton.getDrawingRect(buttonRect)
        offsetDescendantRectToMyCoords(updateButton, buttonRect)
        if (buttonRect != buttonBounds || expandButtonOnLayout) {
            buttonBounds.set(buttonRect)
            buttonAnimation?.cancel()
            if (expandButtonOnLayout) animateButtonExpansion() else settleButton()
            expandButtonOnLayout = false
        }
        updateMotion()
    }

    fun setUpdateLabel(label: String, animate: Boolean = false) {
        if (updateButton.text == label) return
        expandButtonOnLayout = animate && ValueAnimator.areAnimatorsEnabled() && isShown && !renderedButton.isEmpty
        updateButton.text = label
        if (expandButtonOnLayout) {
            updateButton.alpha = 0f
        } else {
            buttonAnimation?.cancel()
            settleButton()
        }
        requestLayout()
    }

    // Measure the final label once, then animate the lens without laying out the card on every frame.
    private fun animateButtonExpansion() {
        val start = RectF(renderedButton)
        val target = RectF(buttonBounds)
        val swell = context.dp(36)
        buttonAnimation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = OvershootInterpolator(1.4f)
            addUpdateListener { frame ->
                val fraction = frame.animatedValue as Float
                val bounce = (fraction - 1f).coerceAtLeast(0f) * swell
                fun interpolate(from: Float, to: Float) = from + (to - from) * fraction
                renderedButton.set(
                    interpolate(start.left, target.left) - bounce,
                    interpolate(start.top, target.top) - bounce * .25f,
                    interpolate(start.right, target.right) + bounce,
                    interpolate(start.bottom, target.bottom) + bounce * .25f,
                )
                glass.setButtonBounds(renderedButton)
                updateButton.alpha = ((fraction - .55f) / .45f).coerceIn(0f, 1f)
            }
            start()
        }
    }

    private fun settleButton() {
        renderedButton.set(buttonBounds)
        glass.setButtonBounds(renderedButton)
        updateButton.alpha = 1f
    }

    suspend fun showButterfly() {
        glass.prepareButterfly()
        updateMotion()
    }

    fun onScrollOffsetChanged(y: Int) {
        scrollOffset = (y * .16f).coerceAtMost(travel * 2)
        updateMotion()
    }

    // Observe the Activity's stream so a scroll gesture still reaches the glass after interception.
    fun observeTouch(event: MotionEvent) {
        if (!motionAvailable()) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = localTouchX(event, 0)
                val y = event.rawY - origin[1]
                if (x !in 0f..width.toFloat() || y !in 0f..height.toFloat()) return
                pointer = event.getPointerId(0)
                glass.touchX = x
                glass.touchY = y
                setPressure(maxOf(.22f, glass.pressure))
                animatePressure(1f, release = false)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) return
                glass.touchX = localTouchX(event, index)
                glass.touchY = event.rawY + event.getY(index) - event.y - origin[1]
                setPressure(glass.pressure)
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) releaseTouch()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> releaseTouch()
        }
    }

    private fun localTouchX(event: MotionEvent, index: Int): Float {
        getLocationOnScreen(origin)
        return event.rawX + event.getX(index) - event.x - origin[0]
    }

    private fun releaseTouch() {
        if (pointer == MotionEvent.INVALID_POINTER_ID) return
        pointer = MotionEvent.INVALID_POINTER_ID
        animatePressure(0f, release = true)
    }

    private fun animatePressure(target: Float, release: Boolean) {
        pressureAnimation?.cancel()
        pressureAnimation = ValueAnimator.ofFloat(glass.pressure, target).apply {
            duration = if (release) 380L else 115L
            interpolator = if (release) OvershootInterpolator(2f) else DecelerateInterpolator()
            addUpdateListener { setPressure(it.animatedValue as Float) }
            start()
        }
    }

    private fun setPressure(value: Float) {
        glass.pressure = value
        glass.invalidateSelf()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) refreshMaterial()
        updateMotion()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        buttonAnimation?.cancel()
        buttonAnimation = null
        expandButtonOnLayout = false
        settleButton()
        stopMotion()
        super.onDetachedFromWindow()
    }

    private fun motionAvailable() = isShown && isAttachedToWindow && isHardwareAccelerated && hasWindowFocus() &&
        windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled() && glass.supportsMotion &&
        getLocalVisibleRect(visibleArtwork)

    private fun updateMotion() {
        if (!motionAvailable()) {
            stopMotion()
            return
        }
        if (lastFrame != 0L) return
        lastFrame = SystemClock.uptimeMillis()
        post(drift)
    }

    private fun stopMotion() {
        removeCallbacks(drift)
        lastFrame = 0L
        pressureAnimation?.cancel()
        pressureAnimation = null
        pointer = MotionEvent.INVALID_POINTER_ID
        if (glass.pressure != 0f) setPressure(0f)
    }
}
