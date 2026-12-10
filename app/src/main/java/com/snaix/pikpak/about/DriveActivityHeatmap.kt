package com.snaix.pikpak.about

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*
import java.time.Month
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.math.floor

internal class DriveActivityHeatmap(context: Context) : View(context) {
    private val locale = resources.configuration.locales[0]
    private val monthFormat = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMM"), locale)
    private val dateFormat = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "yMMMd"), locale)
    private val accent = context.accentColor()
    private val surface = context.raisedSurfaceColor()
    private val ink = context.contentTextColors()?.defaultColor ?: context.themeColor(android.R.attr.textColorPrimary)
    private val monthInk = context.contentTextColors(secondary = true)?.defaultColor ?: ink
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
    }
    private val gap = context.dp(3).toFloat()
    private val headingHeight = paint.fontMetrics.bottom - paint.fontMetrics.top + gap
    private val box = RectF()
    private var activity: DriveActivity? = null
    private var selected = -1
    private var pressed = -1
    var onDaySelected: (String) -> Unit = {}

    private val accessibility = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float): Int =
            cellAt(x, y).takeIf { it >= 0 } ?: INVALID_ID

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            activity?.counts?.indices?.let { virtualViewIds.addAll(it) }
        }

        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            node.className = Button::class.java.name
            node.text = activity?.takeIf { id in it.counts.indices }?.let { describeDay(it, id) }
                ?: context.getString(R.string.about_activity_title)
            node.isClickable = true
            node.isSelected = id == selected
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            val bounds = Rect()
            cellBounds(id, box).roundOut(bounds)
            node.setBoundsInParent(bounds)
        }

        override fun onPerformActionForVirtualView(id: Int, action: Int, arguments: Bundle?): Boolean =
            action == AccessibilityNodeInfoCompat.ACTION_CLICK && select(id)
    }

    init {
        ViewCompat.setAccessibilityDelegate(this, accessibility)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun display(data: DriveActivity) {
        val previous = activity?.takeIf { selected in it.counts.indices }?.date(selected)
        activity = data
        val kept = previous?.let { ChronoUnit.DAYS.between(data.start, it).toInt() }
        val latestActive = data.counts.indexOfLast { it > 0 }.takeIf { it >= 0 }
        select(kept?.takeIf { it in data.counts.indices } ?: latestActive ?: data.counts.lastIndex)
        accessibility.invalidateRoot()
    }

    private fun describeDay(data: DriveActivity, index: Int): String {
        val selectedDate = dateFormat.format(data.date(index))
        val count = data.counts[index]
        return resources.getQuantityString(R.plurals.about_activity_day, count, selectedDate, count)
    }

    internal fun tone(level: Int): Int =
        if (level == 0) ColorUtils.blendARGB(surface, ink, 0.09f)
        else ColorUtils.blendARGB(surface, accent, 0.22f + 0.195f * level)

    private fun toneForCount(count: Int): Int = tone(when (count) {
        0 -> 0
        1 -> 1
        in 2..4 -> 2
        in 5..9 -> 3
        else -> 4
    })

    private fun cellSize(available: Int): Float =
        ((available - gap * (DRIVE_ACTIVITY_WEEKS - 1)) / DRIVE_ACTIVITY_WEEKS)
            .coerceIn(0f, context.dp(24).toFloat())

    private fun gridStart(size: Float) = (width - DRIVE_ACTIVITY_WEEKS * (size + gap) + gap) / 2f

    private fun cellBounds(index: Int, result: RectF): RectF {
        val size = cellSize(width)
        val step = size + gap
        val left = gridStart(size) + (index / DAYS_IN_WEEK) * step
        val top = headingHeight + (index % DAYS_IN_WEEK) * step
        result.set(left, top, left + size, top + size)
        return result
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize(context.dp(360), widthMeasureSpec)
        val height = ceil(headingHeight + DAYS_IN_WEEK * (cellSize(width) + gap) - gap).toInt()
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val data = activity ?: return
        val radius = context.dp(3).toFloat()
        var lastMonth: Month? = null
        var labelEnd = Float.NEGATIVE_INFINITY
        for (index in data.counts.indices) {
            cellBounds(index, box)
            val date = data.date(index)
            if (index % DAYS_IN_WEEK == 0 && date.month != lastMonth) {
                val month = monthFormat.format(date)
                val textWidth = paint.measureText(month)
                val labelStart = box.left.coerceAtMost(width - textWidth)
                if (labelStart >= labelEnd + gap) {
                    paint.color = monthInk
                    canvas.drawText(month, labelStart, -paint.fontMetrics.top, paint)
                    lastMonth = date.month
                    labelEnd = labelStart + textWidth
                }
            }
            paint.color = toneForCount(data.counts[index])
            canvas.drawRoundRect(box, radius, radius, paint)
            if (index == selected) {
                val stroke = resources.displayMetrics.density
                box.inset(stroke / 2, stroke / 2)
                paint.strokeWidth = stroke
                paint.style = Paint.Style.STROKE
                paint.color = if (data.counts[index] >= 5) ink else accent
                canvas.drawRoundRect(box, radius, radius, paint)
                paint.style = Paint.Style.FILL
            }
        }
    }

    private fun cellAt(x: Float, y: Float): Int {
        val step = cellSize(width) + gap
        val column = floor((x - gridStart(cellSize(width))) / step).toInt()
        val row = floor((y - headingHeight) / step).toInt()
        if (column !in 0 until DRIVE_ACTIVITY_WEEKS || row !in 0 until DAYS_IN_WEEK) return -1
        val index = column * DAYS_IN_WEEK + row
        return index.takeIf { activity?.counts?.indices?.contains(it) == true } ?: -1
    }

    private fun select(index: Int): Boolean {
        val data = activity ?: return false
        if (index !in data.counts.indices) return false
        val previous = selected
        selected = index
        onDaySelected(describeDay(data, index))
        invalidate()
        if (previous >= 0 && previous != index) accessibility.invalidateVirtualView(previous)
        accessibility.invalidateVirtualView(index)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            pressed = cellAt(event.x, event.y)
            pressed >= 0
        }
        MotionEvent.ACTION_UP -> {
            val selectedCell = cellAt(event.x, event.y)
            val handled = pressed == selectedCell && select(pressed)
            pressed = -1
            if (handled) performClick()
            true
        }
        MotionEvent.ACTION_CANCEL -> { pressed = -1; true }
        else -> true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        accessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        accessibility.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        accessibility.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
    }
}
