package com.snaix.pikpak.library.ui

import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import androidx.core.view.ViewCompat
import com.snaix.pikpak.R

/** Leave horizontal swipes to the pager at fit size. A pinch owns the rest of its gesture. */
internal class GalleryZoom(private val view: ImageView) {
    private val matrix = Matrix()
    private var zoom = 1f
    private var x = 0f
    private var y = 0f
    private var lastX = 0f
    private var lastY = 0f

    private val pinch = ScaleGestureDetector(view.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scale(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val taps = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1f) reset() else scale(2.5f, e.x, e.y)
            return true
        }
    })

    init {
        ViewCompat.addAccessibilityAction(view, view.context.getString(R.string.gesture_reset_zoom)) { _, _ ->
            reset()
            true
        }
        view.setOnTouchListener { _, event ->
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_DOWN && zoom > 1f)
                view.parent?.requestDisallowInterceptTouchEvent(true)
            taps.onTouchEvent(event)
            pinch.onTouchEvent(event)
            if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1 && zoom > 1f) {
                x += event.x - lastX
                y += event.y - lastY
                applyMatrix()
            }
            val remaining = if (action == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0) 1 else 0
            lastX = event.getX(remaining)
            lastY = event.getY(remaining)
            true
        }
    }

    fun reset() {
        zoom = 1f
        x = 0f
        y = 0f
        applyMatrix()
    }

    private fun scale(target: Float, focusX: Float, focusY: Float) {
        val next = target.coerceIn(1f, 6f)
        val ratio = next / zoom
        x = x * ratio + (focusX - view.width / 2f) * (1f - ratio)
        y = y * ratio + (focusY - view.height / 2f) * (1f - ratio)
        zoom = next
        applyMatrix()
    }

    fun applyMatrix() {
        val image = view.drawable ?: return
        val w = image.intrinsicWidth
        val h = image.intrinsicHeight
        if (w <= 0 || h <= 0 || view.width <= 0 || view.height <= 0) return
        val scale = minOf(view.width.toFloat() / w, view.height.toFloat() / h) * zoom
        val dx = (w * scale - view.width) / 2f
        val dy = (h * scale - view.height) / 2f
        x = x.coerceIn(-dx.coerceAtLeast(0f), dx.coerceAtLeast(0f))
        y = y.coerceIn(-dy.coerceAtLeast(0f), dy.coerceAtLeast(0f))
        matrix.setScale(scale, scale)
        matrix.postTranslate(x - dx, y - dy)
        view.scaleType = ImageView.ScaleType.MATRIX
        view.imageMatrix = matrix
    }
}
