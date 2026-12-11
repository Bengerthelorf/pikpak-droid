package com.snaix.pikpak.library.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.accentColor

/** The two outlines coincide in Any mode. Only their overlap stays filled as they separate. */
internal class TagMatchButton(context: Context, all: Boolean) : AppCompatImageButton(context) {
    var requireAll = all
        private set

    private val unit = resources.displayMetrics.density
    private val ink = context.accentColor()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; strokeWidth = 1.8f * unit }
    private val clip = Path()
    private var spread = if (all) 1f else 0f
    private var motion: ValueAnimator? = null

    init {
        val surface = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ColorUtils.setAlphaComponent(ink, 24))
        }
        background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ink, 48)), surface, null)
        describeMode()
        setOnClickListener {
            requireAll = !requireAll
            describeMode()
            motion?.cancel()
            val target = if (requireAll) 1f else 0f
            if (ValueAnimator.areAnimatorsEnabled()) {
                animateSpread(spread, target).apply {
                    duration = 260
                    interpolator = OvershootInterpolator(1.1f)
                    start()
                }
            } else {
                spread = target
                invalidate()
            }
        }
    }

    private fun describeMode() {
        contentDescription = context.getString(if (requireAll) R.string.library_match_all else R.string.library_match_any)
    }

    private fun animateSpread(vararg values: Float) = ValueAnimator.ofFloat(*values).apply {
        addUpdateListener {
            spread = (it.animatedValue as Float).coerceAtLeast(0f)
            invalidate()
        }
        motion = this
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Hint at the other position once without changing the selected filter.
        if (!ValueAnimator.areAnimatorsEnabled()) return
        animateSpread(spread, if (requireAll) .58f else .42f, spread).apply {
            startDelay = 360
            duration = 620
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    override fun onDetachedFromWindow() {
        motion?.cancel()
        motion = null
        spread = if (requireAll) 1f else 0f
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val radius = (9f - spread) * unit
        val offset = 4.5f * spread * unit
        clip.rewind()
        clip.addCircle(x - offset, y, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        paint.style = Paint.Style.FILL
        paint.alpha = (66 + 136 * spread).toInt()
        canvas.drawCircle(x + offset, y, radius, paint)
        canvas.restore()
        paint.style = Paint.Style.STROKE
        paint.alpha = 255
        canvas.drawCircle(x - offset, y, radius, paint)
        if (offset > 0f) canvas.drawCircle(x + offset, y, radius, paint)
    }
}
