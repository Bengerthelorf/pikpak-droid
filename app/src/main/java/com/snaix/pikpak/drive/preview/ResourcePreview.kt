package com.snaix.pikpak.drive.preview

import android.net.Uri
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatCheckBox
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
import com.snaix.pikpak.transfer.ZipOutputError
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

    fun torrent(uri: Uri, access: PlaybackAccess) {
        if (!current(access)) return
        val body = activity.column()
        val dialog = panel(R.string.resource_torrent_preview, body)
        actions.show(dialog)
        val job = activity.lifecycleScope.launch {
            load(body)
            try {
                val members = withContext(Dispatchers.IO) {
                    val accessCheck = resourceCheckpoint()
                    val input = activity.contentResolver.openInputStream(uri) ?: error("Unavailable user document")
                    input.use { readTorrent(it, accessCheck) }
                }
                if (!dialog.isShowing || !current(access)) return@launch
                body.removeAllViews()
                body.message(R.string.resource_torrent_local_only)
                val summary = activity.label()
                body.addFullWidth(summary)
                val selected = linkedSetOf<String>()
                fun count() {
                    summary.text = activity.getString(R.string.resource_selection_count, selected.size, members.size)
                }
                count()
                body.nodes(resourceTree(members), selected) { path, checked ->
                    if (checked) selected.add(path) else selected.remove(path)
                    count()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (dialog.isShowing && current(access)) {
                    body.removeAllViews()
                    body.message(if (error is UnsupportedTorrent) R.string.resource_torrent_version else R.string.resource_invalid_torrent)
                }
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

    fun localZip(uri: Uri, name: String?, access: PlaybackAccess, choose: (LocalZip, Set<String>, String) -> Unit) {
        if (!current(access)) return
        val body = activity.column()
        val dialog = panel(R.string.resource_local_zip, body)
        actions.show(dialog)
        val source = AtomicReference<LocalZip?>()
        val folderName = name?.substringBeforeLast('.')?.take(100)?.takeIf(::resourceComponent)
            ?.let { activity.getString(R.string.resource_zip_output_name, it) }
            ?: activity.getString(R.string.resource_zip_output_default)
        val job = activity.lifecycleScope.launch {
            load(body)
            try {
                val archive = withContext(Dispatchers.IO) {
                    val checkpoint = resourceCheckpoint()
                    val input = activity.contentResolver.openInputStream(uri) ?: error("Unavailable user document")
                    input.use { LocalZip.read(it, activity.cacheDir, checkpoint).also(source::set) }
                }
                if (!dialog.isShowing || !current(access)) return@launch
                body.removeAllViews()
                if (archive.members.isEmpty()) body.message(R.string.resource_empty)
                else {
                    val selected = linkedSetOf<String>()
                    val export = activity.button(activity.getString(R.string.resource_zip_choose_destination)) {
                        if (current(access) && selected.isNotEmpty() && source.compareAndSet(archive, null)) {
                            dialog.dismiss()
                            choose(archive, selected.toSet(), folderName)
                        }
                    }.apply { isEnabled = false }
                    body.addFullWidth(export)
                    body.nodes(resourceTree(archive.members), selected) { path, checked ->
                        if (checked) selected.add(path) else selected.remove(path)
                        export.isEnabled = selected.isNotEmpty()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (dialog.isShowing && current(access)) {
                    body.removeAllViews()
                    body.message(R.string.resource_zip_unsupported)
                }
            }
        }
        job.invokeOnCompletion { if (it != null) source.getAndSet(null)?.close() }
        dialog.setOnDismissListener {
            job.cancel()
            source.getAndSet(null)?.close()
        }
    }

    fun extractZip(zip: LocalZip, selected: Set<String>, name: String, uri: Uri, access: PlaybackAccess) {
        val target = runCatching { DocumentFile.fromTreeUri(activity, uri) }.getOrNull()
        if (!current(access) || target == null) {
            zip.close()
            return
        }
        var started = false
        val confirmation = AlertDialog.Builder(activity).setTitle(R.string.resource_local_zip)
            .setMessage(activity.getString(R.string.resource_zip_target, name, target.name.orEmpty(), selected.size))
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.resource_zip_extract) { _, _ ->
                if (current(access)) {
                    started = true
                    performZipExport(zip, selected, name, target, access)
                }
            }.create()
        confirmation.setOnDismissListener { if (!started) zip.close() }
        actions.show(confirmation)
    }

    private fun performZipExport(zip: LocalZip, selected: Set<String>, name: String,
        target: DocumentFile, access: PlaybackAccess) {
        val body = activity.column()
        val status = activity.label(activity.getString(R.string.resource_archive_progress, 0))
        body.addFullWidth(status)
        val progress = panel(R.string.resource_local_zip, body)
        actions.show(progress)
        val job = activity.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val checkpoint = resourceCheckpoint()
                    zip.extract(selected, target, name, activity.contentResolver, {
                        checkpoint()
                        if (!current(access)) throw CancellationException()
                    }) { percent ->
                        activity.runOnUiThread {
                            if (progress.isShowing) status.text = activity.getString(R.string.resource_archive_progress, percent)
                        }
                    }
                }
                if (progress.isShowing && current(access)) status.setText(R.string.resource_zip_done)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val partial = (error as? ZipOutputError)?.partialOutput == true
                if (progress.isShowing && current(access)) {
                    status.setText(if (partial) R.string.resource_zip_partial else R.string.resource_zip_failed)
                } else if (partial && current(access)) {
                    model.notice = activity.getString(R.string.resource_zip_partial)
                }
            } finally {
                zip.close()
            }
        }
        progress.setOnDismissListener { job.cancel() }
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

internal fun LinearLayout.nodes(
    rows: List<ResourceNode>, selected: Set<String>? = null, onChecked: (String, Boolean) -> Unit = { _, _ -> },
) {
    for (row in rows) {
        val label = row.size?.let { "${row.name}  ·  ${android.text.format.Formatter.formatFileSize(context, it)}" } ?: row.name
        val column = this
        val path = row.path
        if (row.folder) {
            val children = context.column().apply {
                setPaddingRelative(context.dp(14), 0, 0, 0)
                visibility = View.GONE
            }
            var populated = false
            addFullWidth(context.button(label) {
                if (!populated) {
                    children.nodes(row.children, selected, onChecked)
                    populated = true
                }
                children.showWhen(children.visibility != View.VISIBLE)
            }.apply { isEnabled = row.children.isNotEmpty() })
            column.addFullWidth(children)
        } else if (path != null && selected != null) {
            addFullWidth(AppCompatCheckBox(context).apply {
                text = label
                isChecked = path in selected
                minHeight = context.controlTouchSize
                setOnCheckedChangeListener { _, checked -> onChecked(path, checked) }
            })
        } else column.message(label)
    }
}
