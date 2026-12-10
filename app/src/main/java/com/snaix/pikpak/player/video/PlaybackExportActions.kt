package com.snaix.pikpak.player.video

import android.net.Uri
import android.os.Build
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.PlaybackActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.transfer.isOutOfTransferSpace
import com.snaix.pikpak.transfer.notice
import com.snaix.pikpak.ui.dialogForm
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.ui.pendingDialog
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class PlaybackExportActions(private val activity: PlaybackActivity) {
    private var dialog: AlertDialog? = null
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        dialog?.dismiss()
        dialog = null
    }

    fun unavailable() = notice(R.string.playback_export_unavailable)

    fun show(input: Uri, position: Long, duration: Long, current: () -> Boolean) {
        if (Build.VERSION.SDK_INT < 29 || !LocalVideoExports.accepts(input) || !current() || position < 0) {
            unavailable()
            return
        }
        if (job?.isCompleted == false) return
        val exports = LocalVideoExports(activity.applicationContext)
        setDialog(AlertDialog.Builder(activity).setTitle(R.string.playback_export)
            .setItems(arrayOf(text(R.string.playback_export_photo), text(R.string.playback_export_clip))) { _, choice ->
                if (!current()) return@setItems
                if (choice == 0) {
                    chooseOutput(exact(position), exports, current) { folder ->
                        exports.screenshot(input, position, folder, current)
                    }
                } else if (duration > 0) chooseInterval(exports, input, position, duration, current)
                else unavailable()
            }.setNegativeButton(R.string.ui_close, null).create())
    }

    @RequiresApi(29)
    private fun chooseInterval(exports: LocalVideoExports, input: Uri, position: Long, duration: Long, current: () -> Boolean) {
        val initial = minOf(position, (duration - 5_000).coerceAtLeast(0))
        val start = secondsField(initial, R.string.playback_export_start)
        val end = secondsField(minOf(duration, initial + 5_000), R.string.playback_export_end)
        val next = AlertDialog.Builder(activity).setTitle(R.string.playback_export_clip)
            .setView(form(activity.label(text(R.string.playback_export_interval_desc)),
                fieldLabel(R.string.playback_export_start, start), start, fieldLabel(R.string.playback_export_end, end), end))
            .setNegativeButton(R.string.ui_cancel, null).setPositiveButton(R.string.playback_export_check, null).create()
        next.setOnShowListener {
            next.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val from = millis(start)
                val to = millis(end)
                if (from == null || to == null || from < 0 || to <= from || to > duration || to - from > 60_000) {
                    notice(R.string.playback_export_bad_interval)
                } else if (current()) run(current, { exports.plan(input, from, to) }) { plan ->
                    chooseOutput(null, exports, current, plan) { folder ->
                        exports.clip(input, from, to, plan, folder, current)
                    }
                }
            }
        }
        setDialog(next)
    }

    @RequiresApi(29)
    private fun chooseOutput(photoPosition: String?, exports: LocalVideoExports, current: () -> Boolean,
                             plan: LocalClipPlan? = null, save: suspend (ExportFolder) -> Uri) {
        val photo = photoPosition != null
        val folders = listOf(if (photo) ExportFolder.Pictures else ExportFolder.Movies, ExportFolder.Camera)
        var folder = folders.first()
        val format = if (photo) text(R.string.playback_export_photo_desc, photoPosition)
            else text(R.string.playback_export_clip_desc, exact(checkNotNull(plan).startUs / 1_000), exact(plan.endUs / 1_000))
        val space = plan?.budget ?: 10L * 1024 * 1024
        val free = exports.freeBytes()
        val size = android.text.format.Formatter.formatFileSize(activity, space)
        val capacity = if (free == null) text(R.string.playback_export_space_unknown, size)
            else text(R.string.playback_export_space, size, android.text.format.Formatter.formatFileSize(activity, free))
        setDialog(AlertDialog.Builder(activity).setTitle(if (photo) R.string.playback_export_photo else R.string.playback_export_clip)
            .setCustomTitle(activity.dialogForm(listOf(activity.label(format), activity.label(capacity, 14f, secondary = true),
                activity.label(text(R.string.playback_export_folder), 16f))))
            .setSingleChoiceItems(folders.map(ExportFolder::path).toTypedArray(), 0) { _, index -> folder = folders[index] }
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_save) { _, _ ->
                if (current()) run(current, { save(folder) }) { notice(R.string.playback_export_saved) }
            }.create())
    }

    private fun <T> run(current: () -> Boolean, work: suspend () -> T, result: (T) -> Unit) {
        if (job?.isCompleted == false || !current()) return
        val progress = activity.pendingDialog(text(R.string.playback_export), text(R.string.playback_export_working))
            .apply { setOnCancelListener { job?.cancel() } }
        setDialog(progress)
        job = activity.lifecycleScope.launch {
            try {
                val saved = work()
                if (current()) result(saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current()) notice(when {
                    failure.isOutOfTransferSpace() -> R.string.transfer_space_exhausted
                    failure is VideoExportInterval -> R.string.playback_export_bad_interval
                    failure is VideoExportUnsupported || failure is SecurityException || failure is IllegalArgumentException ->
                        R.string.playback_export_unavailable
                    else -> R.string.playback_export_failed
                })
            } finally {
                progress.dismiss()
                if (dialog === progress) dialog = null
                job = null
            }
        }
    }

    private fun setDialog(next: AlertDialog) {
        dialog?.dismiss()
        dialog = next
        next.show()
    }

    private fun form(vararg fields: View) = ScrollView(activity).apply { addView(activity.dialogForm(fields.toList())) }

    private fun secondsField(value: Long, label: Int) = EditText(activity).apply {
        id = View.generateViewId()
        hint = text(label)
        setSingleLine()
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        setText(exact(value))
    }

    private fun fieldLabel(resource: Int, field: View) = activity.label(text(resource)).apply { labelFor = field.id }

    private fun millis(field: EditText): Long? = runCatching {
        field.text.toString().trim().replace(',', '.').toBigDecimal().movePointRight(3).longValueExact()
    }.getOrNull()

    private fun exact(value: Long) = String.format(Locale.US, "%.3f", value / 1_000.0)
    private fun text(resource: Int, vararg values: Any?) = activity.getString(resource, *values)
    private fun notice(resource: Int) { Toast.makeText(activity, resource, Toast.LENGTH_LONG).show() }
}
