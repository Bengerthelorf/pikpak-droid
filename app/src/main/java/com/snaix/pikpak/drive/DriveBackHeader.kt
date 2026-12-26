package com.snaix.pikpak.drive

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.WorkspaceLocation

/** Home and folder tabs stay reachable even when a deep path scrolls off the left edge. */
internal class DriveBreadcrumbs(
    private val bar: LinearLayout,
    private val open: (WorkspaceLocation) -> Unit,
    showTabs: () -> Unit,
) {
    private val context = bar.context
    private val paths = bar.findViewById<FrameLayout>(R.id.workspace_path_scroll)
    private val primary = context.contentTextColors()?.defaultColor ?: context.themeColor(android.R.attr.textColorPrimary)
    private val secondary = context.contentTextColors(secondary = true)?.defaultColor ?: primary
    private val fill = ColorUtils.setAlphaComponent(ColorUtils.blendARGB(context.raisedSurfaceColor(), primary, .065f), 255)
    private val emphasis = context.accentColor(primary).let { accent ->
        // Keep the current name legible with both wallpaper colors and the app palette.
        generateSequence(accent) { ColorUtils.blendARGB(it, primary, .2f) }.take(10)
            .firstOrNull { ColorUtils.calculateContrast(it, fill) >= 4.5 } ?: primary
    }
    // Only the background shrinks. The transparent edges still belong to the buttons,
    // so no touch delegate can steal the first row of the list or the sort controls.
    private val inset = (context.controlTouchSize - context.dp(36)).coerceAtLeast(0)
    private val insetTop = (inset + 1) / 2
    private val insetBottom = inset - insetTop
    val availableProgressSpace: Int get() = if (bar.isVisible) insetTop else 0
    private val home = context.borderlessIconButton(Symbol.Home)
    private val tabs = context.label(context.getString(R.string.workspace_tabs), 14f).apply {
        minimumHeight = context.controlTouchSize
        minimumWidth = context.controlTouchSize
        maxWidth = context.dp(110)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        setPaddingRelative(context.dp(10), insetTop, context.dp(14), insetBottom)
        setOnClickListener { showTabs() }
        isFocusable = true
        selectableBackground()
    }
    private var transition: DriveBackHeader? = null

    init {
        bar.clipToOutline = true
        val background = GradientDrawable().apply {
            cornerRadius = context.dp(28).toFloat()
            setColor(fill)
        }
        bar.background = InsetDrawable(background, 0, insetTop, 0, insetBottom)
        // InsetDrawable supplies its own padding by default. Children use the full height.
        bar.setPadding(0, 0, 0, 0)
        bar.addView(home, 0, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
        bar.addView(tabs, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    fun bind(location: WorkspaceLocation, path: List<WorkspaceLocation> = location.drivePath) {
        val hasTabs = location.workspaceTabId != null && location.search == null
        bar.showWhen(path.isNotEmpty() || hasTabs)
        tabs.showWhen(hasTabs)
        val root = path.firstOrNull()?.takeIf { path.size > 1 }
        home.showWhen(path.isNotEmpty())
        home.setImageDrawable(context.icon(Symbol.Home, if (root != null) secondary else emphasis))
        home.contentDescription = if (root == null) null else context.getString(R.string.drive_go_to_root)
        home.tooltipText = home.contentDescription
        home.setOnClickListener(root?.let { node -> View.OnClickListener { open(node) } })
        home.isClickable = root != null
        home.isFocusable = root != null
        home.importantForAccessibility = if (root == null) View.IMPORTANT_FOR_ACCESSIBILITY_NO
            else View.IMPORTANT_FOR_ACCESSIBILITY_YES
        // A committed preview already owns the exact target view, including its scroll offset.
        if (transition?.target == location) return
        transition?.finish(false)
        paths.removeAllViews()
        if (path.isNotEmpty()) paths.addView(trail(path))
    }

    private fun trail(path: List<WorkspaceLocation>): HorizontalScrollView {
        val row = context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, 0, context.dp(10), 0)
        }
        val rootOnly = path.size == 1 && path.first().folder == null
        val names = ArrayList<TextView>(path.size)
        for (node in if (rootOnly) path else path.dropWhile { it.folder == null }) {
            val current = node === path.last()
            if (!rootOnly) {
                row.addView(ImageView(context).apply {
                    setImageDrawable(context.icon(Symbol.ChevronEnd, secondary)?.apply { isAutoMirrored = true })
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(context.dp(15), context.dp(15)))
            }
            val title = if (rootOnly) context.getString(R.string.drive_root_title) else node.title
            row.addView(context.label(title, 14f, secondary = !current).apply {
                names.add(this)
                gravity = Gravity.CENTER
                minimumHeight = context.controlTouchSize
                minimumWidth = context.controlTouchSize
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPaddingRelative(if (rootOnly) 0 else context.dp(8), insetTop, context.dp(8), insetBottom)
                if (current) {
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(emphasis)
                    contentDescription = context.getString(R.string.drive_current_location, title)
                } else {
                    isFocusable = true
                    selectableBackground()
                    setOnClickListener { open(node) }
                }
            })
        }
        return object : HorizontalScrollView(context) {
            init {
                layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                isHorizontalScrollBarEnabled = false
                isSaveEnabled = false
                addView(row, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // Always expose the immediate parent as a usable target. Deeper ancestors
                // can scroll, but a long leaf must not reduce its parent to a sliver.
                val touch = context.controlTouchSize
                val width = MeasureSpec.getSize(widthMeasureSpec) - row.paddingEnd
                val arrow = if (rootOnly) 0 else context.dp(15)
                val space = width - 2 * arrow
                val parentWidth = (space / 3).coerceIn(touch, context.dp(96))
                val leafWidth = if (names.size > 1) space - parentWidth else width - arrow
                names.forEachIndexed { index, label ->
                    val limit = when (index) {
                        names.lastIndex -> leafWidth
                        names.lastIndex - 1 -> parentWidth
                        else -> width - arrow
                    }.coerceAtLeast(touch)
                    if (label.maxWidth != limit) label.maxWidth = limit
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                // Make the current folder visible on the first frame, before drawing the list.
                if (changed) scrollTo(if (layoutDirection == LAYOUT_DIRECTION_RTL) 0 else row.width, 0)
            }
        }
    }

    fun preview(target: WorkspaceLocation): DriveBackHeader? {
        val path = target.drivePath
        if (path.isEmpty() || paths.childCount != 1 || !bar.isVisible) return null
        val current = paths.getChildAt(0)
        val destination = trail(path)
        paths.addView(destination, 0)
        paths.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        return DriveBackHeader(target, current, destination) { committed ->
            paths.removeView(if (committed) current else destination)
            paths.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            transition = null
        }.also { transition = it }
    }
}

/** Back changes the trail, never the height of the shared app bar or the list beneath it. */
internal class DriveBackHeader(
    val target: WorkspaceLocation,
    private val current: View,
    private val destination: View,
    private val settle: (Boolean) -> Unit,
) {
    private var finished = false
    fun moveTo(fraction: Float) {
        if (finished) return
        current.alpha = (1f - fraction / .55f).coerceIn(0f, 1f)
        destination.alpha = ((fraction - .35f) / .65f).coerceIn(0f, 1f)
    }

    fun finish(committed: Boolean) {
        if (finished) return
        moveTo(if (committed) 1f else 0f)
        finished = true
        settle(committed)
    }
}
