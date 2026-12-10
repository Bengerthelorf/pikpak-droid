package com.snaix.pikpak.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.*
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.drive.CloudFolderPicker
import com.snaix.pikpak.drive.CloudFolderSelection
import com.snaix.pikpak.drive.preview.message
import com.snaix.pikpak.transfer.TransferSession
import dev.oneuiproject.oneui.dialog.StartEndTimePickerDialog
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BackupSettingsFragment : PreferenceFragmentCompat() {
    private val app get() = requireActivity().application as DroidApplication
    private val model get() = app.cloudModel
    private val store get() = BackupSettings(requireContext())
    private var pending: TransferSession? = null
    private var dialog: android.app.Dialog? = null

    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val session = pending.also { pending = null } ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        (requireActivity() as SettingsActivity).afterAppUnlock {
            if (!current(session)) return@afterAppUnlock
            val context = requireContext().applicationContext
            lifecycleScope.launch {
                val name = withContext(Dispatchers.IO) {
                    runCatching { DocumentFile.fromTreeUri(context, uri)?.takeIf(DocumentFile::isDirectory)?.name }.getOrNull()
                }
                if (!current(session)) return@launch
                if (name.isNullOrBlank() || !store.take(uri)) message(R.string.backup_no_access)
                else save(session) { it.copy(tree = uri, sourceName = name, enabled = false) }
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        render()
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.observe { model.starting to model.transferSession() }.collect {
                    dismiss()
                    render()
                }
            }
        }
    }

    override fun onResume() { super.onResume(); render() }
    override fun onStop() { dismiss(); super.onStop() }

    private fun current(session: TransferSession) =
        isAdded && !app.appPrivacy.state.value.locked && session == model.transferSession() &&
            session.accountScope == model.driveActivityOwner()

    private fun save(session: TransferSession, transform: (BackupPolicy) -> BackupPolicy) {
        if (!current(session)) return
        val owner = session.accountScope
        val before = store.read(owner)
        val next = transform(before).takeUnless { it == before }?.copy(revision = java.util.UUID.randomUUID().toString()) ?: return
        if (!store.write(owner, next)) {
            message(R.string.backup_failed)
            return
        }
        val scheduled = ScheduledBackupJob.schedule(requireContext(), owner)
        store.record(owner, BackupReport(when {
            !scheduled -> BackupResult.System
            next.enabled -> BackupResult.Waiting
            else -> BackupResult.Disabled
        }))
        render()
    }

    private fun render() {
        val context = requireContext()
        val session = model.transferSession()?.takeIf { current(it) }
        preferenceScreen = preferenceManager.createPreferenceScreen(context).apply {
            if (session == null) {
                addPreference(Preference(context).apply {
                    setTitle(R.string.backup_title)
                    setSummary(if (model.starting) R.string.backup_waiting else R.string.backup_account)
                    isSelectable = false
                })
                return@apply
            }
            val policy = store.read(session.accountScope)
            toggle(R.string.backup_enabled, policy.enabled) { enabled ->
                when {
                    !enabled -> save(session) { it.copy(enabled = false) }
                    policy.target == null || policy.tree == null -> message(R.string.backup_select_both)
                    !store.hasGrant(policy.tree) -> message(R.string.backup_no_access)
                    else -> show(AlertDialog.Builder(requireContext()).setTitle(R.string.backup_enable_confirm)
                        .setMessage(getString(R.string.backup_enable_details, policy.sourceName, policy.target.name))
                        .setNegativeButton(R.string.ui_cancel, null)
                        .setPositiveButton(R.string.backup_enable_confirm) { _, _ ->
                            save(session) { latest -> if (latest == policy) latest.copy(enabled = true) else latest }
                        }.create())
                }
            }
            item(R.string.backup_source, policy.sourceName.ifBlank { getString(R.string.backup_source_details) }) {
                pending = session
                try { pickTree.launch(null) } catch (_: RuntimeException) { pending = null; message(R.string.ui_picker_failed) }
            }
            item(R.string.backup_target, policy.target?.name ?: getString(R.string.backup_select_target)) {
                val host = requireActivity() as SettingsActivity
                show(CloudFolderPicker(host, getString(R.string.backup_select_target),
                    CloudFolderSelection.Destination(getString(R.string.backup_title), emptySet()) { folder ->
                        save(session) { it.copy(target = folder, enabled = false) }
                    }, model::readDriveFolder, model::readCachedDriveFolder, { current(session) }).dialog)
            }
            toggle(R.string.backup_wifi, policy.wifi) { wifi -> save(session) { it.copy(wifi = wifi) } }
            toggle(R.string.backup_charging, policy.charging) { charging -> save(session) { it.copy(charging = charging) } }
            item(R.string.backup_window, window(policy)) {
                show(StartEndTimePickerDialog(context, policy.start, policy.end) { start, end ->
                    save(session) { it.copy(start = start, end = end) }
                }.apply {
                    setTitle(R.string.backup_window)
                    setStartTimeTitle(getString(R.string.backup_start))
                    setEndTimeTitle(getString(R.string.backup_end))
                })
            }
            val report = store.report(session.accountScope) ?: BackupReport(BackupResult.Waiting)
            val blocked = store.blocked(policy)
            val pending = if (blocked == null) ScheduledBackupJob.pendingReason(context, session.accountScope) else null
            val status = getString(blocked?.label ?: pending ?: report.reason.label)
            item(R.string.backup_status, if (blocked == null && report.reason == BackupResult.Scanned) {
                "$status\n" + getString(R.string.backup_counts, report.sent, report.unchanged, report.review,
                    report.conflicts, report.skipped, report.deferred)
            } else status)
            applySummaryColors()
        }
    }

    private fun PreferenceGroup.item(titleId: Int, details: String, action: (() -> Unit)? = null) =
        addPreference(Preference(context).apply {
            setTitle(titleId)
            summary = details
            isPersistent = false
            isSelectable = action != null
            if (action != null) setOnPreferenceClickListener { action(); true }
        })

    private fun PreferenceGroup.toggle(titleId: Int, checked: Boolean, change: (Boolean) -> Unit) =
        addPreference(SwitchPreferenceCompat(context).apply {
            setTitle(titleId)
            isPersistent = false
            isChecked = checked
            setOnPreferenceChangeListener { _, next -> change(next == true); false }
        })

    private fun window(policy: BackupPolicy): String {
        if (policy.start == policy.end) return getString(R.string.backup_all_day)
        val format = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
        fun display(minute: Int) = LocalTime.of(minute / 60, minute % 60).format(format)
        return getString(R.string.backup_time_range, display(policy.start), display(policy.end))
    }

    private fun message(text: Int) { Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show() }
    private fun show(next: android.app.Dialog) { dismiss(); dialog = next; next.show() }
    private fun dismiss() { dialog?.dismiss(); dialog = null }
}
