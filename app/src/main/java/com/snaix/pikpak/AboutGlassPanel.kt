package com.snaix.pikpak

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import kotlin.math.cos
import kotlin.math.sin

internal class AboutGlassPanel @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    private val glass = AboutGlassSurface(context)
    private val origin = IntArray(2)
    private val travel = context.dp(14).toFloat()
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var pressureAnimation: ValueAnimator? = null
    private var scrollOffset = 0f
    private var driftTime = 0L
    private var lastFrame = 0L
    private val drift = object : Runnable {
        override fun run() {
            if (!motionAvailable()) return
            val now = SystemClock.uptimeMillis()
            driftTime += (now - lastFrame).coerceIn(0L, 60L)
            lastFrame = now
            val angle = (driftTime % 13_000L) * (2.0 * Math.PI / 13_000.0)
            glass.driftX = (sin(angle) * travel).toFloat()
            glass.driftY = ((cos(angle) - 1.0) * travel * .62).toFloat() - scrollOffset
            glass.invalidateSelf()
            postDelayed(this, 33L)
        }
    }

    init {
        background = glass
        clipToOutline = true
    }

    fun bindArtwork(artwork: View, icon: View) {
        artwork.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            glass.setArtworkHeight((bottom - top).toFloat())
        }
        val accent = context.accentColor()
        val cool = ColorUtils.blendARGB(accent, Color.rgb(22, 27, 56), .58f)
        val deep = ColorUtils.blendARGB(accent, Color.BLACK, .78f)
        val edge = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(accent, Color.WHITE, .85f), accent, deep,
        )).apply { cornerRadius = context.dp(25).toFloat() }
        val face = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(cool, Color.WHITE, .25f), cool, deep, ColorUtils.blendARGB(deep, accent, .28f),
        )).apply { cornerRadius = context.dp(24).toFloat() }
        icon.background = LayerDrawable(arrayOf(edge, face)).apply {
            val inset = context.dp(1)
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    fun setPhoto(photo: Bitmap?) = glass.setPhoto(photo)

    fun onScrollOffsetChanged(y: Int) {
        scrollOffset = (y * .16f).coerceAtMost(travel * 2)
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
                setPressure(maxOf(.22f, glass.pressure))
                animatePressure(1f, release = false)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) return
                glass.touchX = localTouchX(event, index)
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
        updateMotion()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    private fun motionAvailable() = isShown && isAttachedToWindow && isHardwareAccelerated && hasWindowFocus() &&
        windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled() && glass.supportsMotion

    private fun updateMotion() {
        stopMotion()
        if (!motionAvailable()) return
        lastFrame = SystemClock.uptimeMillis()
        post(drift)
    }

    private fun stopMotion() {
        removeCallbacks(drift)
        pressureAnimation?.cancel()
        pressureAnimation = null
        pointer = MotionEvent.INVALID_POINTER_ID
        if (glass.pressure != 0f) setPressure(0f)
    }
}
