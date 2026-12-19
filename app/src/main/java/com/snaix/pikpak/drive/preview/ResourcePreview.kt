package com.snaix.pikpak.drive.preview

import android.net.Uri
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.share.*
import com.snaix.pikpak.transfer.LocalZip
import com.snaix.pikpak.transfer.TransferPickerState
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal sealed interface CloudPreview {
    data class Magnet(val url: String) : CloudPreview
    data class Archive(val file: String, val directory: String, val password: String) : CloudPreview
    data class ArchiveProgress(val task: String) : CloudPreview
}

internal data class ResourceNode(
    val name: String,
    val folder: Boolean,
    val size: Long? = null,
    val children: List<ResourceNode> = emptyList(),
    val path: String? = null,
)

internal class ResourcePreviewActions(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    private fun current(access: PlaybackAccess) = access == model.playbackAccess() &&
        activity.appPrivacy?.state?.value?.locked != true && !activity.isFinishing && !activity.isDestroyed

    fun magnet(url: String) {
        val access = model.playbackAccess() ?: return
        val body = activity.column()
        val dialog = panel(R.string.resource_magnet_preview, body)
        actions.showChildPreview(dialog)
        val job = activity.lifecycleScope.launch {
            load(body)
            try {
                val result = model.readCloudPreview(access, CloudPreview.Magnet(url))
                if (!dialog.isShowing || !current(access)) return@launch
                body.removeAllViews()
                val budget = PreviewBudget()
                val rows = budget.parse(result)
                val incomplete = result.optBoolean("incomplete") || budget.truncated
                if (rows.isEmpty()) body.message(if (incomplete) R.string.resource_incomplete else R.string.resource_empty)
                else {
                    body.message(R.string.resource_whole_download)
                    if (incomplete) body.message(R.string.resource_incomplete)
                    body.nodes(rows)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (dialog.isShowing && current(access)) showError(body, error)
            }
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    fun archive(file: CloudFile) {
        val access = model.playbackAccess() ?: return
        val body = activity.column()
        val dialog = panel(R.string.resource_cloud_archive, body)
        val path = ArrayDeque<String>()
        var password = ""
        var job: Job? = null
        fun loadDirectory() {
            job?.cancel()
            job = activity.lifecycleScope.launch {
                load(body)
                try {
                    val data = model.readCloudPreview(access, CloudPreview.Archive(file.id, path.lastOrNull().orEmpty(), password))
                    if (!dialog.isShowing || !current(access)) return@launch
                    body.removeAllViews()
                    when (data.getString("status")) {
                        "password_required", "wrong_password" -> {
                            password = ""
                            body.message(if (data.getString("status") == "wrong_password")
                                R.string.resource_archive_wrong_password else R.string.resource_archive_password)
                            val field = actions.textField(activity.getString(R.string.resource_archive_password_label),
                                type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
                            field.edit.isSaveEnabled = false
                            field.edit.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                            body.addFullWidth(field.layout)
                            body.addFullWidth(activity.button(activity.getString(R.string.resource_archive_retry)) {
                                password = field.value
                                field.edit.text?.clear()
                                loadDirectory()
                            })
                        }
                        "existing_task" -> {
                            val task = data.getString("task")
                            val status = activity.label()
                            body.addFullWidth(status)
                            val deadline = SystemClock.elapsedRealtime() + 90_000
                            while (dialog.isShowing && current(access)) {
                                val progress = model.readCloudPreview(access, CloudPreview.ArchiveProgress(task))
                                if (!dialog.isShowing || !current(access)) break
                                when {
                                    progress.optBoolean("failed") -> {
                                        status.setText(R.string.resource_archive_task_failed)
                                        break
                                    }
                                    progress.optBoolean("complete") -> {
                                        status.setText(R.string.resource_archive_task_done)
                                        break
                                    }
                                    SystemClock.elapsedRealtime() >= deadline -> {
                                        status.setText(R.string.resource_archive_wait_expired)
                                        break
                                    }
                                    else -> status.text = activity.getString(R.string.resource_archive_progress, progress.getInt("progress"))
                                }
                                delay(1_500)
                            }
                        }
                        "ready" -> {
                            body.message(R.string.resource_cloud_archive_read_only)
                            if (path.isNotEmpty()) {
                                body.addFullWidth(activity.button(activity.getString(R.string.resource_parent)) {
                                    path.removeLast()
                                    loadDirectory()
                                })
                            }
                            if (data.optBoolean("incomplete")) body.message(R.string.resource_incomplete)
                            val entries = data.getJSONArray("entries")
                            if (entries.length() == 0 && !data.optBoolean("incomplete")) body.message(R.string.resource_empty)
                            for (i in 0 until minOf(entries.length(), 500)) {
                                val row = entries.getJSONObject(i)
                                val name = row.getString("name")
                                val route = row.getString("path")
                                if (row.getBoolean("folder")) {
                                    body.addFullWidth(activity.button(name) {
                                        path.addLast(route)
                                        loadDirectory()
                                    })
                                } else body.message(name)
                            }
                        }
                        else -> error("Unrecognized archive status")
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (dialog.isShowing && current(access)) showError(body, error)
                }
            }
        }
        actions.show(dialog)
        dialog.setOnDismissListener {
            password = ""
            job?.cancel()
        }
        loadDirectory()
    }

    // Retain the source draft until this dialog is actually closed. If the host is paused,
    // the resumed owner revalidates the source and binds the saved indexes to its own views.
    suspend fun selectMembers(
        uri: Uri, name: String?, archive: Boolean, access: PlaybackAccess, state: MemberSelection,
    ): TransferPickerState.Zip? {
        if (!current(access)) return null
        val answer = CompletableDeferred<Boolean>()
        val picker = MemberPicker(activity, archive, name, state) { answer.complete(true) }
        val dialog = picker.dialog
        dialog.setOnDismissListener { answer.complete(false) }
        actions.show(dialog)
        if (!dialog.isShowing) return null
        var staged: LocalZip? = null
        try {
            return coroutineScope {
                val load = launch {
                    try {
                        val (identity, tree, slots) = withContext(Dispatchers.IO) {
                            val checkpoint = resourceCheckpoint()
                            val input = activity.contentResolver.openInputStream(uri) ?: error("Unavailable document")
                            val digest = MessageDigest.getInstance("SHA-256")
                            val members = DigestInputStream(input, digest).use { stream ->
                                if (archive) LocalZip.read(stream, activity.cacheDir, checkpoint)
                                    .also { staged = it }.members
                                else readTorrent(stream, checkpoint)
                            }
                            Triple(digest.digest(), resourceTree(members), members.indices.associateBy { members[it].path })
                        }
                        if (dialog.isShowing && current(access)) picker.display(identity, tree, slots)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        if (dialog.isShowing && current(access)) picker.message(when {
                            error is SecurityException -> R.string.picker_grant_lost
                            archive -> R.string.resource_zip_unsupported
                            error is UnsupportedTorrent -> R.string.resource_torrent_version
                            else -> R.string.resource_invalid_torrent
                        })
                    }
                }
                try {
                    if (!answer.await() || !current(access)) return@coroutineScope null
                    val zip = checkNotNull(staged)
                    val paths = state.checked.mapTo(linkedSetOf()) { zip.members[it].path }
                    val folder = name?.substringBeforeLast('.')?.take(100)?.takeIf(::resourceComponent)
                        ?.let { activity.getString(R.string.resource_zip_output_name, it) }
                        ?: activity.getString(R.string.resource_zip_output_default)
                    zip.selection(uri, paths, folder).also { staged = null }
                } finally {
                    load.cancel()
                    dialog.dismiss()
                }
            }
        } finally {
            // coroutineScope joins the reader before deleting a partly delivered archive.
            staged?.close()
        }
    }

    // The picker owns the staged archive until the user accepts the destination. Cancelling
    // this coroutine on pause dismisses only the dialog, so a recreated host can ask again.
    suspend fun confirmExtraction(selected: Set<String>, name: String, uri: Uri, access: PlaybackAccess): DocumentFile? {
        val (target, label) = withContext(Dispatchers.IO) {
            val folder = checkNotNull(DocumentFile.fromTreeUri(activity.applicationContext, uri))
            if (!folder.canWrite()) throw SecurityException()
            folder to folder.name.orEmpty()
        }
        if (!current(access)) return null
        val accepted = suspendCancellableCoroutine { result ->
            val dialog = AlertDialog.Builder(activity).setTitle(R.string.resource_zip_extract)
                .setMessage(activity.resources.getQuantityString(R.plurals.resource_zip_target, selected.size, name, label, selected.size))
                .setNegativeButton(R.string.ui_cancel, null)
                .setPositiveButton(R.string.resource_zip_action) { _, _ ->
                    if (result.isActive) result.resume(true)
                }.create()
            dialog.setOnDismissListener { if (result.isActive) result.resume(false) }
            result.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
            actions.show(dialog)
        }
        return target.takeIf { accepted && current(access) }
    }

    private fun panel(title: Int, body: LinearLayout) = AlertDialog.Builder(activity).setTitle(title)
        .setView(ScrollView(activity).apply { addView(activity.dialogForm(listOf(body))) })
        .setNegativeButton(R.string.ui_close, null).create()

    private fun load(body: LinearLayout) {
        body.removeAllViews()
        body.message(R.string.resource_reading)
    }

    private fun showError(body: LinearLayout, error: Exception) {
        body.removeAllViews()
        body.message(when ((error as? CloudError)?.code) {
            "unsupported" -> R.string.resource_requires_core
            "timeout" -> R.string.resource_archive_wait_expired
            else -> R.string.resource_failed
        })
    }
}

private class PreviewBudget {
    private var count = 0
    var truncated = false
        private set

    fun parse(item: JSONObject, depth: Int = 0): List<ResourceNode> {
        val entries = item.getJSONArray("entries")
        val rows = mutableListOf<ResourceNode>()
        for (index in 0 until entries.length()) {
            if (depth >= 24 || count >= 500) {
                truncated = true
                break
            }
            val entry = entries.getJSONObject(index)
            count++
            val folder = entry.getBoolean("folder")
            rows += ResourceNode(entry.getString("name"), folder,
                entry.optString("size").toLongOrNull()?.takeIf { it >= 0 },
                if (folder) parse(entry, depth + 1) else emptyList())
        }
        return rows
    }
}

internal fun LinearLayout.message(label: Int) = message(context.getString(label))

internal fun LinearLayout.message(value: String) {
    addFullWidth(context.label(value, 14f).apply { setPadding(0, context.dp(5), 0, context.dp(5)) })
}

private fun LinearLayout.nodes(rows: List<ResourceNode>) {
    for (row in rows) {
        val label = row.size?.let { "${row.name}  ·  ${android.text.format.Formatter.formatFileSize(context, it)}" } ?: row.name
        val column = this
        if (row.folder) {
            val children = context.column().apply {
                setPaddingRelative(context.dp(14), 0, 0, 0)
                visibility = View.GONE
            }
            var populated = false
            addFullWidth(context.button(label) {
                if (!populated) {
                    children.nodes(row.children)
                    populated = true
                }
                children.showWhen(children.visibility != View.VISIBLE)
            }.apply { isEnabled = row.children.isNotEmpty() })
            column.addFullWidth(children)
        } else column.message(label)
    }
}
