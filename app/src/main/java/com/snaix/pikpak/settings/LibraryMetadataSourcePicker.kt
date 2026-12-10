package com.snaix.pikpak.settings

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.snaix.pikpak.R
import com.snaix.pikpak.library.metadata.LibraryMetadataProvider
import com.snaix.pikpak.ui.*
import dev.oneuiproject.oneui.app.SemBottomSheetDialogFragment

private fun Context.libraryMetadataSourceName(id: String): String =
    LibraryMetadataProvider.fromId(id)?.let { getString(it.title) } ?: id

internal class LibraryMetadataSourceRows(
    context: Context,
    private val sources: List<String>,
    private val onChanged: (List<String>) -> Unit,
) : Preference(context) {
    init {
        layoutResource = R.layout.library_metadata_source_rows
        isSelectable = false
        isPersistent = false
        isIconSpaceReserved = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val list = holder.itemView as RecyclerView
        val rows = list.adapter as? SourceRowsAdapter ?: SourceRowsAdapter().also {
            list.layoutManager = LinearLayoutManager(list.context)
            list.adapter = it
            it.reorder.attachToRecyclerView(list)
        }
        rows.bind(sources, isEnabled, onChanged)
    }

    private class SourceRowsAdapter : RecyclerView.Adapter<SourceRow>() {
        private val ids = mutableListOf<String>()
        private val rowIds = mutableMapOf<String, Long>()
        private var beforeDrag: List<String>? = null
        private var editable = true
        private var onChanged: (List<String>) -> Unit = {}

        init { setHasStableIds(true) }

        val reorder = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = false

            override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) beforeDrag = ids.toList()
                super.onSelectedChanged(holder, actionState)
            }

            override fun onMove(list: RecyclerView, source: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
                move(source.bindingAdapterPosition, target.bindingAdapterPosition)

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(list: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(list, holder)
                val previous = beforeDrag ?: return
                beforeDrag = null
                if (ids != previous) onChanged(ids.toList())
            }
        })

        fun bind(sources: List<String>, enabled: Boolean, changed: (List<String>) -> Unit) {
            onChanged = changed
            if (ids == sources && editable == enabled) return
            editable = enabled
            beforeDrag = null
            ids.clear()
            ids.addAll(sources)
            notifyDataSetChanged()
        }

        override fun getItemCount() = ids.size

        override fun getItemId(position: Int): Long = rowIds.getOrPut(ids[position]) { rowIds.size.toLong() }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = SourceRow(parent.context)

        @SuppressLint("ClickableViewAccessibility") // The same handle opens the accessible move menu when activated.
        override fun onBindViewHolder(holder: SourceRow, position: Int) {
            val id = ids[position]
            val context = holder.itemView.context
            val name = context.libraryMetadataSourceName(id)
            holder.name.text = name
            holder.handle.contentDescription = context.getString(R.string.library_metadata_move_source, name)
            holder.handle.isEnabled = editable && ids.size > 1
            holder.handle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && editable && ids.size > 1 &&
                    holder.bindingAdapterPosition != RecyclerView.NO_POSITION) reorder.startDrag(holder)
                false
            }
            holder.handle.setOnClickListener {
                if (editable && beforeDrag == null) offerMove(holder.handle, id)
            }
            holder.remove.contentDescription = context.getString(R.string.library_metadata_delete_source, name)
            holder.remove.isEnabled = editable
            holder.remove.setOnClickListener {
                if (editable && beforeDrag == null && id in ids) onChanged(ids.filterNot { it == id })
            }
        }

        private fun offerMove(anchor: View, id: String) {
            val position = ids.indexOf(id)
            if (position < 0 || ids.size < 2) return
            anchor.offerSourceMove(position, ids.size) { offset ->
                val active = ids.indexOf(id)
                if (move(active, active + offset)) onChanged(ids.toList())
            }
        }

        private fun move(from: Int, to: Int): Boolean {
            if (!editable || from !in ids.indices || to !in ids.indices || from == to) return false
            ids.add(to, ids.removeAt(from))
            notifyItemMoved(from, to)
            return true
        }
    }

    private class SourceRow(context: Context) : RecyclerView.ViewHolder(context.row().apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.controlTouchSize
        setPaddingRelative(context.dp(20), 0, context.dp(8), 0)
        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }) {
        val name = context.label()
        val handle = AppCompatImageButton(context).apply {
            setImageResource(R.drawable.ic_library_metadata_drag_handle)
            selectableBackground(borderless = true)
        }
        val remove = AppCompatImageButton(context).apply {
            setImageDrawable(context.icon(Symbol.Trash, context.contentTextColors(secondary = true)?.defaultColor))
            selectableBackground(borderless = true)
        }

        init {
            val row = itemView as LinearLayout
            row.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(handle, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            row.addView(remove, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
        }
    }

}

internal fun View.offerSourceMove(position: Int, count: Int, move: (Int) -> Unit) {
    PopupMenu(context, this).apply {
        if (position > 0) menu.add(0, 1, 0, R.string.library_metadata_move_source_up)
        if (position < count - 1) menu.add(0, 2, 1, R.string.library_metadata_move_source_down)
        setOnMenuItemClickListener {
            move(if (it.itemId == 1) -1 else 1)
            true
        }
    }.show()
}

internal class LibraryMetadataSourceSheet : SemBottomSheetDialogFragment(R.layout.library_metadata_source_sheet) {
    var selected: List<String> = emptyList()
    var notes: List<Int> = emptyList()
    var applyChanges: ((List<String>) -> Unit)? = null

    override fun getTheme() = R.style.CloudActionSheetDialog

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (applyChanges == null) showsDialog = false
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val save = applyChanges ?: return
        super.onViewCreated(view, savedInstanceState)
        val context = view.context
        ViewCompat.setAccessibilityPaneTitle(view, context.getString(R.string.library_metadata_add_sources))
        val choices = view.findViewById<LinearLayout>(R.id.library_metadata_source_choices)
        val checked = selected.toMutableSet()
        LibraryMetadataProvider.entries.forEach { source ->
            choices.addFullWidth(AppCompatCheckBox(context).apply {
                setText(source.title)
                context.contentTextColors()?.let(::setTextColor)
                minimumHeight = context.controlTouchSize
                setPaddingRelative(context.dp(14), 0, context.dp(14), 0)
                isChecked = source.id in checked
                setOnCheckedChangeListener { _, enabled ->
                    if (enabled) checked.add(source.id) else checked.remove(source.id)
                }
            })
        }
        view.findViewById<TextView>(R.id.library_metadata_source_note).apply {
            showWhen(notes.isNotEmpty())
            text = notes.joinToString("\n", transform = context::getString)
        }
        view.findViewById<View>(R.id.library_metadata_source_done).setOnClickListener {
            val ordered = selected.filter { it in checked } + checked.filterNot { it in selected }
            dismiss()
            save(ordered)
        }
    }

    override fun onStart() {
        super.onStart()
        if (applyChanges == null) {
            dismissAllowingStateLoss()
            return
        }
        val sheet = dialog as? BottomSheetDialog ?: return
        val cap = resources.getDimensionPixelSize(R.dimen.cloud_sheet_max_width)
        val nativeWidth = sheet.behavior.maxWidth.takeIf { it > 0 } ?: cap
        sheet.behavior.maxWidth = minOf(nativeWidth, cap)
    }
}
