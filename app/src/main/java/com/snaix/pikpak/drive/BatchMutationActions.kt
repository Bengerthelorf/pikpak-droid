package com.snaix.pikpak.drive

import android.text.InputType
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.workspace.CloudModel
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class BatchMutationActions(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    fun rename(files: List<CloudFile>) {
        val access = model.batchAccess() ?: return unavailable()
        actions.choices(text(R.string.batch_rename), listOf(
            rule(files, access, RenameRule.Replace, R.string.batch_replace, R.string.batch_find, R.string.batch_replacement),
            rule(files, access, RenameRule.Regex, R.string.batch_regex, R.string.batch_pattern, R.string.batch_replacement),
            rule(files, access, RenameRule.Affix, R.string.batch_affix, R.string.batch_prefix, R.string.batch_suffix),
            rule(files, access, RenameRule.Number, R.string.batch_number, R.string.batch_prefix, R.string.batch_start_number),
        ))
    }

    private fun rule(
        files: List<CloudFile>, access: BatchAccess, rule: RenameRule, title: Int, first: Int, second: Int,
    ) = Choice(text(title), Symbol.Rename, opensSubmenu = true) {
        val field = actions.textField(text(first))
        val number = rule == RenameRule.Number
        val other = actions.textField(text(second), if (number) "1" else "",
            if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT)
        val extension = AppCompatCheckBox(activity).apply { text = this@BatchMutationActions.text(R.string.batch_keep_extension); isChecked = true }
        actions.editDialog(text(title), listOf(field.layout, other.layout, extension), text(R.string.ui_preview), listOf(field, other),
            valid = {
                when (rule) {
                    RenameRule.Replace, RenameRule.Regex -> field.value.isNotEmpty()
                    RenameRule.Number -> other.value.toLongOrNull()?.let { it >= 0 } == true
                    RenameRule.Affix -> field.value.isNotEmpty() || other.value.isNotEmpty()
                }
            }) {
            if (model.batchAccess() != access) unavailable()
            else model.previewBatchRename(files, RenameOptions(rule, field.value, other.value, extension.isChecked), ::preview)
        }
    }

    private fun preview(result: BatchRenamePreview) {
        if (model.batchAccess() != result.access || activity.isFinishing || activity.isDestroyed) return
        val labels = result.rows.map { row ->
            val heading = activity.getString(R.string.batch_row, row.source.position.name, row.name)
            val detail = row.problem?.let {
                text(when (it) {
                    RenameProblem.Invalid -> R.string.batch_invalid_name
                    RenameProblem.Occupied -> R.string.batch_problem_occupied
                    RenameProblem.Duplicate -> R.string.batch_duplicate
                    RenameProblem.Changed -> R.string.batch_problem_changed
                })
            } ?: text(if (row.changed) R.string.batch_ready else R.string.batch_unchanged)
            "$heading\n$detail"
        }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.batch_preview)
            .setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels), null)
            .setNegativeButton(R.string.ui_close, null)
        if (result.record != null) dialog.setPositiveButton(R.string.ui_rename) { _, _ -> model.applyRename(result) }
        actions.show(dialog.create())
    }

    fun history() {
        if (model.mutationRunning) {
            actions.choices(text(R.string.batch_history),
                listOf(Choice(text(R.string.batch_pause), Symbol.Pause, action = model::pauseMutation)), allowWhileBusy = true)
            return
        }
        if (model.busy != null) return
        val access = model.batchAccess() ?: return unavailable()
        activity.lifecycleScope.launch {
            val records = try {
                model.mutationHistory()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                model.notice = text(R.string.batch_history_unavailable)
                return@launch
            }
            if (model.batchAccess() != access || activity.isFinishing || activity.isDestroyed) return@launch
            if (records.isEmpty()) {
                actions.result(text(R.string.batch_history), text(R.string.batch_history_empty))
                return@launch
            }
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            val labels = records.map { record ->
                val title = if (record.undoOf == null) text(record.kind.label)
                else activity.getString(R.string.batch_undo_title, text(record.kind.label))
                "$title · ${date.format(Date(record.createdAt))}\n${summary(record)}"
            }
            actions.show(AlertDialog.Builder(activity).setTitle(R.string.batch_history)
                .setItems(labels.toTypedArray()) { _, index -> details(access, records, records[index]) }
                .setNegativeButton(R.string.ui_close, null).create())
        }
    }

    private fun details(access: BatchAccess, records: List<BatchRecord>, record: BatchRecord) {
        val lines = (record.steps + record.skipped).map { step ->
            val name = if (step.kind == BatchKind.Move && step.before.position.parent != step.after.parent) step.before.position.name
            else activity.getString(R.string.batch_row, step.before.position.name, step.after.name)
            val status = step.problem?.let { text(it.label) } ?: text(when (step.state) {
                StepState.Confirmed -> if (step.temporary) R.string.batch_temporary else R.string.batch_applied
                StepState.Sent -> R.string.batch_problem_pending
                StepState.Retryable -> R.string.batch_problem_rejected
                StepState.Ready -> R.string.batch_ready
                StepState.Blocked -> R.string.batch_problem_unverified
            })
            "$name\n$status"
        }
        val inverse = records.firstOrNull { it.undoOf == record.id }
        val dialog = AlertDialog.Builder(activity).setTitle(summary(record))
            .setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, lines), null)
            .setNegativeButton(R.string.ui_close, null)
        if (inverse == null && !record.completed) {
            dialog.setPositiveButton(R.string.batch_resume) { _, _ -> model.resumeMutation(access, record.id) }
        }
        when {
            record.hasInFlight -> dialog.setNeutralButton(R.string.batch_check_receipt) { _, _ ->
                model.resumeMutation(access, record.id, verifyOnly = true)
            }
            inverse != null -> dialog.setNeutralButton(R.string.batch_view_undo) { _, _ -> details(access, records, inverse) }
            record.undoOf == null && record.changedItems.isNotEmpty() && record.kind != BatchKind.Restore ->
                dialog.setNeutralButton(R.string.batch_undo) { _, _ ->
                    actions.confirm(text(R.string.batch_undo), activity.getString(R.string.batch_undo_confirm, record.changedItems.size),
                        text(R.string.batch_undo)) { model.undoMutation(access, record.id) }
                }
        }
        actions.show(dialog.create())
    }

    fun showRecord(access: BatchAccess, record: BatchRecord) = details(access, listOf(record), record)

    private fun summary(record: BatchRecord): String =
        activity.getString(R.string.batch_summary, record.changedItems.size, record.remainingItems)

    private fun unavailable() { model.notice = text(R.string.batch_account_unavailable) }
    private fun text(id: Int) = activity.getString(id)
}

internal val BatchProblem.label: Int get() = when (this) {
    BatchProblem.Changed -> R.string.batch_problem_changed
    BatchProblem.Occupied -> R.string.batch_problem_occupied
    BatchProblem.ParentUnavailable -> R.string.batch_problem_parent
    BatchProblem.Unverified -> R.string.batch_problem_unverified
    BatchProblem.Pending -> R.string.batch_problem_pending
    BatchProblem.Rejected -> R.string.batch_problem_rejected
    BatchProblem.RetainedChanged -> R.string.batch_problem_retained
    BatchProblem.ContentChanged -> R.string.duplicate_hash_changed
}

private val BatchKind.label: Int get() = when (this) {
    BatchKind.Rename -> R.string.ui_rename
    BatchKind.Move -> R.string.ui_move
    BatchKind.Trash -> R.string.ui_move_to_trash
    BatchKind.Restore -> R.string.ui_restore
}
