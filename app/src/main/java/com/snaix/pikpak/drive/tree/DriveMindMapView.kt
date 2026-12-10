package com.snaix.pikpak.drive.tree

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*
import kotlin.math.abs
import kotlin.math.floor

internal class DriveMindMapView(context: Context) : View(context) {
    private val ink = context.contentTextColors()?.defaultColor ?: 0xff202124.toInt()
    private val muted = context.contentTextColors(secondary = true)?.defaultColor ?: ink
    private val surface = context.themeColor(android.R.attr.colorBackground, 0xfff7f7fa.toInt())
    private val accent = context.themeColor(androidx.appcompat.R.attr.colorPrimary, 0xff416ce5.toInt())
    private val card = ColorUtils.blendARGB(surface, ink, 0.045f)
    private val folderCard = ColorUtils.blendARGB(surface, accent, 0.12f)
    private val rootCard = ColorUtils.blendARGB(surface, accent, 0.22f)
    private val wire = ColorUtils.blendARGB(surface, accent, 0.42f)
    private val grid = ColorUtils.blendARGB(surface, ink, 0.13f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }
    private val nodeWidth = context.dp(164).toFloat()
    private val nodeHeight = maxOf(context.dp(62).toFloat(), labelPaint.textSize * 2.7f + context.dp(16))
    private val columnGap = context.dp(60).toFloat()
    private val rowGap = context.dp(14).toFloat()
    private val padding = context.dp(12).toFloat()
    private val toggleRadius = context.dp(23).toFloat()
    private val toggleGutter = columnGap / 2 + toggleRadius
    private val iconSize = context.dp(20).toFloat()
    private val labelWidth = (nodeWidth - padding * 3 - iconSize).toInt()
    private val curve = Path()
    private val viewport = RectF()
    private val labels = LruCache<String, StaticLayout>(128)
    private val icons = mutableMapOf<Symbol, android.graphics.drawable.Drawable?>()
    private var nodes = emptyList<DriveMindMapNode>()
    private var byKey = emptyMap<Int, DriveMindMapNode>()

    var openItem: (Int) -> Unit = {}
    var toggleFolder: (Int) -> Unit = {}

    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var placed = false
    private var movement: ValueAnimator? = null
    private var pinched = false
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val explorer = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float): Int = hit(x, y) ?: INVALID_ID

        override fun getVisibleVirtualViews(ids: MutableList<Int>) {
            for (node in nodes) {
                val id = node.item.key * 2
                if (isOnScreen(node.bounds)) ids.add(id)
                if (node.item.folder && isOnScreen(toggleBounds(node))) ids.add(id + 1)
            }
        }

        override fun onPopulateNodeForVirtualView(id: Int, info: AccessibilityNodeInfoCompat) {
            val node = byKey[id / 2]
            if (node == null) {
                info.text = ""
                info.setBoundsInParent(Rect(0, 0, 1, 1))
                return
            }
            val toggle = id % 2 == 1
            val item = node.item
            info.className = if (toggle || item.symbol != null) Button::class.java.name else View::class.java.name
            info.text = if (toggle) context.getString(
                if (item.expanded) R.string.drive_file_tree_collapse_folder else R.string.drive_file_tree_expand_folder,
                item.title,
            ) else item.title
            if (toggle || item.symbol != null) {
                info.isClickable = true
                info.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            }
            val rect = if (toggle) toggleBounds(node) else RectF(node.bounds)
            rect.set(rect.left * scale + offsetX, rect.top * scale + offsetY,
                rect.right * scale + offsetX, rect.bottom * scale + offsetY)
            info.setBoundsInParent(Rect().also(rect::roundOut))
        }

        override fun onPerformActionForVirtualView(id: Int, action: Int, arguments: Bundle?): Boolean =
            action == AccessibilityNodeInfoCompat.ACTION_CLICK && activate(id)

        override fun onPopulateNodeForHost(node: AccessibilityNodeInfoCompat) {
            super.onPopulateNodeForHost(node)
            node.isScrollable = true
            node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_LEFT)
            node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_RIGHT)
            node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_UP)
            node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_DOWN)
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            val dx = when (action) {
                android.R.id.accessibilityActionScrollLeft -> width * .65f
                android.R.id.accessibilityActionScrollRight -> -width * .65f
                else -> 0f
            }
            val dy = when (action) {
                android.R.id.accessibilityActionScrollUp -> height * .65f
                android.R.id.accessibilityActionScrollDown -> -height * .65f
                else -> 0f
            }
            if (dx == 0f && dy == 0f) return super.performAccessibilityAction(host, action, args)
            moveTo(offsetX + dx, offsetY + dy, scale)
            return true
        }
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinched = true
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            offsetX += detector.focusX - lastFocusX
            offsetY += detector.focusY - lastFocusY
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            setScale(scale * detector.scaleFactor, lastFocusX, lastFocusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val drag = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean {
            movement?.cancel()
            return true
        }

        override fun onScroll(first: MotionEvent?, current: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinched && current.pointerCount == 1) {
                offsetX -= dx
                offsetY -= dy
                invalidate()
            }
            return true
        }

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (pinched) return false
            val id = hit(event.x, event.y) ?: return false
            return activate(id)
        }
    })

    init {
        ViewCompat.setAccessibilityDelegate(this, explorer)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
        setBackgroundColor(surface)
    }

    fun display(items: List<DriveMindMapItem>, focus: Int?) {
        val previous = focus?.let(byKey::get)?.bounds
        nodes = layoutDriveMindMap(items, nodeWidth, nodeHeight, columnGap, rowGap)
        byKey = nodes.associateBy { it.item.key }
        val anchor = focus?.let(byKey::get)
        if (!placed) placeRoot(animate = false)
        else if (anchor != null) focusBranch(anchor, previous)
        invalidate()
        explorer.invalidateRoot()
    }

    fun recenter() = placeRoot(animate = true)

    fun zoomBy(factor: Float) {
        val next = (scale * factor).coerceIn(.35f, 2.5f)
        val ratio = next / scale
        moveTo(width / 2f - (width / 2f - offsetX) * ratio,
            height / 2f - (height / 2f - offsetY) * ratio, next)
    }

    private fun placeRoot(animate: Boolean) {
        val root = nodes.firstOrNull() ?: return
        if (width <= 0 || height <= 0) return
        val span = (if (nodes.size > 1) nodeWidth * 2 + columnGap else nodeWidth) + toggleGutter
        val next = ((width - padding * 2) / span).coerceIn(.35f, 1f)
        val x = (width - span * next) / 2f
        val y = height / 2f - root.bounds.centerY() * next
        placed = true
        if (animate) moveTo(x, y, next)
        else {
            offsetX = x
            offsetY = y
            scale = next
            invalidate()
        }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (placed) {
            offsetX += (width - oldWidth) / 2f
            offsetY += (height - oldHeight) / 2f
        } else placeRoot(animate = false)
    }

    private fun focusBranch(folder: DriveMindMapNode, previous: RectF?) {
        val bounds = folder.bounds
        val child = nodes.asSequence().filter { it.item.parentKey == folder.item.key }
            .minByOrNull { abs(it.bounds.centerY() - bounds.centerY()) }
        val target = child?.bounds ?: bounds
        val left = minOf(bounds.left, target.left) * scale
        val targetRight = target.right + if (child?.item?.folder != false) toggleGutter else 0f
        val right = maxOf(bounds.right + toggleGutter, targetRight) * scale
        val safeRight = width - padding
        val x = if (right - left <= safeRight - padding) {
            offsetX.coerceIn(padding - left, safeRight - right)
        } else {
            // At high zoom, follow the new branch while preserving the current zoom.
            width / 2f - (target.left + targetRight) * scale / 2f
        }
        val anchoredY = offsetY + ((previous?.centerY() ?: bounds.centerY()) - bounds.centerY()) * scale
        val safeBottom = height - padding - context.dp(54)
        val y = if (target.height() * scale <= safeBottom - padding) {
            anchoredY.coerceIn(padding - target.top * scale, safeBottom - target.bottom * scale)
        } else height / 2f - target.centerY() * scale
        moveTo(x, y, scale)
    }

    private fun setScale(next: Float, x: Float, y: Float) {
        val clamped = next.coerceIn(.35f, 2.5f)
        val ratio = clamped / scale
        offsetX = x - (x - offsetX) * ratio
        offsetY = y - (y - offsetY) * ratio
        scale = clamped
        invalidate()
    }

    private fun moveTo(x: Float, y: Float, nextScale: Float) {
        movement?.cancel()
        val startX = offsetX
        val startY = offsetY
        val startScale = scale
        if (abs(x - startX) < 0.5f && abs(y - startY) < 0.5f && abs(nextScale - startScale) < 0.001f) return
        movement = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 210
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedFraction
                offsetX = startX + (x - startX) * t
                offsetY = startY + (y - startY) * t
                scale = startScale + (nextScale - startScale) * t
                invalidate()
                if (t == 1f) explorer.invalidateRoot()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pinched = false
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) pinched = true
        pinch.onTouchEvent(event)
        drag.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            explorer.invalidateRoot()
        }
        return true
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = explorer.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        explorer.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        movement?.cancel()
        super.onDetachedFromWindow()
    }

    private fun toggleBounds(node: DriveMindMapNode): RectF {
        val x = node.bounds.right + columnGap / 2
        val y = node.bounds.centerY()
        return RectF(x - toggleRadius, y - toggleRadius, x + toggleRadius, y + toggleRadius)
    }

    private fun hit(x: Float, y: Float): Int? {
        val worldX = (x - offsetX) / scale
        val worldY = (y - offsetY) / scale
        for (node in nodes.asReversed()) {
            val id = node.item.key * 2
            if (node.item.folder && toggleBounds(node).contains(worldX, worldY)) return id + 1
            if (node.bounds.contains(worldX, worldY)) return id
        }
        return null
    }

    private fun activate(id: Int): Boolean {
        val item = byKey[id / 2]?.item ?: return false
        if (id % 2 == 1) {
            if (!item.folder) return false
            toggleFolder(item.key)
        } else {
            if (item.symbol == null) return false
            performClick()
            explorer.sendEventForVirtualView(id, AccessibilityEvent.TYPE_VIEW_CLICKED)
            openItem(item.key)
        }
        return true
    }

    private fun isOnScreen(bounds: RectF): Boolean =
        bounds.right * scale + offsetX > 0 && bounds.left * scale + offsetX < width &&
            bounds.bottom * scale + offsetY > 0 && bounds.top * scale + offsetY < height

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        viewport.set(-offsetX / scale, -offsetY / scale, (width - offsetX) / scale, (height - offsetY) / scale)
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)
        drawGrid(canvas)
        paint.color = wire
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(2).toFloat()
        for (node in nodes) {
            val parent = node.item.parentKey?.let(byKey::get) ?: continue
            val x = parent.bounds.right
            val y = parent.bounds.centerY()
            val endX = node.bounds.left
            val endY = node.bounds.centerY()
            if (endX < viewport.left || x > viewport.right ||
                maxOf(y, endY) < viewport.top || minOf(y, endY) > viewport.bottom) continue
            val elbow = x + (endX - x) * .62f
            curve.rewind()
            curve.moveTo(x, y)
            curve.cubicTo(elbow, y, elbow, endY, endX, endY)
            canvas.drawPath(curve, paint)
        }
        paint.style = Paint.Style.FILL
        for (node in nodes) {
            if (RectF.intersects(node.bounds, viewport)) drawNode(canvas, node)
            if (node.item.folder && node.bounds.right + columnGap >= viewport.left &&
                node.bounds.right <= viewport.right && node.bounds.centerY() in viewport.top..viewport.bottom) {
                drawToggle(canvas, node)
            }
        }
        canvas.restore()
    }

    private fun drawGrid(canvas: Canvas) {
        val step = context.dp(26).toFloat()
        paint.color = grid
        var y = floor(viewport.top / step) * step
        while (y < viewport.bottom) {
            var x = floor(viewport.left / step) * step
            while (x < viewport.right) {
                canvas.drawCircle(x, y, context.dp(1).toFloat(), paint)
                x += step
            }
            y += step
        }
    }

    private fun drawNode(canvas: Canvas, node: DriveMindMapNode) {
        val item = node.item
        val box = node.bounds
        val radius = context.dp(17).toFloat()
        paint.color = when {
            item.parentKey == null -> rootCard
            item.folder -> folderCard
            else -> card
        }
        canvas.drawRoundRect(box, radius, radius, paint)
        item.symbol?.let { symbol ->
            val drawable = icons.getOrPut(symbol) { context.icon(symbol, accent) }
            drawable?.apply {
                val left = (box.left + padding).toInt()
                val top = (box.centerY() - iconSize / 2f).toInt()
                setBounds(left, top, left + iconSize.toInt(), top + iconSize.toInt())
                draw(canvas)
            }
        }
        val label = labels[item.title] ?: StaticLayout.Builder.obtain(item.title, 0, item.title.length, labelPaint, labelWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
            .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).build().also { labels.put(item.title, it) }
        labelPaint.color = if (item.symbol == null) muted else ink
        canvas.save()
        val labelStart = box.left + if (item.symbol == null) padding else padding * 2 + iconSize
        canvas.translate(labelStart, box.centerY() - label.height / 2f)
        label.draw(canvas)
        canvas.restore()
    }

    private fun drawToggle(canvas: Canvas, node: DriveMindMapNode) {
        val x = node.bounds.right + columnGap / 2
        val y = node.bounds.centerY()
        paint.color = folderCard
        canvas.drawCircle(x, y, context.dp(12).toFloat(), paint)
        paint.color = accent
        paint.strokeWidth = context.dp(2).toFloat()
        paint.strokeCap = Paint.Cap.ROUND
        val half = context.dp(4).toFloat()
        canvas.drawLine(x - half, y, x + half, y, paint)
        if (!node.item.expanded) canvas.drawLine(x, y - half, x, y + half, paint)
    }
}
