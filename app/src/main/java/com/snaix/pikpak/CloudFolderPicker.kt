package com.snaix.pikpak

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.appcompat.R as Sesl
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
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
}

internal class CloudFolderPicker(
    private val activity: AppCompatActivity,
    title: CharSequence,
    private val selection: CloudFolderSelection,
    private val readFolder: suspend (String) -> List<CloudFile>,
    private val readCachedFolder: suspend (String) -> List<CloudFile>? = { null },
    private val isCurrentAccount: () -> Boolean = { true },
    initialPath: List<Folder> = emptyList(),
) {
    private val builder = AlertDialog.Builder(activity)
    private val context = builder.context
    private val destination = selection as? CloudFolderSelection.Destination
    private val path = mutableListOf(Folder("", context.getString(R.string.ui_cloud_drive))).apply {
        addAll(initialPath.filter { it.id.isNotEmpty() }.distinctBy(Folder::id))
    }
    private val navigation = FolderPathBar(context, ::goUp)
    private val status = LoadingMessage(context)
    private val rows = CloudFolderRows(context, selection is CloudFolderSelection.Subtitle)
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

    val dialog: AlertDialog = builder.setTitle(title)
        .setAdapter(rows, null)
        .setNegativeButton(R.string.ui_cancel, null)
        .setPositiveButton(R.string.ui_retry, null)
        .create().apply {
            setOnShowListener {
                val header = buildList {
                    add(navigation)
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
                }
                listView.addHeaderView(context.dialogForm(header), null, false)
                listView.setOnItemClickListener { parent, _, position, _ ->
                    val file = parent.getItemAtPosition(position) as? CloudFile ?: return@setOnItemClickListener
                    if (accountMatches()) openItem(file)
                }
                onBackPressedDispatcher.addCallback(this, back)
                activity.lifecycle.addObserver(lifecycleObserver)
                showDirectory()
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
        updateAction(ready = false)
        fun List<CloudFile>.visibleEntries() = filter {
            it.id.isNotBlank() && it.id !in ignored && (it.folder || destination == null && subtitleMime(it.name) != null)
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
                val emptyText = if (destination == null) R.string.subtitle_picker_empty else R.string.ui_no_child_folders
                status.display(if (files.isEmpty()) context.getString(emptyText) else null)
                updateAction(ready = true)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!accountMatches()) return@launch
                status.display(error.localizedMessage?.takeIf(String::isNotBlank) ?: context.getString(R.string.ui_load_failed))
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
    onSelected: (CloudFile) -> Unit,
): AlertDialog = CloudFolderPicker(
    activity, activity.getString(R.string.ui_cloud_subtitles), CloudFolderSelection.Subtitle(onSelected),
    readFolder, readCachedFolder, isCurrentAccount, initialPath,
).dialog.also(AlertDialog::show)

private class CloudFolderRows(private val context: Context, private val disambiguate: Boolean) : BaseAdapter() {
    private var files: List<CloudFile> = emptyList()
    private var labels = emptyArray<String>()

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
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView as? TextView ?: LayoutInflater.from(context)
            .inflate(Sesl.layout.sesl_select_dialog_item, parent, false) as TextView
        val file = files[position]
        row.text = labels[position]
        row.setSingleLine(false)
        row.maxLines = 2
        row.ellipsize = TextUtils.TruncateAt.END
        row.compoundDrawablePadding = context.dp(12)
        val leading = context.icon(if (file.folder) Symbol.Folder else Symbol.Text, row.currentTextColor)
            ?.apply { setBounds(0, 0, context.dp(22), context.dp(22)) }
        val trailing = if (file.folder) context.icon(Symbol.ChevronEnd, row.currentTextColor)?.apply {
            isAutoMirrored = true
            setBounds(0, 0, context.dp(20), context.dp(20))
        } else null
        row.setCompoundDrawablesRelative(leading, null, trailing, null)
        return row
    }
}
