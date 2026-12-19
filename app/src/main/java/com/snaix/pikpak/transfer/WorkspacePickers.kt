package com.snaix.pikpak.transfer

import android.net.Uri
import android.os.Bundle
import android.widget.ProgressBar
import androidx.documentfile.provider.DocumentFile
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.cloud.safeFileName
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.drive.preview.MemberSelection
import com.snaix.pikpak.ui.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Keep disk work across configuration changes. The store never owns an Activity or open document. */
internal class PickerStore : ViewModel() {
    enum class Step { Launch, Deliver, Failed }
    data class Work(val draft: TransferPickerState, val step: Step)

    // Serialize writes and deletion even when an Activity finishes during an in-flight write.
    private val io = Dispatchers.IO.limitedParallelism(1)
    private var preparing = false
    var members = MemberSelection()
        private set
    var current: TransferPickerState? = null
        private set
    val work = MutableStateFlow<Work?>(null)
    val extraction = MutableStateFlow<ZipExtraction?>(null)

    fun extract(app: DroidApplication, stamp: AccountSession, archive: LocalZip,
                selection: TransferPickerState.Zip, target: DocumentFile) {
        val task = ZipExtraction(stamp)
        extraction.value = task
        viewModelScope.launch {
            task.run(app, archive, selection, target)
            if (task.status.value == ZipExtraction.Status.Partial && task !== extraction.value &&
                stamp == app.accounts.current.value) {
                app.cloudModel.notice = app.getString(R.string.resource_zip_partial)
            }
        }
    }

    fun dismiss(task: ZipExtraction) {
        if (extraction.value !== task) return
        task.cancel()
        extraction.value = null
    }

    fun restore(directory: File, state: Bundle?) {
        if (current != null || state == null) return
        val draft = TransferPickerState.restore(directory, state) ?: return
        current = draft
        members = MemberSelection(state.getBundle(MEMBERS))
        preparing = state.getBoolean(PREPARING)
        viewModelScope.launch {
            val returned = withContext(io) { draft.returned }
            if (current !== draft) return@launch
            if (returned) work.value = Work(draft, Step.Deliver)
            else if (preparing) work.value = Work(draft, Step.Launch)
        }
    }

    fun save(state: Bundle) {
        current?.let {
            it.saveInstanceState(state)
            state.putBundle(MEMBERS, members.save())
        }
        if (preparing) state.putBoolean(PREPARING, true)
    }

    fun prepare(
        directory: File, stamp: AccountSession, kind: PickerKind, target: Folder?,
        files: List<CloudFile>, access: TransferKey?, zip: TransferPickerState.Zip?,
    ) {
        check(current == null)
        val draft = TransferPickerState.create(directory)
        current = draft
        preparing = true
        write(draft, Step.Launch) {
            try {
                TransferPickerState.prune(directory)
                draft.save(stamp, kind, target, files, access, zip)
            } catch (error: Exception) {
                zip?.let { LocalZip.discard(directory, it.staged) }
                throw error
            }
        }
    }

    fun launched() {
        preparing = false
        work.value = null
    }

    fun receive(draft: TransferPickerState, kind: PickerKind, uris: List<Uri>) {
        write(draft, Step.Deliver) { draft.receive(kind, uris) }
    }

    private fun write(draft: TransferPickerState, next: Step, action: () -> Unit) {
        viewModelScope.launch {
            val success = withContext(io) { runCatching(action).isSuccess }
            if (current === draft) work.value = Work(draft, if (success) next else Step.Failed)
        }
    }

    fun clear(keepArchive: Boolean = false) {
        val draft = current ?: return
        current = null
        members = MemberSelection()
        preparing = false
        work.value = null
        // viewModelScope may already be cancelled when the system calls onCleared.
        io.asExecutor().execute { draft.clear(keepArchive) }
    }

    override fun onCleared() = clear()

    private companion object {
        const val PREPARING = "transfer_picker_preparing"
        const val MEMBERS = "transfer_picker_members"
    }
}

/** Keep the order of registrations stable so Android can route results after process death. */
internal class WorkspacePickers(private val host: MainActivity) {
    private val store by host.viewModels<PickerStore>()
    private val model get() = host.model
    private val torrent = host.registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        receive(PickerKind.Torrent, listOfNotNull(it))
    }
    private val archive = host.registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        receive(PickerKind.Archive, listOfNotNull(it))
    }
    private val extract = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        receive(PickerKind.Extract, listOfNotNull(it))
    }
    private val upload = host.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        receive(PickerKind.Upload, it)
    }
    private val uploadTree = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        receive(PickerKind.UploadTree, listOfNotNull(it))
    }
    private val save = host.registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        receive(PickerKind.Save, listOfNotNull(it))
    }
    private val saveTree = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        receive(PickerKind.SaveTree, listOfNotNull(it))
    }
    private val restoreAccess = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        receive(PickerKind.RestoreAccess, listOfNotNull(it))
    }

    fun restore(state: Bundle?) {
        store.restore(host.cacheDir, state)
        if (state?.getBoolean("extracting") == true && store.extraction.value == null) {
            // A killed process cannot know which provider writes finished after onSaveInstanceState.
            model.notice = host.getString(R.string.resource_zip_interrupted)
        }
    }

    fun save(state: Bundle) {
        store.save(state)
        state.putBoolean("extracting", store.extraction.value?.status?.value is ZipExtraction.Status.Writing)
    }

    fun accountChanged() {
        store.extraction.value?.let(store::dismiss)
        if (store.current != null) {
            store.clear()
            model.notice = host.getString(R.string.model_account_changed)
        }
    }

    private fun visible() = !host.isFinishing && !host.isDestroyed && !host.appLocked &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun receive(kind: PickerKind, uris: List<Uri>) {
        val request = store.current
        when {
            uris.isEmpty() -> store.clear()
            request == null -> model.notice = host.getString(R.string.picker_reselect)
            else -> store.receive(request, kind, uris)
        }
    }

    fun bind(actions: CloudActions) {
        actions.chooseUpload = { launch(PickerKind.Upload, target = it) }
        actions.chooseUploadTree = { launch(PickerKind.UploadTree, target = it) }
        actions.chooseSave = { launch(PickerKind.Save, files = listOf(it)) }
        actions.chooseTree = { launch(PickerKind.SaveTree, files = it) }
        actions.chooseTransferAccess = { launch(PickerKind.RestoreAccess, access = it) }
        actions.chooseTorrent = { launch(PickerKind.Torrent) }
        actions.chooseLocalZip = { launch(PickerKind.Archive) }
        host.lifecycleScope.launch {
            host.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    combine(store.extraction, host.privacy.state) { task, privacy -> task.takeUnless { privacy.locked } }
                        .distinctUntilChanged().collectLatest { task ->
                            if (task != null && visible() && model.isCurrentAccount(task.owner)) showExtraction(task, actions)
                        }
                }
                combine(store.work, host.privacy.state, model.observe { !model.starting && model.busy == null }) {
                    work, privacy, ready -> work.takeIf { !privacy.locked && ready }
                }.collectLatest { work ->
                    if (work == null || !visible() || store.current !== work.draft) return@collectLatest
                    when (work.step) {
                        PickerStore.Step.Launch -> openPicker(work.draft, actions)
                        PickerStore.Step.Deliver -> deliver(work.draft, actions)
                        PickerStore.Step.Failed -> fail(work.draft, R.string.ui_picker_failed)
                    }
                }
            }
        }
    }

    private fun launch(
        kind: PickerKind, target: Folder? = null, files: List<CloudFile> = emptyList(),
        access: TransferKey? = null, zip: TransferPickerState.Zip? = null,
    ) {
        val stamp = model.accountSession()
        if (stamp == null || !visible() || store.current != null) {
            zip?.let { LocalZip.discard(host.cacheDir, it.staged) }
            return
        }
        store.prepare(host.cacheDir, stamp, kind, target, files, access, zip)
    }

    private fun fail(draft: TransferPickerState, message: Int) {
        if (store.current !== draft) return
        store.clear()
        model.notice = host.getString(message)
    }

    private suspend fun openPicker(draft: TransferPickerState, actions: CloudActions) {
        val stamp = model.accountSession() ?: return fail(draft, R.string.model_transfer_not_started)
        try {
            val input = withContext(Dispatchers.IO) { draft.launchFor(stamp) }
            fun current() = visible() && store.current === draft && model.isCurrentAccount(stamp)
            if (!current()) return
            // ACTION_CREATE_DOCUMENT may create an empty file immediately. Ask beforehand so
            // cancelling a single download never needs to delete a provider-owned document.
            if (input.file != null) {
                val files = listOf(input.file)
                val plan = model.previewDownloadSpace(files, uri = null, tree = false)
                if (!current()) return
                val proceed = confirmDownload(files, plan, actions, choosingFile = true)
                if (!current()) return
                if (!proceed) return store.clear()
            }
            store.launched()
            when (input.kind) {
                PickerKind.Upload -> upload.launch(arrayOf("*/*"))
                PickerKind.UploadTree -> uploadTree.launch(null)
                PickerKind.Save -> save.launch(safeFileName(checkNotNull(input.file).name))
                PickerKind.SaveTree -> saveTree.launch(null)
                PickerKind.RestoreAccess -> restoreAccess.launch(null)
                PickerKind.Torrent -> torrent.launch(arrayOf("application/x-bittorrent", "application/octet-stream"))
                PickerKind.Archive -> archive.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                PickerKind.Extract -> extract.launch(null)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: TransferOwnerChanged) {
            fail(draft, R.string.model_account_changed)
        } catch (_: Exception) {
            fail(draft, R.string.ui_picker_failed)
        }
    }

    private suspend fun deliver(draft: TransferPickerState, actions: CloudActions) {
        val access = model.playbackAccess()
        val stamp = access?.stamp
        fun current() = visible() && store.current === draft && access == model.playbackAccess() &&
            !model.starting && model.busy == null
        if (access == null || stamp == null) return fail(draft, R.string.model_transfer_not_started)
        try {
            val selection = withContext(Dispatchers.IO) { draft.read(stamp) }
            val granted = withContext(Dispatchers.IO) { selection.granted(host) }
            if (!current()) return
            if (!granted) return fail(draft, R.string.picker_grant_lost)
            val uri = selection.uris.first()
            when (selection.kind) {
                PickerKind.Upload, PickerKind.UploadTree -> {
                    val target = checkNotNull(selection.target)
                    if (selection.kind == PickerKind.Upload) model.upload(selection.uris, target)
                    else model.uploadTree(uri, target)
                    host.askTransferNotifications()
                }
                PickerKind.Save, PickerKind.SaveTree -> {
                    val tree = selection.kind == PickerKind.SaveTree
                    val plan = model.previewDownloadSpace(selection.files, uri, tree)
                    if (!current()) return
                    // Recheck the chosen volume. A single file was already confirmed before Save.
                    val proceed = if (tree || plan.insufficient) confirmDownload(selection.files, plan, actions) else true
                    if (proceed && current()) {
                        model.exportPicked(selection.files, uri, tree, access.owner)
                        host.askTransferNotifications()
                    }
                }
                PickerKind.RestoreAccess -> {
                    val session = checkNotNull(model.transferSession())
                    model.restoreTransferAccess(checkNotNull(selection.access), uri, session)
                }
                PickerKind.Torrent, PickerKind.Archive -> {
                    val name = withContext(Dispatchers.IO) { host.queryName(uri) }
                    if (!current()) return
                    val selected = actions.resourcePreviews.selectMembers(uri, name,
                        archive = selection.kind == PickerKind.Archive, access, store.members)
                    if (selected != null) {
                        if (!current()) return LocalZip.discard(host.cacheDir, selected.staged)
                        store.clear()
                        launch(PickerKind.Extract, zip = selected)
                        return
                    }
                }
                PickerKind.Extract -> {
                    val zip = checkNotNull(selection.zip)
                    val archive = withContext(Dispatchers.IO) {
                        LocalZip.reopen(host.cacheDir, zip) { ensureActive() }
                    }
                    if (!current()) return
                    val target = actions.resourcePreviews.confirmExtraction(zip.paths, zip.name, uri, access)
                    if (!current()) return
                    store.clear(keepArchive = target != null)
                    if (target != null) store.extract(host.application as DroidApplication, stamp, archive, zip, target)
                    return
                }
            }
            if (store.current === draft) store.clear()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: TransferOwnerChanged) {
            fail(draft, R.string.model_account_changed)
        } catch (_: SecurityException) {
            fail(draft, R.string.picker_grant_lost)
        } catch (_: Exception) {
            fail(draft, R.string.picker_reselect)
        }
    }

    private suspend fun showExtraction(task: ZipExtraction, actions: CloudActions) = coroutineScope {
        val message = host.label()
        val bar = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val dismissed = CompletableDeferred<Unit>()
        val dialog = AlertDialog.Builder(host).setTitle(R.string.resource_zip_extract)
            .setView(host.dialogForm(listOf(message, bar)))
            .setNegativeButton(R.string.ui_cancel, null).create()
        dialog.setOnDismissListener { dismissed.complete(Unit) }
        actions.show(dialog)
        if (!dialog.isShowing) return@coroutineScope
        val render = launch {
            task.status.collect { status ->
                val writing = status as? ZipExtraction.Status.Writing
                bar.showWhen(writing != null)
                if (writing != null) {
                    bar.progress = writing.percent
                    message.text = host.getString(R.string.resource_archive_progress, writing.percent)
                } else {
                    message.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
                    message.setText(when (status) {
                        ZipExtraction.Status.Complete -> R.string.resource_zip_done
                        ZipExtraction.Status.Partial -> R.string.resource_zip_partial
                        ZipExtraction.Status.Stopped -> R.string.resource_zip_stopped
                        else -> R.string.resource_zip_failed
                    })
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText(R.string.ui_close)
                }
            }
        }
        try {
            dismissed.await()
            if (visible()) store.dismiss(task)
        } finally {
            // Leaving RESUMED only detaches this window. The new host displays the same job.
            render.cancel()
            dialog.setOnDismissListener(null)
            dialog.dismiss()
        }
    }

    private suspend fun confirmDownload(
        files: List<CloudFile>, plan: DownloadSpace, actions: CloudActions, choosingFile: Boolean = false,
    ): Boolean = suspendCancellableCoroutine { result ->
        fun line(label: Int, value: Long?) = host.getString(label) + " · " +
            (value?.let(::readableBytes)?.replace(' ', '\u00a0') ?: host.getString(R.string.transfer_space_unknown))
        val summary = buildList {
            if (choosingFile) add(files.single().name + "\n")
            if (plan.targetBytes != null || files.none(CloudFile::folder)) {
                add(line(R.string.transfer_target_needed, plan.targetBytes))
            }
            when {
                choosingFile -> {
                    if (plan.sharedPeak != null) add(line(R.string.transfer_local_estimate, plan.sharedPeak))
                    add(line(R.string.transfer_stage_free, plan.staging?.free))
                }
                plan.sharedVolume -> {
                    if (plan.sharedPeak != null) add(line(R.string.transfer_shared_peak, plan.sharedPeak))
                    add(line(R.string.transfer_target_shared, minOf(requireNotNull(plan.target).free, requireNotNull(plan.staging).free)))
                }
                else -> {
                    add(line(R.string.transfer_target_free, plan.target?.free))
                    if (plan.stagingPeak != null) add(line(R.string.transfer_stage_peak, plan.stagingPeak))
                    add(line(R.string.transfer_stage_free, plan.staging?.free))
                }
            }
            if (files.any(CloudFile::folder)) add(host.getString(R.string.transfer_folder_estimate))
            if (plan.insufficient) add(host.getString(R.string.transfer_space_required))
        }.joinToString("\n")
        val builder = AlertDialog.Builder(host).setTitle(R.string.ui_download_to_device)
            .setMessage(summary).setNegativeButton(if (plan.insufficient) R.string.ui_close else R.string.ui_cancel, null)
        if (!plan.insufficient) {
            val action = if (choosingFile) R.string.transfer_choose_location else R.string.ui_download
            builder.setPositiveButton(action) { _, _ ->
                if (result.isActive) result.resume(true)
            }
        }
        val dialog = builder.create()
        dialog.setOnDismissListener { if (result.isActive) result.resume(false) }
        result.invokeOnCancellation { host.runOnUiThread { dialog.dismiss() } }
        actions.show(dialog)
    }
}
