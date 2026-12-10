package com.snaix.pikpak.drive

import android.content.ClipData
import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.WorkspaceRow
import java.lang.ref.WeakReference
import kotlin.math.abs

internal data class PaneFolder(val id: String, val title: String, val depth: Int, val current: Boolean)

internal class WideDrivePane(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    var open: (PaneFolder) -> Unit = {}
    var accepts: (CloudFile, PaneFolder) -> Boolean = { _, _ -> false }
    var drop: (CloudFile, PaneFolder) -> Unit = { _, _ -> }
    private var drag: Drag? = null
    private class Drag(val file: CloudFile, val source: WeakReference<View>)

    private val rows = object : ListAdapter<PaneFolder, Holder>(object : DiffUtil.ItemCallback<PaneFolder>() {
        override fun areItemsTheSame(old: PaneFolder, new: PaneFolder) = old.id == new.id
        override fun areContentsTheSame(old: PaneFolder, new: PaneFolder) = old == new
    }) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(context.label().apply {
            layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            minimumHeight = context.controlTouchSize
            gravity = Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
            maxLines = 2
            isFocusableInTouchMode = true
            selectableBackground()
        })
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val folder = getItem(position)
            holder.label.apply {
                text = folder.title
                setTypeface(null, if (folder.current) Typeface.BOLD else Typeface.NORMAL)
                setPaddingRelative(context.dp(14 + 8 * folder.depth.coerceAtMost(6)), 0, context.dp(10), 0)
                isSelected = folder.current
                setOnClickListener { open(folder) }
                setOnDragListener { view, event -> handleDrop(view, folder, event) }
            }
        }
        override fun onViewRecycled(holder: Holder) {
            holder.label.isActivated = false
        }
    }

    private val list = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = rows
        itemAnimator = null
    }

    init {
        orientation = VERTICAL
        addView(context.label(context.getString(R.string.drive_pane_folders), 14f, secondary = true).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(48)
            setPaddingRelative(context.dp(14), 0, context.dp(10), 0)
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun submit(folders: List<PaneFolder>) {
        if (rows.currentList != folders) rows.submitList(folders)
    }

    fun beginDrag(file: CloudFile, source: View): Boolean {
        if (!isShown || drag != null) return false
        val data = Drag(file, WeakReference(source))
        drag = data
        val started = source.startDragAndDrop(ClipData.newPlainText("", ""), View.DragShadowBuilder(source), data, 0)
        if (!started) drag = null
        return started
    }

    fun cancelDrag() {
        val current = drag
        drag = null
        current?.source?.get()?.cancelDragAndDrop()
    }

    internal fun handleDrop(view: View, folder: PaneFolder, event: DragEvent): Boolean {
        val payload = event.localState as? Drag ?: return false
        if (event.action == DragEvent.ACTION_DRAG_ENDED) {
            view.isActivated = false
            if (drag === payload) drag = null
            return true
        }
        if (payload !== drag) return false
        val allowed = isShown && accepts(payload.file, folder)
        when (event.action) {
            DragEvent.ACTION_DRAG_ENTERED -> view.isActivated = allowed
            DragEvent.ACTION_DRAG_EXITED -> view.isActivated = false
            DragEvent.ACTION_DROP -> {
                view.isActivated = false
                if (allowed) drop(payload.file, folder)
            }
        }
        return allowed
    }

    private class Holder(val label: TextView) : RecyclerView.ViewHolder(label)
}

internal fun View.bindDriveDrag(row: WorkspaceRow, shadow: View) {
    val start = row.drag
    showWhen(start != null)
    contentDescription = start?.let { context.getString(R.string.drive_pane_drag, row.title) }
    setOnClickListener(start?.let { View.OnClickListener { row.overflow?.invoke() } })
    if (start == null) {
        setOnLongClickListener(null)
        setOnTouchListener(null)
        return
    }
    setOnLongClickListener { start(shadow) }
    var downX = 0f
    var downY = 0f
    var started = false
    val slop = ViewConfiguration.get(context).scaledTouchSlop
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                started = false
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!started && (abs(event.x - downX) > slop || abs(event.y - downY) > slop)) {
                    view.cancelLongPress()
                    started = start(shadow)
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> view.parent?.requestDisallowInterceptTouchEvent(false)
        }
        started
    }
}
