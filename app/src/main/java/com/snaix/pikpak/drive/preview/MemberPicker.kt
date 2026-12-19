package com.snaix.pikpak.drive.preview

import android.content.Context
import android.os.Build
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.view.doOnNextLayout
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.FileNameLabel
import com.snaix.pikpak.ui.*

/** Like the drive folder picker, keep the action visible and bind only visible rows. */
internal class MemberPicker(
    context: Context,
    private val archive: Boolean,
    private val name: String?,
    private val state: MemberSelection,
    onAccept: () -> Unit,
) {
    private val builder = AlertDialog.Builder(context)
    private val themed = builder.context
    private val rows = MemberRows(themed, state)
    private var tree = emptyList<ResourceNode>()
    private var currentSlots = emptySet<Int>()
    private var moving = false
    private val back = object : PreviewBackCallback({ dialog.listView }) {
        override fun handleOnBackPressed() {
            restorePreview(animate = false)
            up()
        }
    }
    private val navigation = FolderPathBar(themed, ::up).apply { showWhen(false) }
    private val status = LoadingMessage(themed).apply {
        display(context.getString(R.string.resource_reading), loading = true)
    }
    private val all = AppCompatCheckBox(themed).apply {
        setText(R.string.resource_select_all)
        minHeight = themed.controlTouchSize
        showWhen(false)
        setOnClickListener {
            if (isChecked) state.checked.addAll(currentSlots) else state.checked.removeAll(currentSlots)
            rows.notifyDataSetChanged()
            updateSelection()
        }
    }

    val dialog: AlertDialog = builder.apply {
        setTitle(if (archive) R.string.resource_local_zip else R.string.resource_torrent_preview)
        setAdapter(rows, null)
        setNegativeButton(R.string.ui_close, null)
        if (archive) setPositiveButton(R.string.resource_zip_choose_destination) { _, _ ->
            if (state.checked.isNotEmpty()) onAccept()
        }
    }.create().apply {
        setOnShowListener {
            if (archive) getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = rows.count > 0 && state.checked.isNotEmpty()
            val header = buildList {
                add(navigation)
                if (!archive) add(themed.label(themed.getString(R.string.resource_torrent_local_only), 14f, true))
                add(all)
                add(status)
            }
            listView.addHeaderView(themed.dialogForm(header), null, false)
            listView.setOnItemClickListener { parent, _, index, _ ->
                val node = parent.getItemAtPosition(index) as? ResourceNode ?: return@setOnItemClickListener
                if (node.folder) {
                    state.levels.add(MemberSelection.Level(index - listView.headerViewsCount))
                    openDirectory()
                } else {
                    val slot = rows.slots.getValue(node.path!!)
                    if (!state.checked.add(slot)) state.checked.remove(slot)
                    rows.notifyDataSetChanged()
                    updateSelection()
                }
            }
            listView.setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, scrollState: Int) = Unit
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    if (moving || rows.count == 0 || visible == 0) return
                    state.levels.last().apply {
                        this.first = first
                        top = (view.getChildAt(0)?.top ?: 0) - view.paddingTop
                    }
                }
            })
            onBackPressedDispatcher.addCallback(this, back)
        }
    }

    fun message(resource: Int) = status.display(themed.getString(resource))

    fun display(identity: ByteArray, items: List<ResourceNode>, slots: Map<String, Int>) {
        state.bind(identity, slots.size)
        if (slots.isEmpty()) return message(R.string.resource_empty)
        tree = items
        rows.slots = slots
        all.showWhen(true)
        openDirectory()
    }

    private fun updateSelection() {
        all.isChecked = state.checked.containsAll(currentSlots)
        status.display(themed.getString(R.string.resource_selection_count, state.checked.size, rows.slots.size))
        if (archive) dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = state.checked.isNotEmpty()
    }

    private fun up() {
        if (state.levels.size > 1) {
            state.levels.removeAt(state.levels.lastIndex)
            openDirectory()
        }
    }

    private fun openDirectory() {
        val labels = mutableListOf(name ?: themed.getString(if (archive) R.string.resource_local_zip else R.string.resource_torrent_preview))
        var directory = tree
        for (level in state.levels.drop(1)) {
            val child = directory.getOrNull(level.index)?.takeIf { it.folder } ?: break
            labels.add(child.name)
            directory = child.children
        }
        while (state.levels.size > labels.size) state.levels.removeAt(state.levels.lastIndex)
        navigation.display(labels)
        back.isEnabled = labels.size > 1
        val prefix = if (labels.size == 1) "" else labels.drop(1).joinToString("/", postfix = "/")
        currentSlots = rows.slots.filterKeys { it.startsWith(prefix) }.values.toSet()
        all.setText(if (prefix.isEmpty()) R.string.resource_select_all else R.string.resource_select_folder)
        updateSelection()

        // Binding a new header makes ListView lay out row zero. Apply the saved anchor
        // after that pass, and ignore intermediate scroll callbacks from the old directory.
        val level = state.levels.last()
        moving = true
        rows.items = directory
        val list = dialog.listView
        list.doOnNextLayout {
            list.post {
                if (dialog.isShowing && state.levels.last() === level) {
                    list.setSelectionFromTop(level.first, level.top)
                    moving = false
                }
            }
        }
        rows.notifyDataSetChanged()
    }
}

private class MemberRows(private val context: Context, private val state: MemberSelection) : BaseAdapter() {
    var slots = emptyMap<String, Int>()
    var items = emptyList<ResourceNode>()

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getViewTypeCount() = 2
    override fun getItemViewType(position: Int) = if (items[position].folder) 0 else 1

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val node = items[position]
        if (node.folder) {
            val title = (convertView as? android.widget.TextView) ?: context.label().apply {
                minHeight = context.controlTouchSize
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                compoundDrawablePadding = context.dp(12)
                setPaddingRelative(context.dp(24), context.dp(6), context.dp(24), context.dp(6))
                val leading = context.icon(Symbol.Folder, context.accentColor())?.apply {
                    setBounds(0, 0, context.dp(22), context.dp(22))
                }
                val end = context.icon(Symbol.ChevronEnd, currentTextColor)?.apply {
                    isAutoMirrored = true
                    setBounds(0, 0, context.dp(20), context.dp(20))
                }
                setCompoundDrawablesRelative(leading, null, end, null)
            }
            title.text = node.name
            return title
        }
        val file = convertView as? FileRow ?: FileRow(context)
        file.bind(node, slots.getValue(node.path!!) in state.checked)
        return file
    }

    private class FileRow(context: Context) : LinearLayout(context) {
        private val check = AppCompatCheckBox(context).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val title = FileNameLabel(context).apply { maxLines = 2 }
        private val size = context.label(size = 14f, secondary = true)

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.controlTouchSize
            setPaddingRelative(context.dp(16), context.dp(7), context.dp(24), context.dp(7))
            addView(check, LayoutParams(context.controlTouchSize, context.controlTouchSize))
            addView(context.column().apply {
                addFullWidth(title)
                addFullWidth(size)
            }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        fun bind(item: ResourceNode, checked: Boolean) {
            title.bindName(item.name, fileName = true)
            size.text = Formatter.formatFileSize(context, item.size ?: 0)
            check.isChecked = checked
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = check.accessibilityClassName
            info.isCheckable = true
            if (Build.VERSION.SDK_INT >= 36) {
                info.setChecked(if (check.isChecked) AccessibilityNodeInfo.CHECKED_STATE_TRUE else AccessibilityNodeInfo.CHECKED_STATE_FALSE)
            } else {
                @Suppress("DEPRECATION")
                info.isChecked = check.isChecked
            }
        }
    }
}
