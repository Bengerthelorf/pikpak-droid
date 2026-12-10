package com.snaix.pikpak.drive

import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.ui.LoadingMessage
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.dialogForm
import com.snaix.pikpak.workspace.CloudModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class FolderRelocationPicker(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
    private val files: List<CloudFile>,
    private val operation: String,
    private val verb: String,
    private val allowed: () -> Boolean = { true },
) {
    private val session = model.accountSession()
    private val owner = model.transferAccountScope()
    private val excluded = files.filter(CloudFile::folder).mapTo(mutableSetOf(), CloudFile::id)
    private val root = activity.getString(R.string.ui_cloud_drive)
    private var browsing = emptyList<Folder>()

    private fun current() = allowed() && model.signedIn &&
        owner == model.transferAccountScope() && session == model.accountSession()

    fun reviewDrop(id: String) = review(id) {}

    fun browse(path: List<Folder> = browsing) {
        if (!current()) return
        browsing = path
        val selection = CloudFolderSelection.Destination(verb, excluded,
            confirm = { review(it.id) { browse() } },
            search = { route -> browsing = route; search() },
            recent = { route -> browsing = route; recent() },
            navigate = { browsing = it })
        actions.show(CloudFolderPicker(activity, activity.getString(R.string.ui_relocate_to, verb), selection,
            readFolder = model::readDriveFolder, readCachedFolder = model::readCachedDriveFolder,
            isCurrentAccount = ::current, initialPath = path,
        ).dialog)
    }

    private fun recent() {
        if (!current()) return
        if (model.driveActivityOwner() == null) {
            model.notice = activity.getString(R.string.folder_shortcuts_unavailable)
            return
        }
        activity.lifecycleScope.launch {
            try {
                val targets = model.folderShortcuts().targets.filter { it.folders.none { f -> f.id in excluded } }
                if (!current()) return@launch
                val choices = targets.map { route ->
                    Choice(route.folders.lastOrNull()?.name ?: root, Symbol.Clock, route.details(root)) {
                        review(route.id, ::recent)
                    }
                } + Choice(activity.getString(R.string.folder_target_browse), Symbol.Folder) { browse() }
                actions.choices(activity.getString(R.string.folder_recent_targets), choices)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (current()) model.notice = activity.getString(R.string.folder_shortcuts_unavailable)
            }
        }
    }

    private fun search(initial: String = "") {
        if (!current()) return
        val field = actions.textField(activity.getString(R.string.search_input_hint), initial)
        val status = LoadingMessage(activity)
        val list = ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, mutableListOf())
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.folder_target_search)
            .setAdapter(list, null)
            .setNegativeButton(R.string.folder_target_browse) { _, _ -> browse() }
            .setNeutralButton(R.string.search_previous_page, null)
            .setPositiveButton(R.string.search_next_page, null).create()
        var job: Job? = null
        var targets = emptyList<FolderTarget>()
        var next: FolderTargetCursor? = null
        val history = mutableListOf<FolderTargetCursor>()

        fun displayTargets() {
            val duplicates = targets.groupingBy { it.file.name.lowercase() }.eachCount()
            list.setNotifyOnChange(false)
            list.clear()
            list.addAll(targets.map { target ->
                val detail = target.path?.details(root) ?: if (duplicates.getValue(target.file.name.lowercase()) > 1) {
                    activity.getString(R.string.folder_target_check_parent, target.file.parentId ?: target.file.id)
                } else activity.getString(R.string.folder_target_check_path)
                activity.getString(R.string.folder_target_row, target.file.name, detail)
            })
            list.notifyDataSetChanged()
        }

        fun load(debounce: Boolean = false) {
            job?.cancel()
            val term = field.value.trim()
            list.clear()
            targets = emptyList()
            next = null
            val previous = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            val forward = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            previous.isEnabled = false
            forward.isEnabled = false
            if (term.isEmpty()) {
                status.display(activity.getString(R.string.folder_target_enter_name))
                return
            }
            status.display(activity.getString(R.string.ui_loading_folder), loading = true)
            job = activity.lifecycleScope.launch {
                try {
                    if (debounce) delay(250)
                    val page = model.readFolderTargets(term, FolderRoute(browsing), history.lastOrNull(), excluded)
                    if (!current() || !dialog.isShowing) return@launch
                    if (page.restarted) history.clear()
                    targets = page.files
                    next = page.next
                    displayTargets()
                    status.display(when {
                        !page.indexed -> activity.getString(R.string.folder_target_local_only)
                        targets.isEmpty() && next == null -> activity.getString(R.string.ui_no_matching_files)
                        else -> null
                    })
                    forward.isEnabled = next != null
                    previous.isEnabled = history.isNotEmpty()
                    dialog.listView.setSelection(0)
                    val paths = duplicatePaths(page.files)
                    if (paths.isNotEmpty() && current() && dialog.isShowing) {
                        targets = targets.mapNotNull { target ->
                            val path = paths[target.file.id] ?: return@mapNotNull target
                            if (path.folders.any { it.id in excluded }) null else target.copy(path = path)
                        }
                        displayTargets()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    if (current()) status.display(error.message ?: activity.getString(R.string.ui_load_failed))
                }
            }
        }
        dialog.setOnShowListener {
            dialog.listView.addHeaderView(activity.dialogForm(listOf(field.layout, status)), null, false)
            dialog.listView.setOnItemClickListener { _, _, position, _ ->
                targets.getOrNull(position - dialog.listView.headerViewsCount)?.let { candidate ->
                    review(candidate.file.id) { search(field.value) }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (history.removeLastOrNull() != null) load()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                next?.let { history += it; load() }
            }
            field.edit.doAfterTextChanged { history.clear(); load(debounce = true) }
            load()
        }
        dialog.setOnDismissListener { job?.cancel() }
        actions.show(dialog)
    }

    private suspend fun duplicatePaths(rows: List<FolderTarget>): Map<String, FolderRoute> {
        val duplicates = rows.groupingBy { it.file.name.lowercase() }.eachCount()
        val ambiguous = rows.filter { it.path == null && duplicates.getValue(it.file.name.lowercase()) > 1 }.take(6)
        if (ambiguous.isEmpty()) return emptyMap()
        return coroutineScope {
            ambiguous.map { target ->
                async {
                    val path = try {
                        withTimeoutOrNull(1_800) { model.reviewFolderTarget(target.file.id, emptySet()) }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    }
                    path?.let { target.file.id to it }
                }
            }.awaitAll().filterNotNull().toMap()
        }
    }

    private fun review(id: String, back: () -> Unit) {
        if (!current()) return
        val pending = AlertDialog.Builder(activity).setMessage(R.string.search_locating_folder)
            .setNegativeButton(R.string.ui_cancel) { _, _ -> back() }.create()
        actions.show(pending)
        val job = activity.lifecycleScope.launch {
            try {
                val route = model.reviewFolderTarget(id, excluded)
                if (!current() || !pending.isShowing) return@launch
                val target = route.folders.lastOrNull()?.name ?: root
                actions.show(AlertDialog.Builder(activity).setTitle(activity.getString(R.string.ui_relocate_to, verb))
                    .setMessage(route.details(root))
                    .setNegativeButton(R.string.ui_cancel) { _, _ -> back() }
                    .setPositiveButton(verb) { _, _ ->
                        if (current()) model.relocateTo(files, operation, route,
                            activity.getString(R.string.ui_relocating, verb),
                            activity.getString(R.string.ui_relocated_to, verb, target))
                    }.create())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (current() && pending.isShowing) {
                    back()
                    model.notice = error.message ?: activity.getString(R.string.folder_target_invalid)
                }
            }
        }
        pending.setOnDismissListener { job.cancel() }
    }
}
