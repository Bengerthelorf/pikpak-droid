package com.snaix.pikpak.player.danmaku

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.dp

/** All positions derive from the media clock, including after a seek or a speed change. */
internal class DanmakuOverlay(context: Context, private val player: Player) : View(context) {
    private var foreground = false
    private var highRate = false
    private val widths = android.util.LruCache<String, Float>(512)
    private var sampleAt = 0L
    private var draws = 0
    private var fps: Int? = null

    fun foreground(active: Boolean) {
        foreground = active
        updateRate()
    }

    private fun updateRate(detaching: Boolean = false) {
        val high = !detaching && foreground && loaded && isAttachedToWindow && isShown &&
            windowVisibility == VISIBLE && player.isPlaying
        if (high == highRate) return
        highRate = high
        sampleAt = android.os.SystemClock.elapsedRealtime()
        draws = 0
        fps = null
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            requestedFrameRate = if (high) 120f else View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
        }
        val window = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()?.window ?: return
        val params = window.attributes
        if (high) {
            val modes = display?.supportedModes ?: return
            val current = display?.mode ?: return
            val rate = modes.filter { it.physicalWidth == current.physicalWidth &&
                it.physicalHeight == current.physicalHeight && it.refreshRate <= 120.5f }
                .maxOfOrNull { it.refreshRate } ?: return
            previousRate = params.preferredRefreshRate
            appliedRate = rate
            params.preferredRefreshRate = rate
        } else {
            if (params.preferredRefreshRate != appliedRate) return
            params.preferredRefreshRate = previousRate
        }
        window.attributes = params
    }

    private var previousRate = 0f
    private var appliedRate = -1f

    fun drawingRate(): Int? = if (!highRate) null else
        if (android.os.SystemClock.elapsedRealtime() - sampleAt > 1500) 0 else fps

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val preferences = context.danmakuPreferences()
    private var appearance = DanmakuAppearance.read(preferences)
    private var rowHeight = 1f
    private val refreshAppearance = Runnable { updateAppearance() }
    private val appearanceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        removeCallbacks(refreshAppearance)
        post(refreshAppearance)
    }
    private val redraw = Runnable { invalidate() }
    var offset = 0
        set(value) {
            field = value
            invalidate()
        }
    private var topReserve = 0
    private var bottomReserve = 0

    fun captionSpace(top: Int, bottom: Int) {
        if (top == topReserve && bottom == bottomReserve) return
        topReserve = top
        bottomReserve = bottom
        arrange(force = true)
        invalidate()
    }

    var comments = emptyList<DanmakuComment>()
        private set
    private var lanes = emptyList<List<DanmakuComment>>()
    val loaded get() = comments.isNotEmpty()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        updateAppearance()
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
        updateRate()
        arrange(force = true)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = arrange()

    private fun arrange(force: Boolean = false) {
        val maxLanes = (appearance.area * 7 + 27) / 55
        val available = (height - topReserve - bottomReserve).coerceAtLeast(0)
        val count = (available * (appearance.area / 100f) / rowHeight).toInt().coerceIn(1, maxLanes)
        if (!force && lanes.size == count) return
        val rows = List(count) { mutableListOf<DanmakuComment>() }
        for (item in comments) {
            if (!appearance.shows(item.mode)) continue
            val indices = if (item.mode == 4) rows.indices.reversed() else rows.indices
            val available = indices.firstOrNull { index ->
                val last = rows[index].lastOrNull()
                last == null || item.timeMs - last.timeMs >= lifetime(last)
            }
            if (available != null) rows[available].add(item)
        }
        lanes = rows
    }

    private fun updateAppearance() {
        appearance = DanmakuAppearance.read(preferences)
        widths.evictAll()
        paint.textSize = context.dp(appearance.fontSize).toFloat()
        paint.setShadowLayer(context.dp(2).toFloat(), 0f, 1f,
            Color.argb(255 * appearance.opacity / 100, 0, 0, 0))
        rowHeight = paint.fontSpacing + context.dp(4)
        arrange(force = true)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preferences.registerOnSharedPreferenceChangeListener(appearanceListener)
        updateAppearance()
    }

    override fun onDetachedFromWindow() {
        preferences.unregisterOnSharedPreferenceChangeListener(appearanceListener)
        removeCallbacks(refreshAppearance)
        removeCallbacks(redraw)
        updateRate(detaching = true)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        removeCallbacks(redraw)
        updateRate()
        var nextChange = Long.MAX_VALUE
        var scrolling = false
        val now = player.currentPosition - offset
        lanes.forEachIndexed { index, lane ->
            val result = lane.binarySearchBy(now) { it.timeMs }
            val current = if (result >= 0) result else -result - 2
            lane.getOrNull(current + 1)?.let { nextChange = minOf(nextChange, it.timeMs) }
            val item = lane.getOrNull(current) ?: return@forEachIndexed
            val age = now - item.timeMs
            val duration = lifetime(item)
            if (age !in 0L until duration) return@forEachIndexed
            if (item.mode == 1) scrolling = true else nextChange = minOf(nextChange, item.timeMs + duration)
            val textWidth = widths.get(item.text) ?: paint.measureText(item.text).also { widths.put(item.text, it) }
            val x = if (item.mode == 1) width - (width + textWidth) * age.toFloat() / duration
                else (width - textWidth) / 2
            val y = if (item.mode == 4) height - bottomReserve - (lanes.lastIndex - index) * rowHeight - rowHeight / 2
                else topReserve + (index + 1) * rowHeight
            if (y > height - bottomReserve || y < topReserve) return@forEachIndexed
            paint.color = item.color
            paint.alpha = Color.alpha(item.color) * appearance.opacity / 100
            canvas.drawText(item.text, x, y, paint)
        }
        if (!player.isPlaying || !isShown) return
        if (scrolling) {
            if (highRate) {
                draws++
                val time = android.os.SystemClock.elapsedRealtime()
                if (time - sampleAt >= 1000) {
                    fps = (draws * 1000L / (time - sampleAt)).toInt()
                    draws = 0
                    sampleAt = time
                }
            }
            postInvalidateOnAnimation()
        } else if (nextChange != Long.MAX_VALUE) {
            val delay = ((nextChange - now) / player.playbackParameters.speed.toDouble()).toLong().coerceAtLeast(1L)
            postDelayed(redraw, delay)
        }
    }

    private fun lifetime(item: DanmakuComment) = if (item.mode == 1) appearance.seconds * 1000L else 3500L
}
