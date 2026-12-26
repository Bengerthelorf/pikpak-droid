package com.snaix.pikpak.drive

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.WorkspaceRow

/** One full-width row shared by the list and the icon grid. */
internal class DriveHeader(context: Context) : RecyclerView.ViewHolder(context.row().apply {
    layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    gravity = Gravity.CENTER_VERTICAL
    setPaddingRelative(context.dp(12), 0, context.dp(12), 0)
}) {
    private val count = context.label(size = 14f, secondary = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val sort = context.label(size = 14f).apply {
        gravity = Gravity.CENTER
        minHeight = context.controlTouchSize
        minWidth = context.controlTouchSize
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        compoundDrawablePadding = context.dp(6)
        setPaddingRelative(context.dp(8), 0, context.dp(8), 0)
        selectableBackground()
    }
    private val view = context.borderlessIconButton(Symbol.GridView)
    private val direction = context.borderlessIconButton(Symbol.SortUp).apply {
        val inset = (context.controlTouchSize - context.dp(20)) / 2
        setPadding(inset, inset, inset, inset)
    }
    private val separator = View(context).apply {
        setBackgroundColor(ColorUtils.setAlphaComponent(sort.currentTextColor, 60))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        val size = context.controlTouchSize
        with(itemView as LinearLayout) {
            addView(view, LinearLayout.LayoutParams(size, size))
            addView(count, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sort, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(separator, LinearLayout.LayoutParams(context.dp(1), context.dp(16)))
            addView(direction, LinearLayout.LayoutParams(size, size))
            addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft) {
                    val available = right - left - paddingStart - paddingEnd - 2 * size
                    sort.maxWidth = (available * .66f).toInt().coerceAtLeast(size)
                }
            }
        }
    }

    fun bind(row: WorkspaceRow) {
        val context = itemView.context
        val options = checkNotNull(row.driveHeader)
        // The grid already contributes 8 dp of outer padding on both sides.
        val inset = context.dp(12) - if (options.view == DriveView.Icons) context.dp(8) else 0
        if (itemView.paddingStart != inset) itemView.setPaddingRelative(inset, 0, inset, 0)
        count.text = row.title
        sort.text = options.sort.label
        sort.contentDescription = listOf(context.getString(R.string.ui_sort_by), options.sort.label).joinToString(", ")
        val symbol = context.icon(Symbol.Sort, sort.currentTextColor)
        symbol?.setBounds(0, 0, context.dp(18), context.dp(18))
        sort.setCompoundDrawablesRelative(symbol, null, null, null)
        sort.setOnClickListener(row.action?.let { action -> View.OnClickListener { action() } })
        val ascending = context.getString(R.string.ui_ascending)
        val descending = context.getString(R.string.ui_descending)
        val arrow = if (options.descending) Symbol.SortDown else Symbol.SortUp
        direction.setImageDrawable(context.icon(arrow, sort.currentTextColor))
        direction.contentDescription = context.getString(R.string.drive_toggle_sort,
            if (options.descending) descending else ascending, if (options.descending) ascending else descending)
        direction.tooltipText = if (options.descending) ascending else descending
        direction.setOnClickListener(row.reverseSort?.let { action -> View.OnClickListener { action() } })
        val grid = options.view == DriveView.List
        view.setImageDrawable(context.icon(if (grid) Symbol.GridView else Symbol.ListView, sort.currentTextColor))
        view.contentDescription = context.getString(if (grid) R.string.ui_icon_view else R.string.ui_list_view)
        view.setOnClickListener(row.overflow?.let { action -> View.OnClickListener { action() } })
        view.tooltipText = view.contentDescription
    }
}
