package com.snaix.pikpak.library.ui

import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.library.cache.LibraryCacheItemState
import com.snaix.pikpak.library.cache.LibraryCacheOutcome
import com.snaix.pikpak.library.cache.LibraryCacheQueueEntry
import com.snaix.pikpak.library.cache.LibraryScanProgress
import com.snaix.pikpak.library.isNsfwBrowse
import com.snaix.pikpak.ui.*
import dev.oneuiproject.oneui.app.SemBottomSheetDialogFragment
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal class LibraryCacheDetailsSheet : SemBottomSheetDialogFragment(R.layout.library_cache_details_sheet) {
    private data class Display(
        val owner: String?,
        val progress: LibraryScanProgress?,
        val revealSensitive: Boolean,
    )

    private val states = LibraryCacheItemState.entries
    private var selected = LibraryCacheItemState.Running

    override fun getTheme() = R.style.CloudActionSheetDialog

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val main = requireActivity()
        val model = (main as? MainActivity)?.model ?: (main.application as com.snaix.pikpak.DroidApplication).cloudModel
        val owner = arguments?.getString(OWNER)
        if (owner == null || model.driveActivityOwner() != owner) {
            dismissAllowingStateLoss()
            return
        }
        if (!model.libraryCacheQueue.value.running) selected = LibraryCacheItemState.Completed
        val value = savedInstanceState?.getInt(SELECTED, selected.ordinal) ?: selected.ordinal
        selected = states.getOrNull(value) ?: LibraryCacheItemState.Running

        val context = view.context
        val sheet = dialog as BottomSheetDialog
        configureBounds(view, sheet)
        ViewCompat.setAccessibilityPaneTitle(view, getString(R.string.library_cache_details_title))
        val summary = view.findViewById<TextView>(R.id.library_cache_details_summary).apply {
            context.contentTextColors(secondary = true)?.let(::setTextColor)
        }
        val empty = view.findViewById<TextView>(R.id.library_cache_details_empty).apply {
            context.contentTextColors(secondary = true)?.let(::setTextColor)
        }
        val rows = QueueRows()
        val items = view.findViewById<RecyclerView>(R.id.library_cache_details_items).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = rows
            itemAnimator = null
            isNestedScrollingEnabled = true
        }
        val tabs = view.findViewById<TabLayout>(R.id.library_cache_details_tabs).apply {
            seslSetSubTabStyle()
            states.forEach { state ->
                addTab(newTab().setText(getString(state.label, 0)), state == selected)
            }
        }

        var entries = emptyList<LibraryCacheQueueEntry>()
        var revealSensitive = false
        val privateTitle = getString(R.string.library_cache_details_private_title)
        fun renderRows() {
            val visible = entries.filter { it.state == selected }.map { entry ->
                QueueRow(entry.id, if (entry.sensitive && !revealSensitive) privateTitle else entry.title, entry.outcome)
            }
            rows.submitList(visible)
            empty.showWhen(visible.isEmpty())
            if (visible.isEmpty()) empty.setText(selected.emptyLabel)
        }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selected = states[tab.position]
                renderRows()
                items.scrollToPosition(0)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        renderRows()

        val locked = main.appPrivacy?.state?.map { it.locked } ?: flowOf(false)
        val display = model.observe {
            Display(
                owner = model.driveActivityOwner(),
                progress = model.libraryScanProgress,
                revealSensitive = main is MainActivity && (model.libraryNsfwExpanded || model.location.libraryBrowse.isNsfwBrowse),
            )
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(model.libraryCacheQueue, display, locked, ::Triple).collect { (snapshot, screen, appLocked) ->
                    if (appLocked || screen.owner != owner) {
                        rows.submitList(null)
                        dismissAllowingStateLoss()
                        return@collect
                    }
                    val progress = screen.progress
                    val label = progress?.let { getString(it.phase.title) + "\n" + it.details(resources) }
                    summary.showWhen(label != null)
                    if (label != null && summary.text != label) summary.text = label

                    val update = entries !== snapshot.entries || revealSensitive != screen.revealSensitive
                    if (update) {
                        entries = snapshot.entries
                        revealSensitive = screen.revealSensitive
                        val counts = IntArray(states.size)
                        entries.forEach { counts[it.state.ordinal]++ }
                        states.forEachIndexed { index, state ->
                            val text = getString(state.label, counts[index])
                            tabs.getTabAt(index)?.takeIf { it.text != text }?.text = text
                        }
                        renderRows()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.state = BottomSheetBehavior.STATE_EXPANDED
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(SELECTED, selected.ordinal)
        super.onSaveInstanceState(outState)
    }

    private fun configureBounds(view: View, sheet: BottomSheetDialog) {
        val panel = checkNotNull(sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet))
        val decor = view.rootView
        val cap = resources.getDimensionPixelSize(R.dimen.cloud_sheet_max_width)
        sheet.behavior.maxWidth = minOf(sheet.behavior.maxWidth.takeIf { it > 0 } ?: cap, cap)
        fun resize(insets: WindowInsetsCompat?) {
            val edge = resources.getDimensionPixelSize(R.dimen.cloud_sheet_edge_inset)
            val safe = insets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val navigation = insets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            val gestures = insets?.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())?.bottom ?: 0
            val left = maxOf(edge, safe?.left ?: 0)
            val right = maxOf(edge, safe?.right ?: 0)
            if (left != decor.paddingLeft || right != decor.paddingRight) decor.updatePadding(left = left, right = right)
            val bottom = resources.getDimensionPixelSize(R.dimen.cloud_sheet_bottom_space)
            val insideBottom = bottom + maxOf(safe?.bottom ?: 0, gestures, navigation) - navigation
            if (insideBottom != view.paddingBottom) view.updatePadding(bottom = insideBottom)

            val height = decor.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val available = (height - decor.paddingTop - decor.paddingBottom - (safe?.top ?: 0) - navigation)
                .coerceAtLeast(1)
            val preferred = minOf(available, (available * 0.72f).toInt().coerceIn(view.context.dp(300), view.context.dp(540)))
            if (sheet.behavior.maxHeight != preferred) sheet.behavior.maxHeight = preferred
            val params = view.layoutParams
            if (params != null && params.height != preferred) {
                params.height = preferred
                view.layoutParams = params
                panel.requestLayout()
            }
        }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            resize(ViewCompat.getRootWindowInsets(decor))
        }
        view.doOnAttach {
            decor.addOnLayoutChangeListener(listener)
            view.doOnDetach { decor.removeOnLayoutChangeListener(listener) }
            resize(ViewCompat.getRootWindowInsets(decor))
            ViewCompat.requestApplyInsets(view)
        }
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            resize(insets)
            insets
        }
    }

    private data class QueueRow(val id: String, val title: String, val outcome: LibraryCacheOutcome?)

    private class QueueRows : ListAdapter<QueueRow, QueueRows.Holder>(object : DiffUtil.ItemCallback<QueueRow>() {
        override fun areItemsTheSame(old: QueueRow, new: QueueRow) = old.id == new.id
        override fun areContentsTheSame(old: QueueRow, new: QueueRow) = old == new
    }) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(parent.context)
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

        class Holder(context: Context) : RecyclerView.ViewHolder(context.column()) {
            private val title = context.label(size = 15f).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            private val detail = context.label(size = 13f, secondary = true).apply {
                setPadding(0, context.dp(2), 0, 0)
            }

            init {
                (itemView as LinearLayout).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    minimumHeight = context.controlTouchSize
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPaddingRelative(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
                    addFullWidth(title)
                    addFullWidth(detail)
                }
            }

            fun bind(row: QueueRow) {
                title.text = row.title
                val label = row.outcome?.detailsLabel
                detail.showWhen(label != null)
                if (label != null) detail.setText(label)
            }
        }
    }

    private val LibraryCacheItemState.label get() = when (this) {
        LibraryCacheItemState.Waiting -> R.string.library_cache_details_waiting
        LibraryCacheItemState.Running -> R.string.library_cache_details_running
        LibraryCacheItemState.Completed -> R.string.library_cache_details_completed
    }

    private val LibraryCacheItemState.emptyLabel get() = when (this) {
        LibraryCacheItemState.Waiting -> R.string.library_cache_details_empty_waiting
        LibraryCacheItemState.Running -> R.string.library_cache_details_empty_running
        LibraryCacheItemState.Completed -> R.string.library_cache_details_empty_completed
    }

    companion object {
        private const val TAG = "library-cache-details"
        private const val OWNER = "owner"
        private const val SELECTED = "selected"

        fun show(activity: AppCompatActivity, owner: String) {
            val fragments = activity.supportFragmentManager
            if (fragments.isStateSaved || fragments.findFragmentByTag(TAG) != null) return
            LibraryCacheDetailsSheet().apply { arguments = bundleOf(OWNER to owner) }.showNow(fragments, TAG)
        }
    }
}

private val LibraryCacheOutcome.detailsLabel get() = when (this) {
    LibraryCacheOutcome.Cached -> R.string.library_cache_details_cached
    LibraryCacheOutcome.Matched -> R.string.library_cache_details_matched
    LibraryCacheOutcome.DetailsUpdated -> R.string.library_cache_details_details_updated
    LibraryCacheOutcome.NoMatch -> R.string.match_none
    LibraryCacheOutcome.NoDetails -> R.string.details_none
    LibraryCacheOutcome.Skipped -> R.string.match_skipped
    LibraryCacheOutcome.Checked -> R.string.library_cache_details_checked
    LibraryCacheOutcome.Unavailable -> R.string.library_cache_details_unavailable
}
