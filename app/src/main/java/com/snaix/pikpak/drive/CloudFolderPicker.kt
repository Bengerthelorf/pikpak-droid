package com.snaix.pikpak.drive

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.R as Sesl
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.player.subtitleCandidateLabels
import com.snaix.pikpak.player.subtitleMime
import com.snaix.pikpak.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface CloudFolderSelection {
    class Destination(
        val verb: String,
        val excluded: Set<String>,
        val search: ((List<Folder>) -> Unit)? = null,
        val recent: ((List<Folder>) -> Unit)? = null,
        val navigate: ((List<Folder>) -> Unit)? = null,
        val confirmLabel: String? = null,
        val confirm: (Folder) -> Unit,
    ) : CloudFolderSelection
    class Subtitle(val choose: (CloudFile) -> Unit) : CloudFolderSelection
    class Exclusions(
        val root: Folder,
        val excluded: Set<String>,
        val save: (Set<String>) -> Unit,
    ) : CloudFolderSelection
}

internal class CloudFolderPicker(
    private val activity: AppCompatActivity,
    title: CharSequence,
    private val selection: CloudFolderSelection,
    private val readFolder: suspend (String) -> List<CloudFile>,
    private val readCachedFolder: suspend (String) -> List<CloudFile>? = { null },
    private val isCurrentAccount: () -> Boolean = { true },
    initialPath: List<Folder> = emptyList(),
    private val resolveInitialPath: (suspend () -> List<Folder>)? = null,
) {
    private val builder = AlertDialog.Builder(activity)
    private val context = builder.context
    private val destination = selection as? CloudFolderSelection.Destination
    private val exclusions = selection as? CloudFolderSelection.Exclusions
    private val root = exclusions?.root ?: Folder("", context.getString(R.string.ui_cloud_drive))
    private val initialExclusions = exclusions?.excluded.orEmpty().filter { it.isNotBlank() && it != root.id }.toSet()
    private val excluded = initialExclusions.toMutableSet()
    private val path = mutableListOf(root).apply {
        if (exclusions == null) addAll(initialPath.filter { it.id.isNotEmpty() }.distinctBy(Folder::id))
    }
    private val navigation = FolderPathBar(context, ::goUp)
    private val status = LoadingMessage(context)
    private val exclusionSummary = exclusions?.let {
        context.label(size = 14f, secondary = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    }
    private val exclusionRetry = exclusions?.let {
        context.button(context.getString(R.string.ui_retry)) { showDirectory() }.apply { showWhen(false) }
    }
    private val rows = CloudFolderRows(
        context, selection is CloudFolderSelection.Subtitle,
        exclusion = exclusions?.let { { id -> inheritedExclusion() || id in excluded } },
        exclusionEditable = { !inheritedExclusion() },
        toggleExclusion = ::toggleExclusion,
    )
    private data class FolderPosition(val index: Int, val top: Int, val fileId: String?)

    private val positions = mutableMapOf<String, FolderPosition>()
    private var load: Job? = null
    private var visibleFolder: String? = null
    private val back = object : PreviewBackCallback({ dialog.listView }) {
        override fun handleOnBackPressed() {
            restorePreview(animate = false)
            goUp()
        }
    }
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) { accountMatches() }
        override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()
    }

    val dialog: AlertDialog = builder.apply {
        if (exclusions != null) setNeutralButton(R.string.library_exclusions_clear, null)
    }.setTitle(title)
        .setAdapter(rows, null)
        .setNegativeButton(R.string.ui_cancel, null)
        .setPositiveButton(if (exclusions == null) R.string.ui_retry else R.string.ui_save, null)
        .create().apply {
            setOnShowListener {
                val header = buildList {
                    add(navigation)
                    exclusionSummary?.let { add(it) }
                    destination?.search?.let { find ->
                        add(context.button(context.getString(R.string.folder_target_search)) {
                            if (accountMatches()) find(path.drop(1))
                        })
                    }
                    destination?.recent?.let { recent ->
                        add(context.button(context.getString(R.string.folder_recent_targets)) {
                            if (accountMatches()) recent(path.drop(1))
                        })
                    }
                    add(status)
                    exclusionRetry?.let { add(it) }
                }
                listView.addHeaderView(context.dialogForm(header), null, false)
                listView.setOnItemClickListener { parent, _, position, _ ->
                    val file = parent.getItemAtPosition(position) as? CloudFile ?: return@setOnItemClickListener
                    if (accountMatches()) openItem(file)
                }
                onBackPressedDispatcher.addCallback(this, back)
                if (exclusions != null) getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    if (accountMatches()) {
                        excluded.clear()
                        rows.notifyDataSetChanged()
                        showExclusionActions()
                    }
                }
                activity.lifecycle.addObserver(lifecycleObserver)
                openInitialDirectory()
            }
            setOnDismissListener {
                load?.cancel()
                activity.lifecycle.removeObserver(lifecycleObserver)
            }
        }

    private fun accountMatches(): Boolean {
        if (isCurrentAccount()) return true
        dialog.dismiss()
        return false
    }

    private fun goUp() {
        if (path.size <= 1) return
        path.removeAt(path.lastIndex)
        showDirectory()
    }

    private fun openItem(file: CloudFile) {
        if (file.folder) {
            path.add(Folder(file.id, file.name))
            showDirectory()
        } else if (selection is CloudFolderSelection.Subtitle) {
            dialog.dismiss()
            selection.choose(file)
        }
    }

    private fun inheritedExclusion() = exclusions != null && path.any { it.id in excluded }

    private fun toggleExclusion(id: String) {
        if (!accountMatches() || inheritedExclusion()) return
        if (!excluded.add(id)) excluded.remove(id)
        rows.notifyDataSetChanged()
        showExclusionActions()
    }

    private fun showExclusionActions() {
        val selection = exclusions ?: return
        val count = context.resources.getQuantityString(R.plurals.library_excluded_folder_count, excluded.size, excluded.size)
        exclusionSummary?.text = if (inheritedExclusion()) context.getString(R.string.library_exclusions_inherited)
            else context.getString(R.string.library_exclusions_summary, count)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = excluded.isNotEmpty()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = excluded != initialExclusions
            setOnClickListener {
                if (accountMatches() && excluded != initialExclusions) {
                    val result = excluded.toSet()
                    dialog.dismiss()
                    selection.save(result)
                }
            }
        }
    }

    private fun openInitialDirectory() {
        if (!accountMatches()) return
        val resolve = resolveInitialPath
        if (resolve == null || path.size > 1) return showDirectory()
        back.isEnabled = false
        status.display(context.getString(R.string.ui_loading_folder), loading = true)
        updateAction(ready = false)
        val start = activity.lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val parents = try { resolve() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { emptyList() }
            if (!dialog.isShowing || !accountMatches()) return@launch
            path.addAll(parents.filter { it.id.isNotEmpty() }.distinctBy(Folder::id))
            load = null
            showDirectory()
        }
        load = start
        start.start()
    }

    private fun showDirectory() {
        load?.cancel()
        if (!accountMatches()) return
        val id = path.last().id
        destination?.navigate?.invoke(path.drop(1))
        val ignored = path.map(Folder::id).toSet() + destination?.excluded.orEmpty()
        back.isEnabled = path.size > 1
        navigation.display(path.map(Folder::name))
        if (id != visibleFolder) {
            rememberPosition()
            rows.replace(emptyList())
            dialog.listView.setSelection(0)
            visibleFolder = id
        }
        status.display(context.getString(R.string.ui_loading_folder), loading = true)
        exclusionRetry?.showWhen(false)
        updateAction(ready = false)
        fun List<CloudFile>.visibleEntries() = filter {
            it.id.isNotBlank() && it.id !in ignored &&
                (it.folder || selection is CloudFolderSelection.Subtitle && subtitleMime(it.name) != null)
        }.sortedWith(compareByDescending<CloudFile> { it.folder }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        load = activity.lifecycleScope.launch {
            val cached = launch {
                val saved = try {
                    withContext(Dispatchers.IO) { readCachedFolder(id)?.visibleEntries() }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null
                }
                if (saved != null && accountMatches()) replaceRows(saved)
            }
            try {
                val files = withContext(Dispatchers.IO) { readFolder(id).visibleEntries() }
                cached.cancel()
                if (!accountMatches()) return@launch
                replaceRows(files)
                val emptyText = if (selection is CloudFolderSelection.Subtitle) R.string.subtitle_picker_empty
                    else R.string.ui_no_child_folders
                status.display(if (files.isEmpty()) context.getString(emptyText) else null)
                updateAction(ready = true)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!accountMatches()) return@launch
                status.display(error.localizedMessage?.takeIf(String::isNotBlank) ?: context.getString(R.string.ui_load_failed))
                exclusionRetry?.showWhen(true)
                updateAction(ready = false, retry = true)
            }
        }
    }

    private fun rememberPosition() {
        val folder = visibleFolder ?: return
        val list = dialog.listView
        val row = list.getChildAt(0) ?: return
        if (rows.count == 0) return
        val position = list.firstVisiblePosition
        positions[folder] = FolderPosition(position, row.top - list.paddingTop,
            (list.getItemAtPosition(position) as? CloudFile)?.id)
    }

    private fun replaceRows(files: List<CloudFile>) {
        rememberPosition()
        rows.replace(files)
        val list = dialog.listView
        val position = visibleFolder?.let(positions::get) ?: return
        val index = files.indexOfFirst { it.id == position.fileId }
        val anchor = if (index >= 0) index + list.headerViewsCount else position.index.coerceAtMost(list.count - 1)
        if (anchor >= 0) list.setSelectionFromTop(anchor, position.top)
    }

    private fun updateAction(ready: Boolean, retry: Boolean = false) {
        if (exclusions != null) {
            showExclusionActions()
            return
        }
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.showWhen(retry || destination != null)
        button.isEnabled = retry || ready
        button.text = if (retry) context.getString(R.string.ui_retry)
            else destination?.let { it.confirmLabel ?: context.getString(R.string.ui_use_current_folder, it.verb) }
        button.setOnClickListener {
            if (retry) showDirectory()
            else if (ready && destination != null && accountMatches()) {
                dialog.dismiss()
                destination.confirm(path.last())
            }
        }
    }
}

internal fun showCloudSubtitlePicker(
    activity: AppCompatActivity,
    initialPath: List<Folder>,
    readFolder: suspend (String) -> List<CloudFile>,
    readCachedFolder: suspend (String) -> List<CloudFile>? = { null },
    isCurrentAccount: () -> Boolean = { true },
    resolveInitialPath: (suspend () -> List<Folder>)? = null,
    onSelected: (CloudFile) -> Unit,
): AlertDialog = CloudFolderPicker(
    activity, activity.getString(R.string.ui_cloud_subtitles), CloudFolderSelection.Subtitle(onSelected),
    readFolder, readCachedFolder, isCurrentAccount, initialPath, resolveInitialPath,
).dialog.also(AlertDialog::show)

private class CloudFolderRows(
    private val context: Context,
    private val disambiguate: Boolean,
    private val exclusion: ((String) -> Boolean)? = null,
    private val exclusionEditable: () -> Boolean = { true },
    private val toggleExclusion: (String) -> Unit = {},
) : BaseAdapter() {
    private var files: List<CloudFile> = emptyList()
    private var labels = emptyArray<String>()
    private class ExclusionRow(val label: TextView, val check: AppCompatCheckBox)

    fun replace(items: List<CloudFile>) {
        files = items
        val names = items.map(CloudFile::name)
        labels = if (disambiguate) subtitleCandidateLabels(context, names) else names.toTypedArray()
        notifyDataSetChanged()
    }

    override fun getCount() = files.size
    override fun getItem(position: Int) = files[position]
    override fun getItemId(position: Int) = position.toLong()

    @SuppressLint("PrivateResource") // Use the row supplied by SESL for dialog lists.
    private fun newLabel(parent: ViewGroup) =
        (LayoutInflater.from(context).inflate(Sesl.layout.sesl_select_dialog_item, parent, false) as TextView).apply {
            setSingleLine(false)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            compoundDrawablePadding = context.dp(12)
        }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: if (exclusion == null) newLabel(parent) else context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            val label = newLabel(parent)
            val check = AppCompatCheckBox(context).apply {
                isFocusable = false
                isFocusableInTouchMode = false
            }
            addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(check, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            tag = ExclusionRow(label, check)
        }
        val holder = view.tag as? ExclusionRow
        val row = holder?.label ?: view as TextView
        val file = files[position]
        if (holder != null && exclusion != null) holder.check.apply {
            isChecked = exclusion(file.id)
            isEnabled = exclusionEditable()
            contentDescription = context.getString(R.string.library_exclusions_check, file.name)
            setOnClickListener { toggleExclusion(file.id) }
        }
        row.text = labels[position]
        val leading = context.icon(file.typeSymbol, row.currentTextColor)
            ?.apply { setBounds(0, 0, context.dp(22), context.dp(22)) }
        val trailing = if (file.folder) context.icon(Symbol.ChevronEnd, row.currentTextColor)?.apply {
            isAutoMirrored = true
            setBounds(0, 0, context.dp(20), context.dp(20))
        } else null
        row.setCompoundDrawablesRelative(leading, null, trailing, null)
        return view
    }
}
