package com.snaix.pikpak.drive

import android.content.DialogInterface
import android.text.format.DateFormat
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.cloudInstant
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.workspace.CloudModel
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class DuplicateActions(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    fun open() {
        if (model.busy != null) return
        val access = model.batchAccess()
        if (access == null) {
            model.notice = text(R.string.batch_account_unavailable)
            return
        }
        if (!model.canScanDuplicates) {
            actions.result(text(R.string.duplicate_title), text(R.string.duplicate_core_required))
            return
        }
        actions.confirm(text(R.string.duplicate_title), text(R.string.duplicate_scan_description),
            text(R.string.duplicate_scan)) { scan(access) }
    }

    private fun scan(access: BatchAccess) {
        val token = UUID.randomUUID().toString()
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.duplicate_title)
            .setMessage(R.string.duplicate_reading_index).setNegativeButton(R.string.ui_cancel, null).create()
        actions.show(dialog)
        val job = activity.lifecycleScope.launch {
            try {
                val result = model.scanDuplicates(access, token) { step ->
                    dialog.setMessage(text(R.string.duplicate_scanning, step.candidates - step.remaining, step.candidates))
                }
                if (dialog.isShowing && model.batchAccess() == access) {
                    dialog.setOnDismissListener(null)
                    page(access, result.snapshot, review = false, offset = 0, back = emptyList())
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (dialog.isShowing) showFailure(dialog, failure)
            }
        }
        dialog.setOnDismissListener {
            if (job.isActive) {
                job.cancel()
                activity.lifecycleScope.launch { model.stopDuplicateScan(token) }
            }
        }
    }

    private fun page(access: BatchAccess, snapshot: String, review: Boolean, offset: Int, back: List<Int>) {
        load(text(if (review) R.string.duplicate_review else R.string.duplicate_title),
            read = { model.duplicatePage(access, snapshot, offset, review, null) },
        ) { result ->
            val builder = AlertDialog.Builder(activity)
                .setTitle(text(if (review) R.string.duplicate_review_count else R.string.duplicate_group_count, result.total))
                .setNegativeButton(R.string.ui_close, null)
            if (review) {
                if (result.files.isEmpty()) builder.setMessage(R.string.duplicate_no_review)
                else builder.setItems(result.files.map { member ->
                    member.label() + "\n" + text(when (member.reason) {
                        "missing" -> R.string.duplicate_missing
                        "changed" -> R.string.duplicate_hash_changed
                        "hash_conflict" -> R.string.duplicate_hash_conflict
                        else -> R.string.duplicate_name_only
                    })
                }.toTypedArray(), null)
            } else if (result.groups.isEmpty()) {
                builder.setMessage(R.string.duplicate_empty)
            } else {
                builder.setItems(result.groups.map { text(R.string.duplicate_group_row, it.count, readableBytes(it.key.size), it.key.gcid) }
                    .toTypedArray()) { _, i -> members(access, snapshot, result.groups[i], offset, back) }
            }
            builder.setNeutralButton(if (review && back.isEmpty()) R.string.duplicate_exact_groups
                else if (!review && back.isEmpty()) R.string.duplicate_review else R.string.search_previous_page) { _, _ ->
                val previous = back.lastOrNull()
                if (previous == null) page(access, snapshot, !review, 0, emptyList())
                else page(access, snapshot, review, previous, back.dropLast(1))
            }
            result.next?.let { next ->
                builder.setPositiveButton(R.string.search_next_page) { _, _ -> page(access, snapshot, review, next, back + offset) }
            }
            actions.show(builder.create())
        }
    }

    private fun members(access: BatchAccess, snapshot: String, group: DuplicateGroup, offset: Int, back: List<Int>) {
        load(text(R.string.duplicate_keep_title), read = {
            val files = mutableListOf<DuplicateMember>()
            var memberOffset: Int? = 0
            while (memberOffset != null) {
                val next = model.duplicatePage(access, snapshot, memberOffset, false, group.key)
                check(group.count == next.total && (next.next == null || next.next > memberOffset))
                files += next.files
                memberOffset = next.next
            }
            check(files.size == group.count && files.map(DuplicateMember::id).distinct().size == files.size)
            files
        }) { files ->
            choose(access, group, files) { page(access, snapshot, false, offset, back) }
        }
    }

    private fun choose(access: BatchAccess, group: DuplicateGroup, files: List<DuplicateMember>, back: () -> Unit) {
        val remove = mutableSetOf<Int>()
        val labels = files.map { it.label() }.toTypedArray()
        val checked = BooleanArray(files.size)
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.duplicate_keep_title)
            .setMultiChoiceItems(labels, checked) { opened, row, markForRemoval ->
                val choices = opened as AlertDialog
                if (!markForRemoval) remove -= row
                else if (remove.size < files.size - 1) remove += row
                else {
                    checked[row] = false
                    choices.listView.setItemChecked(row, false)
                    model.notice = text(R.string.duplicate_keep_one)
                }
                choices.setTitle(text(R.string.duplicate_keep_selected, files.size - remove.size,
                    remove.size, estimate(group, remove.size)))
                choices.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = remove.isNotEmpty()
            }
            .setNegativeButton(R.string.search_previous_page) { _, _ -> back() }
            .setPositiveButton(R.string.ui_preview) { _, _ -> review(access, group, files, remove, back) }
            .create()
        actions.show(dialog)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false
    }

    private fun review(
        access: BatchAccess, group: DuplicateGroup, files: List<DuplicateMember>, remove: Set<Int>, back: () -> Unit,
    ) {
        if (model.batchAccess() != access || model.busy != null || remove.isEmpty() || remove.size >= files.size) return
        val labels = files.mapIndexed { i, item ->
            text(if (i in remove) R.string.duplicate_remove else R.string.duplicate_keep, item.label())
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(text(R.string.duplicate_confirm_title, estimate(group, remove.size)))
            .setItems((listOf(text(R.string.duplicate_trash_explanation)) + labels).toTypedArray(), null)
            .setNegativeButton(R.string.ui_cancel) { _, _ -> choose(access, group, files, back) }
            .setPositiveButton(R.string.ui_move_to_trash) { _, _ ->
                val expected = files.filterIndexed { i, _ -> i in remove }.map { it.reviewed(group.key) }
                val retained = files.filterIndexed { i, _ -> i !in remove }.map { it.reviewed(group.key) }
                submit(access, group.key, expected, retained)
            }.create()
        actions.show(dialog)
    }

    private fun submit(access: BatchAccess, key: DuplicateKey, expected: List<BatchItem>, retained: List<BatchItem>) {
        if (model.batchAccess() != access || model.busy != null) return
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.ui_moving_to_trash)
            .setNegativeButton(R.string.batch_pause) { _, _ -> model.pauseMutation() }.create()
        actions.show(dialog)
        dialog.setOnCancelListener { model.pauseMutation() }
        model.trashReviewedCopies(access, key, expected, retained) { record ->
            if (!activity.isDestroyed && !activity.isFinishing && model.batchAccess() == access) {
                actions.batch.showRecord(access, record)
            }
        }
        activity.lifecycleScope.launch {
            model.observe { model.busy == null }.first { it }
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    private fun <T> load(title: String, read: suspend () -> T, show: (T) -> Unit) {
        val dialog = AlertDialog.Builder(activity).setTitle(title).setMessage(R.string.duplicate_loading)
            .setNegativeButton(R.string.ui_cancel, null).create()
        actions.show(dialog)
        val job: Job = activity.lifecycleScope.launch {
            try {
                val result = read()
                if (dialog.isShowing) {
                    dialog.setOnDismissListener(null)
                    show(result)
                }
            } catch (cancel: CancellationException) {
                if (dialog.isShowing) dialog.dismiss()
                throw cancel
            } catch (failure: Exception) {
                if (dialog.isShowing) showFailure(dialog, failure)
            }
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    private fun showFailure(dialog: AlertDialog, failure: Exception) {
        dialog.setOnDismissListener(null)
        val message = when ((failure as? CloudError)?.code) {
            "cancelled", "index_unavailable" -> text(R.string.duplicate_snapshot_unavailable)
            else -> failure.message ?: text(R.string.duplicate_snapshot_unavailable)
        }
        actions.result(text(R.string.duplicate_title), message)
    }

    private fun DuplicateMember.label(): String {
        val updated = modified.cloudInstant()?.let {
            DateFormat.getMediumDateFormat(activity).format(Date.from(it)) + " " +
                DateFormat.getTimeFormat(activity).format(Date.from(it))
        }
        return "$path\n${updated ?: text(R.string.duplicate_unknown_date)}"
    }

    private fun estimate(group: DuplicateGroup, selected: Int): String {
        val count = selected.toULong()
        val size = group.key.size
        return if (count == 0uL || size <= ULong.MAX_VALUE / count) readableBytes(size * count)
            else text(R.string.duplicate_unknown_size)
    }

    private fun text(id: Int, vararg args: Any) = activity.getString(id, *args)
}
