package com.snaix.pikpak

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView

/** All positions derive from the media clock, including after a seek or a speed change. */
internal class DanmakuOverlay(context: Context, private val player: Player) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.dp(18).toFloat()
        setShadowLayer(context.dp(2).toFloat(), 0f, 1f, Color.BLACK)
    }
    private val rowHeight = paint.fontSpacing + context.dp(4)
    private val redraw = Runnable { invalidate() }
    var comments = emptyList<DanmakuComment>()
        private set
    private var lanes = emptyList<List<DanmakuComment>>()
    val loaded get() = comments.isNotEmpty()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Follow the active video surface, keeping captions above comments in both player layouts. */
    @OptIn(UnstableApi::class)
    fun attachTo(surface: PlayerView?) {
        val frame = surface?.findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        if (parent === frame) return
        (parent as? FrameLayout)?.removeView(this)
        if (frame != null) {
            val captions = frame.findViewById<View>(androidx.media3.ui.R.id.exo_subtitles)
            val index = frame.indexOfChild(captions).takeIf { it >= 0 } ?: frame.childCount
            frame.addView(this, index, FrameLayout.LayoutParams(-1, -1))
            invalidate()
        }
    }

    fun display(items: List<DanmakuComment>) {
        comments = items
        arrange(force = true)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = arrange()

    private fun arrange(force: Boolean = false) {
        val count = ((height * 0.55f / rowHeight).toInt()).coerceIn(1, 7)
        if (!force && lanes.size == count) return
        val rows = List(count) { mutableListOf<DanmakuComment>() }
        for (item in comments) {
            val indices = if (item.mode == 4) rows.indices.reversed() else rows.indices
            val available = indices.firstOrNull { index ->
                val last = rows[index].lastOrNull()
                last == null || item.timeMs - last.timeMs >= lifetime(last)
            }
            if (available != null) rows[available].add(item)
        }
        lanes = rows
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(redraw)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        removeCallbacks(redraw)
        var nextChange = Long.MAX_VALUE
        var scrolling = false
        val now = player.currentPosition
        lanes.forEachIndexed { index, lane ->
            val result = lane.binarySearchBy(now) { it.timeMs }
            val current = if (result >= 0) result else -result - 2
            lane.getOrNull(current + 1)?.let { nextChange = minOf(nextChange, it.timeMs) }
            val item = lane.getOrNull(current) ?: return@forEachIndexed
            val age = now - item.timeMs
            val duration = lifetime(item)
            if (age !in 0L until duration) return@forEachIndexed
            if (item.mode == 1) scrolling = true else nextChange = minOf(nextChange, item.timeMs + duration)
            val textWidth = paint.measureText(item.text)
            val x = if (item.mode == 1) width - (width + textWidth) * age.toFloat() / duration
                else (width - textWidth) / 2
            val y = if (item.mode == 4) height - (lanes.lastIndex - index) * rowHeight - rowHeight / 2
                else (index + 1) * rowHeight
            paint.color = item.color
            canvas.drawText(item.text, x, y, paint)
        }
        if (!player.isPlaying || !isShown) return
        if (scrolling) {
            postInvalidateOnAnimation()
        } else if (nextChange != Long.MAX_VALUE) {
            val delay = ((nextChange - now) / player.playbackParameters.speed.toDouble()).toLong().coerceAtLeast(1L)
            postDelayed(redraw, delay)
        }
    }

    private fun lifetime(item: DanmakuComment) = if (item.mode == 1) 6000L else 3500L
}
