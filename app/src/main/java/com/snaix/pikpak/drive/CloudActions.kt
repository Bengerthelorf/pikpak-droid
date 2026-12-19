package com.snaix.pikpak.drive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.snaix.pikpak.account.PrivacyActivity
import kotlinx.coroutines.flow.combine
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.snaix.pikpak.*
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.preview.PreviewFile
import com.snaix.pikpak.drive.preview.ResourcePreviewActions
import com.snaix.pikpak.library.MediaLibraryActions
import com.snaix.pikpak.library.ScreenCatalogActions
import com.snaix.pikpak.player.*
import com.snaix.pikpak.settings.*
import com.snaix.pikpak.share.FollowShareStatus
import com.snaix.pikpak.share.FollowedShare
import com.snaix.pikpak.share.ListedShare
import com.snaix.pikpak.share.sharedFilePreviewDialog
import com.snaix.pikpak.transfer.*
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.Page
import com.snaix.pikpak.workspace.WidgetPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Choice(
    val title: String,
    val icon: Symbol,
    val detail: String? = null,
    val dangerous: Boolean = false,
    val opensSubmenu: Boolean = false,
    val selected: Boolean? = null,
    val separated: Boolean = false,
    val submenu: (() -> List<Choice>)? = null,
    val action: () -> Unit = {},
)

internal enum class DriveAction(val id: Int, val label: Int, val icon: Symbol) {
    Move(R.id.selection_move, R.string.ui_move, Symbol.Move),
    Copy(R.id.selection_copy, R.string.ui_copy, Symbol.Copy),
    Share(R.id.selection_share, R.string.ui_share, Symbol.Share),
    Trash(R.id.selection_trash, R.string.ui_delete, Symbol.Trash),
}

internal class CloudActions(private val context: AppCompatActivity, private val model: CloudModel) {
    private var dialog: android.app.Dialog? = null
    private var childPreview: android.app.Dialog? = null
    val driveSearch by lazy { DriveSearchActions(context, model, this) }
    val batch by lazy { BatchMutationActions(context, model, this) }
    val duplicates by lazy { DuplicateActions(context, model, this) }
    val driveSpace by lazy { DriveSpaceActions(context, model, this) }

    fun showDriveFileTree() = showDriveTree(context, model, this)
    val screenCatalog by lazy { ScreenCatalogActions(context, model, this) { play(it) } }
    val resourcePreviews by lazy { ResourcePreviewActions(context, model, this) }
    val library by lazy {
        MediaLibraryActions(context, model, this) { file, resume, allowed ->
            play(file, libraryResume = resume, allowed = allowed)
        }
    }
    var chooseUpload: (Folder) -> Unit = {}
    var chooseUploadTree: (Folder) -> Unit = {}
    var chooseSave: (CloudFile) -> Unit = {}
    var chooseTree: (List<CloudFile>) -> Unit = {}
    var chooseTransferAccess: (TransferKey) -> Unit = {}
    var chooseHash: () -> Unit = {}
    var chooseLocalVideo: () -> Unit = {}
    var chooseTorrent: () -> Unit = {}
    var chooseLocalZip: () -> Unit = {}

    private fun visible() = !context.isFinishing && !context.isDestroyed &&
        context.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        context.appPrivacy?.state?.value?.locked != true

    fun show(next: android.app.Dialog) {
        if (context.isDestroyed || context.isFinishing || context.appPrivacy?.state?.value?.locked == true) return
        dismissDialogs()
        dialog = next
        next.show()
    }

    fun dismissDialogs() {
        dismissActionSheet()
        childPreview?.dismiss()
        childPreview = null
        dialog?.dismiss()
        dialog = null
    }

    fun showChildPreview(next: android.app.Dialog) {
        childPreview?.dismiss()
        childPreview = next
        next.show()
    }

    fun choices(title: String, items: List<Choice>, allowWhileBusy: Boolean = false, shortcuts: List<Choice> = emptyList()) {
        val manager = context.supportFragmentManager
        if ((model.busy != null && !allowWhileBusy) || items.isEmpty() || manager.isStateSaved) return
        dismissDialogs()
        CloudActionSheet().apply {
            heading = title
            actions = items
            this.shortcuts = shortcuts
        }.showNow(manager, CloudActionSheet.TAG)
    }

    private fun dismissActionSheet() {
        val manager = context.supportFragmentManager
        val sheet = manager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet ?: return
        if (manager.isStateSaved) sheet.dismissAllowingStateLoss() else sheet.dismissNow()
    }

    fun result(
        title: String, body: String, copyLabel: String? = null,
        updates: Flow<String>? = null, onCopy: () -> Unit = {},
    ) {
        val text = context.label(body, 15f).apply {
            setTextIsSelectable(true)
            setPadding(context.dp(24), context.dp(9), context.dp(24), context.dp(12))
        }
        val scroll = ScrollView(context).apply { addView(text) }
        val builder = AlertDialog.Builder(context).setTitle(title).setView(scroll).setPositiveButton(context.getString(R.string.ui_done), null)
        if (copyLabel != null) builder.setNeutralButton(copyLabel) { _, _ -> onCopy() }
        val box = builder.create()
        show(box)
        if (updates != null) {
            val job = context.lifecycleScope.launch { updates.collect { text.text = it } }
            box.setOnDismissListener { job.cancel() }
        }
    }

    fun confirm(title: String, body: String, button: String, dangerous: Boolean = false, perform: () -> Unit) {
        if (model.busy != null) return
        val box = AlertDialog.Builder(context).setTitle(title).setMessage(body)
            .setPositiveButton(button) { _, _ -> perform() }
            .setNegativeButton(context.getString(R.string.ui_cancel), null).create()
        show(box)
        if (dangerous) box.getButton(AlertDialog.BUTTON_POSITIVE)
            .setTextColor(context.themeColor(com.google.android.material.R.attr.colorError))
    }

    fun refresh() = model.refreshFromUi()

    fun retryOpening(retry: () -> Unit): (String) -> Unit {
        val stamp = model.accountSession()
        val route = model.location
        fun current() = visible() && model.signedIn && model.location === route && model.accountSession() == stamp
        return { message ->
            if (current()) com.google.android.material.snackbar.Snackbar.make(
                context.findViewById(android.R.id.content), message,
                com.google.android.material.snackbar.Snackbar.LENGTH_LONG
            ).setAction(R.string.ui_retry) { if (current() && model.busy == null) retry() }.show()
        }
    }

    fun observeNotices(active: () -> Boolean) {
        val host = context as PrivacyActivity
        host.lifecycleScope.launch {
            host.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.observe { model.pendingNotice.takeIf { active() } }
                    .combine(host.privacy.state) { event, state -> event.takeUnless { state.locked } }
                    .collect { event ->
                        if (event == null || event !== model.pendingNotice || !visible() || !active()) return@collect
                        // Stale messages may contain filenames from a previous visit.
                        if (android.os.SystemClock.elapsedRealtime() - event.createdAt <= 60_000L) {
                            val window = (childPreview?.takeIf { it.isShowing } ?: dialog?.takeIf { it.isShowing })?.window
                            val anchor = window?.findViewById<View>(android.R.id.content)
                                ?: context.findViewById(android.R.id.content)
                            Snackbar.make(anchor, event.message, Snackbar.LENGTH_LONG).setTextMaxLines(6).show()
                        }
                        model.acknowledge(event)
                    }
            }
        }
    }

    var captureWorkspaceAnchor: () -> DriveWorkspaceAnchor? = { null }

    fun workspaceTabs() {
        val owner = model.driveActivityOwner() ?: return
        val stamp = model.accountSession()
        val root = appString(R.string.ui_cloud_drive)
        val state = model.driveWorkspaces
        fun current() = owner == model.driveActivityOwner() && stamp == model.accountSession()
        fun saveAnchor() {
            captureWorkspaceAnchor()?.let { model.saveWorkspaceAnchor(model.location, it) }
        }
        choices(appString(R.string.workspace_tabs), buildList {
            if (state.tabs.size < DriveWorkspaces.LIMIT && model.location.drivePath.isNotEmpty()) {
                add(Choice(appString(R.string.workspace_tab_new), Symbol.Plus) {
                    if (current()) {
                        saveAnchor()
                        model.createWorkspaceTab(captureWorkspaceAnchor())
                    }
                })
            }
            state.tabs.forEach { tab ->
                val folder = tab.route.folders.lastOrNull()?.name ?: root
                val detail = listOf(tab.route.details(root), tab.filter).filter(String::isNotBlank).joinToString("\n")
                add(Choice(folder, Symbol.Folder, detail, selected = tab.id == model.location.workspaceTabId) {
                    if (current()) {
                        saveAnchor()
                        model.selectWorkspaceTab(tab.id)
                    }
                })
            }
            val active = state.activeTab()
            if (active != null) add(Choice(appString(R.string.workspace_tab_close), Symbol.Exit, separated = true) {
                if (current()) model.closeWorkspaceTab(active.id)
            })
        })
    }

    fun offlineLibrary() {
        val title = context.getString(R.string.offline_library)
        val access = model.playbackAccess()
        if (access == null) {
            result(title, context.getString(R.string.offline_account_unavailable))
            return
        }
        fun current() = visible() && access == model.playbackAccess()
        context.lifecycleScope.launch {
            val downloads = model.offlineDownloads(access).distinctBy { it.uri }
            if (!current()) return@launch
            if (downloads.isEmpty()) {
                result(title, context.getString(R.string.offline_no_downloads))
                return@launch
            }
            choices(title, downloads.map { download ->
                Choice(download.name, Symbol.Download,
                    detail = if (download.hasGrant) readableBytes(download.bytes)
                    else context.getString(R.string.offline_access_lost)) {
                    context.lifecycleScope.launch open@ {
                        if (!current()) return@open
                        val latest = model.offlineDownloads(access).firstOrNull { it == download }
                        val readable = withContext(Dispatchers.IO) { latest?.canOpen(context.contentResolver) == true }
                        if (!current()) return@open
                        if (readable) context.startActivity(PlaybackIntents.offlineIntent(context, download, access))
                        else result(title, context.getString(R.string.offline_access_lost))
                    }
                }
            }, allowWhileBusy = true)
        }
    }

    fun create() {
        val folder = model.folder
        choices(context.getString(R.string.ui_add_to, folder.name), listOf(Choice(context.getString(R.string.ui_new_folder), Symbol.Folder) { mkdir() }) +
            uploadChoices(folder) + listOf(
                Choice(context.getString(R.string.ui_new_cloud_download), Symbol.Download, context.getString(R.string.ui_cloud_download_description)) { addTask(destination = folder) },
                Choice(context.getString(R.string.ui_open_share), Symbol.Link) { openShare() },
                Choice(context.getString(R.string.resource_torrent_preview), Symbol.Document) { chooseTorrent() },
                Choice(context.getString(R.string.resource_local_zip), Symbol.Archive) { chooseLocalZip() },
            ))
    }

    fun newUpload() {
        if (model.busy != null) return
        pickFolder(context.getString(R.string.ui_upload_to_picker), context.getString(R.string.ui_select)) { folder ->
            choices(context.getString(R.string.ui_upload_to, folder.name), uploadChoices(folder))
        }
    }

    private fun uploadChoices(folder: Folder) = listOf(
        Choice(context.getString(R.string.ui_upload_files), Symbol.Upload, context.getString(R.string.ui_select_device_files)) {
            chooseUpload(folder)
        },
        Choice(context.getString(R.string.ui_upload_folder), Symbol.Folder, context.getString(R.string.ui_preserve_folder_structure)) {
            chooseUploadTree(folder)
        },
    )

    fun viewOptions() = driveViewOptions(model)

    fun fileMenu(file: CloudFile) = fileMenu(listOf(file))

    fun selectionAction(action: DriveAction) {
        if (model.mutationRunning) return batch.history()
        val files = model.chosen
        if (files.isNotEmpty() && model.busy == null && model.page != Page.Trash && model.page != Page.SharedFiles)
            performDriveAction(action, files)
    }

    private fun performDriveAction(action: DriveAction, files: List<CloudFile>) {
        when (action) {
            DriveAction.Move -> relocate(files, "move", context.getString(R.string.ui_move))
            DriveAction.Copy -> relocate(files, "copy", context.getString(R.string.ui_copy))
            DriveAction.Share -> createShare(files)
            DriveAction.Trash -> {
                val access = model.batchAccess()
                if (access == null) {
                    model.notice = context.getString(R.string.batch_account_unavailable)
                    return
                }
                confirm(context.getString(R.string.ui_move_to_trash), context.getString(R.string.ui_move_to_trash_confirm, files.size), context.getString(R.string.ui_move_to_trash)) {
                    model.trashWithHistory(files, access)
                }
            }
        }
    }

    fun selectionMenu(anchor: View? = null) {
        if (model.mutationRunning) return batch.history()
        val files = model.chosen
        if (files.isEmpty() || model.busy != null) return
        if (model.page == Page.Trash || model.page == Page.SharedFiles) return fileMenu(files)
        val options = driveOptions(files, selecting = true)
        if (anchor == null) {
            choices(files.singleOrNull()?.name ?: context.getString(R.string.ui_selected_count, files.size), options)
            return
        }
        val origin = model.location
        val ids = files.map(CloudFile::id).toSet()
        androidx.appcompat.widget.PopupMenu(context, anchor, Gravity.END).apply {
            options.forEach { choice ->
                menu.add(choice.title).setOnMenuItemClickListener {
                    if (model.location == origin && model.selected.toSet() == ids && !model.mutationRunning && model.busy == null) {
                        val children = choice.submenu
                        if (children == null) choice.action() else choices(choice.title, children())
                    }
                    true
                }
            }
        }.show()
    }

    private fun fileMenu(files: List<CloudFile>) {
        if (files.isEmpty()) return
        val title = files.singleOrNull()?.name ?: context.getString(R.string.ui_selected_count, files.size)
        val ids = files.map(CloudFile::id)
        val options = when (model.page) {
            Page.Trash -> listOf(
                Choice(context.getString(R.string.ui_restore), Symbol.Refresh) {
                    model.command(context.getString(R.string.ui_restoring), "restore", "ids" to ids, done = context.getString(R.string.ui_restored))
                },
                Choice(context.getString(R.string.ui_permanent_delete), Symbol.Trash, dangerous = true) {
                    confirm(context.getString(R.string.ui_permanent_delete), context.getString(R.string.ui_permanent_delete_confirm, files.size), context.getString(R.string.ui_permanent_delete), true) {
                        model.command(context.getString(R.string.ui_permanent_deleting), "destroy", "ids" to ids, done = context.getString(R.string.ui_deleted))
                    }
                },
            )
            Page.SharedFiles -> buildList {
                files.singleOrNull()?.takeUnless { it.folder }?.let { file ->
                    add(Choice(context.getString(R.string.ui_preview), file.typeSymbol) { sharedPreview(file) })
                }
                add(Choice(context.getString(R.string.ui_restore_to_drive), Symbol.Download) { saveShare(files) })
                add(Choice(context.getString(R.string.ui_select), Symbol.Check) { files.forEach(model::select) })
            }
            else -> {
                val shortcuts = DriveAction.entries.map { action ->
                    Choice(context.getString(action.label), action.icon, dangerous = action == DriveAction.Trash) {
                        performDriveAction(action, files)
                    }
                }
                choices(title, driveOptions(files, selecting = false), shortcuts = shortcuts)
                return
            }
        }
        choices(title, options)
    }

    private fun driveOptions(files: List<CloudFile>, selecting: Boolean): List<Choice> = buildList {
        val single = files.singleOrNull()
        val libraryAvailable = model.playbackAccess() != null
        fun group(label: Int, icon: Symbol, items: List<Choice>) {
            if (items.size == 1) add(items.single())
            else if (items.isNotEmpty()) add(Choice(context.getString(label), icon, submenu = { items }))
        }
        if (single != null && (model.page != Page.Files || model.location.search != null)) {
            add(Choice(context.getString(R.string.search_show_in_folder), Symbol.Folder) { model.showInFolder(single) })
        }
        if (single != null) {
            val edits = buildList {
                add(Choice(context.getString(R.string.ui_rename), Symbol.Rename) { rename(single) })
                if (single.folder && model.page == Page.Files) {
                    add(Choice(context.getString(R.string.ui_choose_folder_cover), Symbol.Image) { chooseFolderCover(single) })
                } else if (!single.folder && libraryAvailable) {
                    add(Choice(context.getString(R.string.library_annotation), Symbol.Tag) { library.annotation(single) })
                }
            }
            if (selecting) addAll(edits) else group(R.string.drive_edit, Symbol.Rename, edits)
        } else {
            add(Choice(context.getString(R.string.batch_rename), Symbol.Rename) { batch.rename(files) })
        }
        group(R.string.ui_download, Symbol.Download, buildList {
            add(Choice(context.getString(R.string.ui_download_to_device), Symbol.Download) { download(files) })
            if (single != null && !single.folder) add(Choice(context.getString(R.string.ui_copy_download_link), Symbol.Link) {
                withLinks(single) { response ->
                    val uri = httpsUri(response.stringOrNull("download"))
                    if (uri == null) model.notice = context.getString(R.string.ui_no_download_link)
                    else copy(uri.toString(), context.getString(R.string.ui_download_link), sensitive = true)
                }
            })
        })
        if (files.any { !it.starred }) add(Choice(context.getString(R.string.ui_add_favorite), Symbol.Star) {
            model.command(context.getString(R.string.ui_favoriting), "star", "ids" to files.filterNot(CloudFile::starred).map(CloudFile::id), done = context.getString(R.string.ui_favorited))
        })
        if (files.any(CloudFile::starred)) add(Choice(context.getString(R.string.ui_unfavorite), Symbol.Star) {
            model.command(context.getString(R.string.ui_unfavoriting), "unstar", "ids" to files.filter(CloudFile::starred).map(CloudFile::id), done = context.getString(R.string.ui_unfavorited))
        })
        if (single != null) {
            if (single.folder && libraryAvailable) {
                add(Choice(context.getString(R.string.library_add_destination), Symbol.Movie) { library.addFolder(single) })
            } else if (single.category == FileCategory.Video || single.category == FileCategory.Audio) {
                group(R.string.drive_playback, Symbol.Play, buildList {
                    if (single.thumbnail != null || single.category == FileCategory.Video)
                        add(Choice(context.getString(R.string.ui_preview), Symbol.Image) { quickPreview(single) })
                    add(Choice(context.getString(R.string.ui_external_player), Symbol.External) { externalPlay(single) })
                    if (libraryAvailable && single.category == FileCategory.Video) {
                        add(Choice(context.getString(R.string.queue_add), Symbol.Plus) { model.addVideoToQueue(single) })
                        add(Choice(context.getString(R.string.queue_title), Symbol.ListView) { showVideoQueue() })
                        add(Choice(context.getString(R.string.screen_catalog), Symbol.Movie, opensSubmenu = true) { screenCatalog.open(single) })
                    }
                    if (libraryAvailable) add(Choice(context.getString(R.string.stream_cache_clear), Symbol.Trash) {
                        model.clearPlaybackCache(single)
                    })
                })
            } else if (!single.folder) {
                if (single.thumbnail != null || single.category in setOf(FileCategory.Image, FileCategory.Text))
                    add(Choice(context.getString(R.string.ui_preview), single.typeSymbol) { quickPreview(single) })
                if (single.extension in setOf("zip", "rar", "7z")) {
                    add(Choice(context.getString(R.string.resource_cloud_archive), Symbol.Archive) { resourcePreviews.archive(single) })
                }
            }
            add(Choice(context.getString(R.string.ui_details), Symbol.Info) { detail(single) })
        }
        if (!selecting) add(Choice(context.getString(R.string.ui_select), Symbol.Check) { files.forEach(model::select) })
    }

    private fun chooseFolderCover(folder: CloudFile) {
        show(FolderCoverPicker(context, model, folder).dialog)
    }

    fun openFile(file: CloudFile) {
        if (model.selected.isNotEmpty()) { model.select(file); return }
        if (model.page == Page.Trash) { fileMenu(file); return }
        if (file.folder) { model.openFolder(file); return }
        if (model.page == Page.SharedFiles) { sharedPreview(file); return }
        openDriveMedia(file)
    }

    fun openDrawerFavorite(file: CloudFile) {
        if (file.folder) model.openDrawerFavoriteFolder(file)
        else openDriveMedia(file, useFolderCaptions = false)
    }

    private fun openDriveMedia(file: CloudFile, useFolderCaptions: Boolean = true) {
        when (file.category) {
            FileCategory.Video, FileCategory.Audio -> play(file, useFolderCaptions)
            FileCategory.Image -> imagePreview(PreviewFile(file, canRefreshLink = true), preferOriginal = true)
            FileCategory.Text -> textPreview(file)
            else -> detail(file)
        }
    }

    fun quickPreview(file: CloudFile) {
        if (file.folder || model.busy != null) return
        if (model.page == Page.SharedFiles) { sharedPreview(file); return }
        val canRefreshLink = model.page != Page.Trash
        when {
            canRefreshLink && file.category == FileCategory.Text -> textPreview(file)
            file.thumbnail != null || file.category == FileCategory.Image || file.category == FileCategory.Video ->
                imagePreview(PreviewFile(file, canRefreshLink))
            canRefreshLink -> detail(file)
        }
    }

    private fun sharedPreview(file: CloudFile) {
        val share = model.shareBrowser ?: return
        show(sharedFilePreviewDialog(context, model, share, file) {
            if (model.shareBrowser == share && model.signedIn) saveShare(listOf(file))
        })
    }

    private fun textPreview(file: CloudFile) {
        model.command(context.getString(R.string.ui_loading_preview), "text", "id" to file.id, refresh = false) {
            val value = it as JSONObject
            val text = value.optString("text")
            result(file.name, if (value.optBoolean("truncated")) context.getString(R.string.ui_text_truncation, text)
                else text.ifEmpty { context.getString(R.string.ui_empty_file) })
        }
    }

    private fun detail(file: CloudFile) {
        val origin = model.location
        model.command(context.getString(R.string.ui_loading_details), "info", "id" to file.id, refresh = false) { response ->
            if (model.location != origin || !model.signedIn) return@command
            val value = response as JSONObject
            val latest = { model.entries.firstOrNull { it.id == file.id } ?: file }
            val updates = if (file.folder) model.observe { latest().detailText(value) } else null
            result(file.name, latest().detailText(value), updates = updates)
        }
    }

    private fun withLinks(file: CloudFile, complete: (JSONObject) -> Unit) =
        model.command(context.getString(R.string.ui_loading_link), "links", "id" to file.id, refresh = false) {
            complete(it as JSONObject)
        }

    fun playHistory(record: WatchRecord) {
        if (!model.signedIn || model.page != Page.WatchHistory) return
        val current = model.watchRecords.firstOrNull { it.fileId == record.fileId } ?: return
        play(CloudFile(current.fileId, current.title, folder = false), useFolderCaptions = false)
    }

    fun resumeFromLauncher(allowed: () -> Boolean) {
        val record = model.launcherResume()
        if (record == null) {
            model.open(Page.WatchHistory)
            return
        }
        play(CloudFile(record.fileId, record.title, folder = false), useFolderCaptions = false, allowed = allowed)
    }

    fun resumeFromWidget(entry: WidgetPlayback, allowed: () -> Boolean) {
        if (allowed()) play(entry.file, useFolderCaptions = false, libraryResume = entry.record, allowed = allowed)
    }

    fun showVideoQueue() = model.readVideoQueue { queue ->
        show(queue.dialog(context) { video ->
            resumeVideoQueue(if (video.id == queue.current && !queue.ended) queue else queue.playing(video, 0))
        }.create())
    }

    fun resumeVideoQueue(queue: VideoQueue) {
        if (!model.signedIn || model.savedVideoQueue?.id != queue.id) return
        val openedAt = android.os.SystemClock.elapsedRealtime()
        model.openVideo(context, queue.currentVideo.file(), resume = queue, retry = retryOpening { resumeVideoQueue(queue) }) { episode, saved ->
            openQueuedEpisode(episode, saved, openedAt)
        }
    }

    private fun openQueuedEpisode(episode: EpisodeMedia, queue: VideoQueue?, openedAt: Long) {
        if (!visible()) return
        queue?.let { saved -> model.playbackQueueSession()?.let { PlaybackQueueHandoffs.offer(saved, it) } }
        context.startActivity(PlaybackIntents.intent(
            context, episode.video.file(), episode.links, episode.captions, episode.folderPath, episode.start, queue?.id,
            openedAt = openedAt, cacheVersion = episode.cacheVersion,
        ).putExtra("accountGeneration", model.accountSession()?.generation))
    }

    fun restartVideo(file: CloudFile, allowed: () -> Boolean) = play(file, allowed = allowed, restart = true)

    private fun play(file: CloudFile, useFolderCaptions: Boolean = true, libraryResume: WatchRecord? = null,
                     allowed: () -> Boolean = { true }, restart: Boolean = false) {
        val openedAt = android.os.SystemClock.elapsedRealtime()
        val retry = retryOpening { if (allowed()) play(file, useFolderCaptions, libraryResume, allowed, restart) }
        if (file.category == FileCategory.Video && model.playbackAccess() != null) {
            model.openVideo(context, file, libraryResume = libraryResume, retry = retry, restart = restart) { episode, queue ->
                if (allowed()) openQueuedEpisode(episode, queue, openedAt)
            }
            return
        }
        val origin = model.location
        val directory = when {
            !useFolderCaptions || origin.page != Page.Files -> null
            origin.search == null -> origin
            origin.search.scope == DriveSearchScope.CurrentFolder -> origin.parent
            else -> null
        }
        val folderPath = generateSequence(directory) { it.parent }
            .takeWhile { it.page == Page.Files && it.search == null }
            .mapNotNull { it.folder }
            .toList().asReversed()
        val captionStem = file.name.substringBeforeLast('.')
        val captions = if (directory != null && file.category == FileCategory.Video) {
            model.entries.filter { candidate ->
                !candidate.folder && subtitleMime(candidate.name) != null &&
                    candidate.name.startsWith("$captionStem.", ignoreCase = true)
            }
        } else emptyList()
        model.playbackLinks(context, file, retry) { response, watchStart ->
            if (!visible() || !allowed()) return@playbackLinks
            if (PlaybackSource.from(response).isNotEmpty()) {
                context.startActivity(PlaybackIntents.intent(
                    context, file, response, captions, folderPath, watchStart, openedAt = openedAt,
                ))
            } else {
                val media = response.optJSONArray("play").objects()
                model.notice = if (media.any { it.optString("reason").contains("quota") }) {
                    context.getString(R.string.ui_play_quota_required)
                } else context.getString(R.string.ui_no_play_link)
            }
        }
    }

    private fun externalPlay(file: CloudFile) = withLinks(file) { response ->
        val best = PlaybackSource.from(response).firstOrNull()
        if (best != null) openExternal(best.uri, mediaMime(file.category == FileCategory.Audio, response))
        else model.notice = context.getString(R.string.ui_no_play_link)
    }

    private fun download(files: List<CloudFile>) {
        val single = files.singleOrNull()
        if (single != null && !single.folder) chooseSave(single) else chooseTree(files)
    }

    private fun mkdir() {
        val parent = model.folder
        input(context.getString(R.string.ui_new_folder), context.getString(R.string.ui_folder_name), "", context.getString(R.string.ui_create_folder)) { name ->
            model.command(context.getString(R.string.ui_creating_folder), "mkdir", "parent" to parent.id, "name" to name, done = context.getString(R.string.ui_folder_created))
        }
    }

    private fun rename(file: CloudFile) {
        val access = model.batchAccess()
        if (access == null) {
            model.notice = context.getString(R.string.batch_account_unavailable)
            return
        }
        input(context.getString(R.string.ui_rename), context.getString(R.string.ui_name), file.name, context.getString(R.string.ui_save)) { name ->
            if (name != file.name) model.renameWithHistory(file, name, access)
        }
    }

    private fun input(title: String, label: String, initial: String, confirm: String, perform: (String) -> Unit) {
        val field = textField(label, initial)
        editDialog(title, listOf(field.layout), confirm, listOf(field),
            valid = { field.value.isNotBlank() && field.value.trim() !in listOf(".", "..") &&
                field.value.none { it == '/' || it == '\\' || it.isISOControl() } },
        ) { perform(field.value.trim()) }
    }

    private fun relocate(files: List<CloudFile>, operation: String, verb: String) {
        FolderRelocationPicker(context, model, this, files, operation, verb).browse()
    }

    fun pickFolder(title: String, verb: String, excluded: Set<String> = emptySet(), confirmLabel: String? = null,
        perform: (Folder) -> Unit) {
        val account = model.transferAccountScope()
        show(CloudFolderPicker(context, title, CloudFolderSelection.Destination(verb, excluded,
            confirmLabel = confirmLabel, confirm = perform),
            readFolder = model::readDriveFolder,
            readCachedFolder = model::readCachedDriveFolder,
            isCurrentAccount = { model.signedIn && account == model.transferAccountScope() },
        ).dialog)
    }

    fun addTask(initial: String = "", destination: Folder? = null): AlertDialog? {
        if (model.busy != null) return null
        val link = textField(context.getString(R.string.ui_magnet_or_url), initial, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val name = textField(context.getString(R.string.ui_optional_name))
        val target = context.label(context.getString(R.string.ui_save_to, destination?.name ?: context.getString(R.string.ui_default_download_folder)), 14f)
        link.edit.id = R.id.incoming_link
        name.edit.id = R.id.incoming_description
        val scope = context.label(context.getString(R.string.resource_whole_download), 14f, secondary = true)
        val preview = context.button(context.getString(R.string.resource_magnet_preview)) {
            linkFromSharedText(link.value)?.takeIf { it.startsWith("magnet:") && isOfflineLink(it) }
                ?.let(resourcePreviews::magnet)
        }
        fun updateMagnetActions() {
            val magnet = linkFromSharedText(link.value)?.let { it.startsWith("magnet:") && isOfflineLink(it) } == true
            scope.showWhen(magnet)
            preview.showWhen(magnet)
        }
        link.edit.doAfterTextChanged { updateMagnetActions() }
        updateMagnetActions()
        return editDialog(context.getString(R.string.ui_new_cloud_download), listOf(link.layout, name.layout, target, scope, preview), context.getString(R.string.ui_start_download), listOf(link),
            valid = { linkFromSharedText(link.value)?.let(::isOfflineLink) == true }) {
            val url = linkFromSharedText(link.value) ?: return@editDialog
            (context as? MainActivity)?.askTransferNotifications()
            model.command(
                context.getString(R.string.ui_creating_cloud_download), "offline", "url" to url, "name" to name.value.trim(),
                "parent" to destination?.id, done = context.getString(R.string.ui_cloud_download_created), refresh = false,
            ) { response ->
                val json = response as? JSONObject
                (json?.optJSONObject("task") ?: json)?.stringOrNull("id")?.let { model.watchTransfer(TaskTab.Cloud, it) }
                model.openCloudTasks()
            }
        }
    }

    fun transferDetails(tab: TaskTab, id: String) {
        val owner = model.transferAccountScope()
        if (tab != TaskTab.Cloud) {
            val initial = model.localTransfers.find { it.tab == tab && it.id == id } ?: return
            result(initial.title, initial.detailText(), updates = model.observe {
                model.localTransfers.find { it.id == id && model.transferAccountScope() == owner }?.detailText().orEmpty()
            })
            return
        }
        val initial = model.records.find { model.page == Page.Tasks && it.optString("id") == id }
        if (owner == null) {
            result(initial?.stringOrNull("name") ?: tab.title, initial?.taskDetailText().orEmpty())
            return
        }
        val body = context.label(initial?.taskDetailText().orEmpty(), 15f).apply {
            setPadding(context.dp(24), context.dp(12), context.dp(24), context.dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(context).apply { addView(body) }
        val box = AlertDialog.Builder(context).setTitle(initial?.stringOrNull("name") ?: tab.title)
            .setView(scroll).setPositiveButton(R.string.ui_done, null)
            .setNeutralButton(R.string.search_next_page, null).create()
        show(box)
        val nextButton = box.getButton(AlertDialog.BUTTON_NEUTRAL)
        nextButton.visibility = View.GONE
        var pageToken: String? = null
        val visited = mutableSetOf<String>()
        var job: Job? = null
        fun renderPage() {
            job?.cancel()
            job = context.lifecycleScope.launch {
                while (model.signedIn && model.transferAccountScope() == owner) {
                    var finished = false
                    try {
                        val task = model.cloudTaskSnapshot(id, owner)
                        if (task == null) { body.text = context.getString(R.string.ui_waiting_for_status); break }
                        var childrenError: String? = null
                        val page = try { model.cloudTaskChildren(id, owner, pageToken) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { childrenError = error.localizedMessage; null }
                        if (model.transferAccountScope() != owner) { box.dismiss(); return@launch }
                        val rows = page?.optJSONArray("statuses").objects()
                        val next = page?.stringOrNull("next_page_token")?.takeUnless(visited::contains)
                        nextButton.visibility = if (next == null) View.GONE else View.VISIBLE
                        nextButton.setOnClickListener {
                            if (next != null && visited.add(next)) { pageToken = next; scroll.scrollTo(0, 0); renderPage() }
                        }
                        box.setTitle(task.stringOrNull("name") ?: tab.title)
                        body.text = buildList {
                            add(task.taskDetailText())
                            childrenError?.let(::add)
                            rows.forEach { child ->
                                val name = child.stringOrNull("file_name") ?: child.stringOrNull("name") ?: child.stringOrNull("file_id")
                                if (name != null) add(listOfNotNull(name, child.taskStatusText().takeIf { child.has("phase") }).joinToString(" · "))
                            }
                        }.joinToString("\n")
                        finished = task.optString("phase") !in setOf("PHASE_TYPE_PENDING", "PHASE_TYPE_RUNNING")
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { body.text = error.localizedMessage; nextButton.visibility = View.GONE }
                    if (finished) break
                    kotlinx.coroutines.delay(5000)
                }
                if (model.transferAccountScope() != owner) box.dismiss()
            }
        }
        box.setOnDismissListener { job?.cancel() }
        renderPage()
    }

    fun taskMenu(task: JSONObject) {
        val id = task.optString("id")
        if (id.isBlank()) return
        choices(task.optString("name").ifBlank { context.getString(R.string.ui_cloud_download_task) }, buildList {
            add(Choice(context.getString(R.string.ui_view_details), Symbol.Info) { transferDetails(TaskTab.Cloud, id) })
            val fileId = task.stringOrNull("file_id")
            if (task.optString("phase") == "PHASE_TYPE_COMPLETE" && fileId != null) {
                add(Choice(context.getString(R.string.ui_open_cloud_result), Symbol.Folder) {
                    model.command(context.getString(R.string.ui_opening_cloud_result), "info", "id" to fileId, refresh = false) { response ->
                        val file = CloudFile.from((response as JSONObject).put("id", fileId))
                        // Preview and playback can start a second cloud operation after this one finishes.
                        context.window.decorView.post {
                            if (!context.isFinishing && !context.isDestroyed && model.page == Page.Tasks) openFile(file)
                        }
                    }
                })
            }
            if (task.optString("phase") in setOf("PHASE_TYPE_ERROR", "PHASE_TYPE_PAUSED")) {
                add(Choice(context.getString(R.string.ui_retry), Symbol.Refresh) { model.command(context.getString(R.string.ui_retrying), "retry_task", "id" to id, done = context.getString(R.string.ui_retry_requested)) })
            }
            add(Choice(context.getString(R.string.ui_delete_task_only), Symbol.Trash) {
                confirm(context.getString(R.string.ui_delete_task), context.getString(R.string.ui_delete_task_confirm), context.getString(R.string.ui_delete)) {
                    model.command(context.getString(R.string.ui_deleting_task), "delete_tasks", "ids" to listOf(id), "delete_files" to false, done = context.getString(R.string.ui_task_deleted))
                }
            })
            add(Choice(context.getString(R.string.ui_delete_task_and_files), Symbol.Trash, dangerous = true) {
                confirm(context.getString(R.string.ui_delete_task_and_files), context.getString(R.string.ui_delete_task_and_files_confirm), context.getString(R.string.ui_delete), true) {
                    model.command(context.getString(R.string.ui_deleting_task), "delete_tasks", "ids" to listOf(id), "delete_files" to true, done = context.getString(R.string.ui_task_and_files_deleted))
                }
            })
        })
    }

    fun emptyTrash() = confirm(context.getString(R.string.ui_empty_trash), context.getString(R.string.ui_empty_trash_confirm), context.getString(R.string.ui_clear), true) {
        model.command(context.getString(R.string.ui_emptying_trash), "empty_trash", done = context.getString(R.string.ui_trash_emptied))
    }

    fun openShare(initial: String = ""): AlertDialog? {
        if (model.busy != null) return null
        val parsed = parseShareInput(initial)
        val share = textField(context.getString(R.string.ui_share_link_or_id), parsed?.link ?: initial)
        val access = textField(context.getString(R.string.ui_optional_access_code), parsed?.accessCode.orEmpty())
        share.edit.id = R.id.incoming_link
        access.edit.id = R.id.incoming_description
        return editDialog(context.getString(R.string.ui_open_share), listOf(share.layout, access.layout), context.getString(R.string.ui_browse_shared_files), listOf(share),
            valid = {
                val input = parseShareInput(share.value)
                share.layout.error = when {
                    input == null && share.value.isNotBlank() -> context.getString(R.string.ui_share_link_invalid)
                    input?.isNested == true && !model.supportsShareBrowsing -> context.getString(R.string.ui_share_folder_needs_core)
                    else -> null
                }
                input != null && share.layout.error == null
            }) {
            val input = parseShareInput(share.value) ?: return@editDialog
            model.openShare(input.link, access.value.trim().ifEmpty { input.accessCode.orEmpty() })
        }
    }

    fun followShare() {
        val route = model.currentFollowShare() ?: return
        val access = model.playbackAccess() ?: return
        confirm(context.getString(R.string.follow_share_title), context.getString(R.string.follow_share_confirm),
            context.getString(R.string.follow_share_action)) {
            if (context.appPrivacy?.state?.value?.locked != true) {
                model.addFollowedShare(route, access)
                (context as? MainActivity)?.askLibraryNotifications()
            }
        }
    }

    fun followedShares(refresh: Boolean = false) {
        val access = model.playbackAccess() ?: return
        fun current() = visible() && access == model.playbackAccess()
        val title = context.getString(R.string.follow_share_list)
        context.lifecycleScope.launch {
            try {
                if (refresh) model.scanFollowedShares(access.owner)
                val followed = model.followedShareRows(access)
                if (!current()) return@launch
                val options = followed.map { item ->
                    val label = followedShareLabel(item)
                    val status = context.getString(when (item.status) {
                        FollowShareStatus.Waiting -> R.string.follow_share_waiting
                        FollowShareStatus.Current -> R.string.follow_share_current
                        FollowShareStatus.Unavailable -> R.string.follow_share_unavailable
                        FollowShareStatus.Incomplete -> R.string.follow_share_incomplete
                    })
                    Choice(label, Symbol.Share, status, opensSubmenu = true) {
                        if (!current()) return@Choice
                        choices(label, listOf(
                            Choice(context.getString(R.string.ui_open_share), Symbol.Folder) {
                                if (current()) model.openFollowedShare(item, access)
                            },
                            Choice(context.getString(R.string.follow_share_remove), Symbol.Trash) {
                                if (current()) model.removeFollowedShare(item.route, access) { followedShares() }
                            },
                        ))
                    }
                }
                if (options.isEmpty()) result(title, context.getString(R.string.follow_share_empty))
                else choices(title, options + Choice(context.getString(R.string.follow_share_refresh), Symbol.Refresh) {
                    if (current()) followedShares(refresh = true)
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current()) result(title, context.getString(R.string.follow_share_incomplete))
            }
        }
    }

    private fun followedShareLabel(item: FollowedShare): String =
        item.route.path.lastOrNull()?.name ?: context.getString(R.string.follow_share_root, item.route.shareId.takeLast(6))

    fun saveShare(files: List<CloudFile>) {
        val share = model.shareBrowser ?: return
        if (files.isEmpty()) return
        pickFolder(context.getString(R.string.ui_save_shared_count_to, files.size), context.getString(R.string.ui_save_shared)) { destination ->
            model.command(
                context.getString(R.string.ui_saving_share), "share_save", "share" to share.id, "token" to share.token,
                "ids" to files.map(CloudFile::id), "parent" to destination.id,
                done = context.getString(R.string.ui_share_saved_to, destination.name), refresh = false,
            ) { model.clearSelection() }
        }
    }

    private fun createShare(files: List<CloudFile>) {
        val targets = files.distinctBy(CloudFile::id)
        if (targets.isEmpty()) return
        val durations = listOf(1L, 7L, 30L, -1L)
        var selected = 1
        val code = AppCompatCheckBox(context).apply { text = context.getString(R.string.ui_share_requires_code) }
        val separate = AppCompatCheckBox(context).apply { text = context.getString(R.string.ui_separate_share_links) }
        val panel = context.dialogForm(if (targets.size > 1) listOf(code, separate) else listOf(code))
        val box = AlertDialog.Builder(context).setTitle(context.getString(R.string.ui_create_share))
            .setSingleChoiceItems(arrayOf(context.getString(R.string.ui_one_day), context.getString(R.string.ui_seven_days), context.getString(R.string.ui_thirty_days), context.getString(R.string.ui_forever)), selected) { _, index -> selected = index }
            .setView(panel)
            .setNegativeButton(context.getString(R.string.ui_cancel), null)
            .setPositiveButton(context.getString(R.string.ui_create)) { _, _ ->
                val separateLinks = separate.isChecked
                val withCode = code.isChecked
                model.command(
                    context.getString(R.string.ui_creating_share), "share_create", "ids" to targets.map(CloudFile::id),
                    "days" to durations[selected], "protected" to withCode, "separate" to separateLinks,
                ) { response ->
                    val value = response as JSONObject
                    if (separateLinks) showSeparateShares(targets, value, withCode)
                    else {
                        val passCode = value.stringOrNull("pass_code")
                        val url = value.stringOrNull("share_url") ?: error(context.getString(R.string.ui_missing_created_share_link))
                        val text = shareText(url, passCode)
                        result(context.getString(R.string.ui_share_created), text, context.getString(R.string.ui_copy_share)) {
                            copy(text, context.getString(R.string.ui_share), sensitive = withCode || passCode != null)
                        }
                    }
                }
            }.create()
        show(box)
    }

    private fun showSeparateShares(targets: List<CloudFile>, response: JSONObject, protected: Boolean) {
        val names = targets.associate { it.id to it.name }
        var sensitive = protected
        val links = response.optJSONArray("shares").objects().mapNotNull { entry ->
            val id = entry.stringOrNull("file_id") ?: return@mapNotNull null
            val name = names[id] ?: return@mapNotNull null
            val share = entry.optJSONObject("share") ?: return@mapNotNull null
            val url = share.stringOrNull("share_url") ?: return@mapNotNull null
            val code = share.stringOrNull("pass_code")
            sensitive = sensitive || code != null
            "$name\n${shareText(url, code)}"
        }
        val partial = links.size != targets.size
        val text = links.joinToString("\n\n")
        val body = if (partial) {
            context.getString(R.string.ui_share_partial_count, links.size, targets.size) +
                if (text.isEmpty()) "" else "\n\n$text"
        } else text
        result(
            if (partial) context.getString(R.string.ui_share_partially_created) else context.getString(R.string.ui_share_created),
            body,
            if (text.isEmpty()) null else if (partial) context.getString(R.string.ui_copy_confirmed_links) else context.getString(R.string.ui_copy_all_links),
        ) { copy(text, context.getString(R.string.ui_share_link), sensitive) }
    }

    fun shareMenu(share: ListedShare) {
        choices(share.title, buildList {
            add(Choice(context.getString(R.string.ui_share_details), Symbol.Info) { result(share.title, share.details()) })
            share.url?.let { url ->
                val text = shareText(url, share.accessCode)
                add(Choice(context.getString(R.string.ui_copy_share), Symbol.Copy) { copy(text, context.getString(R.string.ui_share), sensitive = share.protected) })
                add(Choice(context.getString(R.string.ui_send_share), Symbol.Share) {
                    val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(intent, context.getString(R.string.ui_send_share)))
                })
            }
            share.id?.let { id ->
                add(Choice(context.getString(R.string.ui_revoke_share), Symbol.Trash, dangerous = true) {
                    confirm(context.getString(R.string.ui_revoke_share), context.getString(R.string.ui_revoke_share_confirm), context.getString(R.string.ui_revoke_share), true) {
                        model.command(context.getString(R.string.ui_revoking_share), "share_delete", "ids" to listOf(id), done = context.getString(R.string.ui_share_revoked))
                    }
                })
            }
        })
    }

    private fun shareText(url: String, code: String?) = if (code == null) url else context.getString(R.string.ui_share_text_with_code, url, code)

    fun copy(value: String, label: String, sensitive: Boolean = false) {
        val manager = context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText(label, value)
        if (Build.VERSION.SDK_INT >= 33 && sensitive) {
            clip.description.extras = PersistableBundle().apply { putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        manager.setPrimaryClip(clip)
        model.notice = context.getString(R.string.ui_copied_to_clipboard, label)
    }

    fun openVerification(value: String) {
        val uri = httpsUri(value)
        val host = uri?.host?.lowercase().orEmpty()
        if (uri != null && (host == "mypikpak.com" || host.endsWith(".mypikpak.com"))) openExternal(uri, null)
        else model.notice = context.getString(R.string.ui_verification_link_invalid)
    }

    private fun openExternal(uri: Uri, mime: String?) {
        try {
            val intent = Intent(Intent.ACTION_VIEW)
            if (mime == null) intent.data = uri else intent.setDataAndType(uri, mime)
            context.startActivity(Intent.createChooser(intent, if (mime == null) context.getString(R.string.ui_open_verification_link) else context.getString(R.string.ui_choose_player)))
        } catch (_: android.content.ActivityNotFoundException) {
            model.notice = context.getString(R.string.ui_no_link_handler)
        }
    }

    fun textField(label: String, initial: String = "", type: Int = InputType.TYPE_CLASS_TEXT): DialogField {
        val layout = TextInputLayout(context).apply { hint = label }
        val edit = TextInputEditText(context).apply {
            configureSingleLineInput(type)
            setText(initial)
        }
        layout.addView(edit)
        return DialogField(layout, edit)
    }

    fun editDialog(
        title: String,
        views: List<View>,
        confirm: String,
        fields: List<DialogField>,
        valid: () -> Boolean,
        neutral: Pair<Int, () -> Unit>? = null,
        action: () -> Unit,
    ): AlertDialog {
        val scroll = ScrollView(context).apply { addView(context.dialogForm(views)) }
        val box = AlertDialog.Builder(context).setTitle(title).setView(scroll)
            .setNegativeButton(context.getString(R.string.ui_cancel), null)
            .apply { neutral?.let { (label, run) -> setNeutralButton(label) { _, _ -> run() } } }
            .setPositiveButton(confirm) { _, _ -> action() }.create()
        show(box)
        fun update() { box.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = valid() }
        fields.forEach { it.edit.doAfterTextChanged { update() } }
        update()
        return box
    }

    private fun imagePreview(source: PreviewFile, preferOriginal: Boolean = false) {
        val file = source.file
        val image = ImageView(context).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = context.dp(420)
        }
        val spinner = LoadingIndicator(context)
        val status = context.label(context.getString(R.string.ui_preview_unavailable)).apply {
            gravity = Gravity.CENTER
            showWhen(false)
        }
        val preview = FrameLayout(context).apply {
            minimumHeight = context.dp(80)
            addView(image, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            addView(spinner, FrameLayout.LayoutParams(context.dp(40), context.dp(40), Gravity.CENTER))
            addView(status, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        val builder = AlertDialog.Builder(context).setTitle(file.name)
            .setView(context.dialogForm(listOf(preview)))
            .setNegativeButton(context.getString(R.string.ui_close), null)
        if (source.canRefreshLink && file.category == FileCategory.Video) {
            builder.setPositiveButton(context.getString(R.string.ui_play)) { _, _ -> play(file) }
        }
        val box = builder.create()
        show(box)
        val job = context.lifecycleScope.launch {
            val bitmap = model.previews.preview(source, preferOriginal)
            spinner.showWhen(false)
            status.showWhen(bitmap == null)
            image.setImageBitmap(bitmap)
        }
        box.setOnDismissListener { job.cancel() }
    }

    data class DialogField(val layout: TextInputLayout, val edit: TextInputEditText) {
        val value: String get() = edit.text?.toString().orEmpty()
    }
}
