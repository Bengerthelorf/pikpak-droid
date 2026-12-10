package com.snaix.pikpak.drive

import android.os.Parcelable
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.drive.preview.FolderCoverItem
import com.snaix.pikpak.drive.preview.FolderCovers
import com.snaix.pikpak.drive.preview.PreviewFile
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.WorkspaceAdapter
import com.snaix.pikpak.workspace.WorkspaceRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class FolderCoverPicker(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val root: CloudFile,
) {
    private class Directory(val file: CloudFile) {
        var entries: List<CloudFile>? = null
        var scroll: Parcelable? = null
    }

    private val builder = AlertDialog.Builder(activity)
    private val context = builder.context
    private val account = model.transferAccountScope()
    private val path = mutableListOf(Directory(root))
    private val selected = model.folderCovers.selection(root).toMutableList()
    private val adapter = WorkspaceAdapter(activity.lifecycleScope, model.previews)
    private val layout = LinearLayoutManager(context)
    private val list = object : RecyclerView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // A dialog can measure its custom view with AT_MOST, allowing rows to shrink around their labels.
            val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY)
            } else widthMeasureSpec
            super.onMeasure(width, heightMeasureSpec)
        }
    }.apply {
        layoutManager = layout
        itemAnimator = null
        adapter = this@FolderCoverPicker.adapter
    }
    private val navigation = FolderPathBar(context, ::goUp)
    private val count = context.label(size = 14f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val feedback = LoadingMessage(context)
    private val retry = context.button(context.getString(R.string.ui_retry), ::openDirectory)
    private val back = object : PreviewBackCallback({ list }) {
        override fun handleOnBackPressed() {
            restorePreview(animate = false)
            goUp()
        }
    }
    private var load: Job? = null
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) { accountMatches() }
        override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()
    }

    val dialog: AlertDialog = builder.setTitle(root.name)
        .setView(context.dialogForm(listOf(navigation, count, feedback, retry)).apply {
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(272), 1f))
        })
        .setPositiveButton(R.string.ui_save_cover) { _, _ -> save(selected.toList()) }
        .setNeutralButton(R.string.ui_choose_automatically) { _, _ -> save(emptyList()) }
        .setNegativeButton(R.string.ui_cancel, null)
        .create().apply {
            setOnShowListener {
                onBackPressedDispatcher.addCallback(this, back)
                activity.lifecycle.addObserver(lifecycleObserver)
                openDirectory()
            }
            setOnDismissListener {
                load?.cancel()
                activity.lifecycle.removeObserver(lifecycleObserver)
                list.adapter = null
            }
        }

    private fun accountMatches(): Boolean {
        if (account == model.transferAccountScope()) return true
        dialog.dismiss()
        return false
    }

    private fun save(items: List<FolderCoverItem>) {
        if (accountMatches()) model.applyFolderCover(root, items)
    }

    private fun openDirectory() {
        load?.cancel()
        if (!accountMatches()) return
        val directory = path.last()
        if (path.size > 1) rememberParentPath(currentParentPath())
        back.isEnabled = path.size > 1
        navigation.display(path.map { it.file.name }, showRoot = false)
        updateCount()
        directory.entries?.let { files ->
            display(files)
            directory.scroll?.let(layout::onRestoreInstanceState)
            return
        }
        adapter.submit(emptyList())
        list.scrollToPosition(0)
        showFeedback(R.string.ui_loading_folder, loading = true)
        load = activity.lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { model.folderCovers.candidates(directory.file.id) }
                if (path.last() !== directory || !accountMatches()) return@launch
                val ancestors = path.map { it.file.id }.toSet()
                val files = entries.filterNot { it.id in ancestors }
                val parent = directory.file.id.takeUnless { it == root.id }
                val visibleIds = files.map(CloudFile::id).toSet()
                selected.removeAll { it.parentId == parent && it.id !in visibleIds }
                directory.entries = files
                display(files)
                if (directory.file.id == root.id) restoreSavedPaths(directory, files)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (path.last() === directory && accountMatches()) showFeedback(R.string.ui_cover_load_failed, failed = true)
            }
        }
    }

    private fun display(files: List<CloudFile>) {
        showFeedback(R.string.ui_no_cover_candidates.takeIf { files.isEmpty() })
        val directory = path.last()
        val selectedIds = selected.map(FolderCoverItem::id).toSet()
        val selectedParentIds = selected.flatMap { it.parentPath ?: listOfNotNull(it.parentId) }.toSet()
        adapter.submit(files.map { file ->
            WorkspaceRow(
                file.name,
                detail = if (file.folder) context.getString(R.string.ui_folder) else null,
                icon = if (file.folder) Symbol.Folder else Symbol.Image,
                selected = file.id in selectedIds,
                hasSelectedDescendants = file.folder && file.id in selectedParentIds,
                thumbnail = if (!file.folder && file.thumbnail != null) PreviewFile(file, canRefreshLink = true) else null,
                fileId = file.id,
                toggleSelection = { path.last() === directory && toggle(file) },
            ) {
                if (path.last() === directory) {
                    if (file.folder) enter(file) else toggle(file)
                }
            }
        })
        updateCount()
    }

    private fun currentParentPath() = path.drop(1).map { it.file.id }

    private fun rememberParentPath(parents: List<String>) {
        val parentId = parents.last()
        for ((index, item) in selected.withIndex()) {
            if (item.parentId == parentId && item.parentPath != parents) {
                selected[index] = item.copy(parentPath = parents)
            }
        }
    }

    private suspend fun restoreSavedPaths(directory: Directory, files: List<CloudFile>) {
        val unresolved = selected.filter { it.parentPath == null }.mapNotNull(FolderCoverItem::parentId).distinct()
        for (parentId in unresolved) {
            if (files.any { it.folder && it.id == parentId }) continue
            val parents = model.readFolderCoverPath(root.id, parentId)?.takeIf { it.isNotEmpty() } ?: continue
            if (path.last() !== directory || !accountMatches()) return
            rememberParentPath(parents)
            display(files)
        }
    }

    private fun enter(folder: CloudFile) {
        if (!accountMatches()) return
        path.last().scroll = layout.onSaveInstanceState()
        path.add(Directory(folder))
        openDirectory()
    }

    private fun goUp() {
        if (path.size <= 1) return
        path.removeAt(path.lastIndex)
        openDirectory()
    }

    private fun toggle(file: CloudFile): Boolean {
        if (!accountMatches()) return false
        val index = selected.indexOfFirst { it.id == file.id }
        val checked = if (index >= 0) {
            selected.removeAt(index)
            false
        } else {
            val parents = currentParentPath()
            val replaced = selected.indexOfFirst { it.id in parents }
            if (replaced < 0 && selected.size >= FolderCovers.LIMIT) {
                Toast.makeText(context, context.getString(R.string.ui_cover_selection_limit, FolderCovers.LIMIT), Toast.LENGTH_SHORT).show()
                return false
            }
            val parent = parents.lastOrNull()
            val item = FolderCoverItem(file.id, parent, parents.takeIf { it.isNotEmpty() })
            if (replaced >= 0) {
                selected[replaced] = item
                selected.removeAll { it.id in parents }
                Toast.makeText(context, R.string.ui_cover_subitem_replaces_folder, Toast.LENGTH_SHORT).show()
            } else {
                selected.add(item)
            }
            true
        }
        display(path.last().entries.orEmpty())
        return checked
    }

    private fun updateCount() {
        count.text = context.getString(R.string.ui_cover_selection_count, FolderCovers.LIMIT, selected.size)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = selected.isNotEmpty()
    }

    private fun showFeedback(label: Int?, loading: Boolean = false, failed: Boolean = false) {
        feedback.display(label?.let(context::getString), loading)
        retry.showWhen(failed)
    }
}
