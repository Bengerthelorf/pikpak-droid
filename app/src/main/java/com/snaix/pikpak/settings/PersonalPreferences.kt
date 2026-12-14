package com.snaix.pikpak.settings

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.R
import com.snaix.pikpak.sync.BackupMode
import com.snaix.pikpak.sync.personalGroups
import com.snaix.pikpak.sync.CONNECTIONS_SCOPE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat

internal fun PreferenceFragmentCompat.bindPersonalSync(group: PreferenceGroup) {
    val model = (requireActivity().application as DroidApplication).cloudModel
    val sync = model.accountDataSync
    val manual = group.findPreference<Preference>("personal_now") ?: return
    val options = group.findPreference<Preference>("personal_options") ?: return
    val history = group.findPreference<Preference>("personal_history") ?: return
    val automatic = group.findPreference<SwitchPreferenceCompat>("personal_auto") ?: return
    val password = requireNotNull(group.findPreference<Preference>("sync_password"))
    val review = requireNotNull(group.findPreference<Preference>("device_review"))
    val cleanup = requireNotNull(group.findPreference<Preference>("clear_backups"))
    var busyRow: Preference? = null
    val groups = personalGroups.toList()
    val labels = getString(R.string.sync_scope_titles).split('|')
    val owner = viewLifecycleOwner
    val context = requireContext()
    fun status(active: String?) {
        val session = model.accountSession()
        val prefs = session?.let(sync::options)
        val last = prefs?.getLong("last", 0L) ?: 0L
        val busy = busyRow != null
        val ready = session != null && sync.unlocked(session)
        password.isEnabled = !busy && session != null
        password.setTitle(if (ready) R.string.sync_lock else R.string.sync_password)
        val encrypted = session != null && sync.encrypted(session)
        password.setSummary(when {
            busyRow == password -> R.string.backup_checking
            encrypted -> R.string.sync_encrypted
            ready -> R.string.sync_plain
            else -> R.string.sync_choose_hint
        })
        cleanup.isEnabled = session != null && !busy && active == null && history.summary == null
        cleanup.setSummary(if (busyRow == cleanup) R.string.backup_checking else R.string.clear_backups_hint)
        options.isEnabled = session != null && active != session.account.dataScope
        manual.isEnabled = ready && options.isEnabled && !busy
        history.isEnabled = manual.isEnabled && history.summary == null
        automatic.isEnabled = options.isEnabled
        automatic.isChecked = prefs?.getBoolean("automatic", true) == true
        val selected = session?.let(sync::scope).orEmpty()
        options.summary = if (prefs == null) null else getString(R.string.sync_count, selected.size, groups.size)
        review.isVisible = ready && "settings" in selected &&
            com.snaix.pikpak.sync.DeviceSettingsSync(context, session.account.dataScope).pending().isNotEmpty()
        review.isEnabled = !busy && active == null
        manual.summary = when {
            !ready -> getString(R.string.sync_password)
            !manual.isEnabled -> getString(R.string.metadata_source_syncing)
            prefs?.getBoolean("failure", false) == true -> getString(R.string.sync_problem)
            last > 0 -> getString(R.string.sync_last, DateFormat.getDateTimeInstance(3, 3).format(java.util.Date(last)))
            else -> getString(R.string.personal_sync_hint)
        }
    }
    owner.lifecycleScope.launch {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { sync.syncing.collect { status(it) } }
            launch { model.observe { model.accountSession() to model.signedIn }.collect { status(sync.syncing.value) } }
        }
    }
    fun runSecure(row: Preference, error: Int = R.string.metadata_source_sync_failed, action: suspend () -> Unit) {
        owner.lifecycleScope.launch {
            busyRow = row
            status(sync.syncing.value)
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { Toast.makeText(context, error, Toast.LENGTH_LONG).show() }
            finally {
                busyRow = null
                status(sync.syncing.value)
            }
        }
    }
    review.setOnPreferenceClickListener {
        val session = model.accountSession() ?: return@setOnPreferenceClickListener false
        val device = com.snaix.pikpak.sync.DeviceSettingsSync(context, session.account.dataScope)
        val (key, row) = device.pending().entries.firstOrNull() ?: return@setOnPreferenceClickListener false
        val enabled = getString(if (row.getBoolean("enabled")) R.string.sync_on else R.string.sync_off)
        val description = when (key) {
            "lock" -> getString(R.string.privacy_title) + " · " + enabled
            "documents" -> getString(R.string.drive_documents_title) + " · " + enabled
            "backup" -> getString(R.string.backup_title) + " · " + enabled + "\n" +
                row.getString("source") + " → " + row.optString("name") + "\n" + getString(R.string.sync_grant)
            else -> {
                val array = row.getJSONArray("scope")
                val scope = (0 until array.length()).map { array.getString(it) }
                getString(R.string.auto_personal) + " · " + enabled + "\n" +
                    labels.filterIndexed { index, _ -> groups[index] in scope }.joinToString(" · ") +
                    if (CONNECTIONS_SCOPE in scope && !sync.encrypted(session)) "\n" + getString(R.string.sync_plain_hint) else ""
            }
        }
        fun decide(useBackup: Boolean) {
            if (!model.isCurrentAccount(session)) return
            if (!device.decide(key, row, useBackup)) {
                val hint = if (key == "lock") R.string.privacy_credential_required else R.string.sync_problem
                Toast.makeText(context, hint, Toast.LENGTH_LONG).show()
            }
            status(sync.syncing.value)
        }
        AlertDialog.Builder(context).setTitle(R.string.sync_review).setMessage(description)
            .setNeutralButton(R.string.ui_cancel, null)
            .setNegativeButton(R.string.sync_keep) { _, _ -> decide(false) }
            .setPositiveButton(R.string.sync_apply) { _, _ -> decide(true) }.show()
        true
    }
    cleanup.setOnPreferenceClickListener {
        val session = model.accountSession() ?: return@setOnPreferenceClickListener false
        runSecure(cleanup, R.string.clear_backups_failed) {
            val folders = sync.backupFolders(session)
            if (!isResumed || !model.isCurrentAccount(session)) return@runSecure
            if (folders.isEmpty()) {
                Toast.makeText(context, R.string.no_backups, Toast.LENGTH_SHORT).show()
                return@runSecure
            }
            val paths = folders.values.sorted().joinToString("\n") { "/$it/" }
            AlertDialog.Builder(context).setTitle(R.string.clear_backups)
                .setMessage(getString(R.string.clear_backups_confirm, paths))
                .setNegativeButton(R.string.ui_cancel, null)
                .setPositiveButton(R.string.backup_trash) { _, _ ->
                    if (model.isCurrentAccount(session)) runSecure(cleanup, R.string.clear_backups_failed) {
                        sync.clearBackups(session, folders)
                        if (model.isCurrentAccount(session)) {
                            if (model.page == com.snaix.pikpak.workspace.Page.Files || model.page == com.snaix.pikpak.workspace.Page.Trash) model.refresh()
                            Toast.makeText(context, R.string.backups_cleared, Toast.LENGTH_LONG).show()
                        }
                    }
                }.show()
        }
        true
    }
    password.setOnPreferenceClickListener {
        val session = model.accountSession() ?: return@setOnPreferenceClickListener false
        if (sync.unlocked(session)) {
            AlertDialog.Builder(context).setTitle(R.string.sync_lock).setMessage(R.string.sync_lock_hint)
                .setNegativeButton(R.string.ui_cancel, null)
                .setPositiveButton(R.string.ui_ok) { _, _ -> runSecure(password) { sync.lock(session) } }.show()
        } else runSecure(password) {
            val mode = sync.mode(session)
            if (!isResumed || !model.isCurrentAccount(session)) return@runSecure
            fun withPassword() {
                val create = mode == BackupMode.Empty
                syncPasswordDialog(create) { chars ->
                    if (!model.isCurrentAccount(session)) chars.fill('\u0000')
                    else runSecure(password, R.string.sync_unlock_error) {
                        try { sync.unlock(session, chars, create) } finally { chars.fill('\u0000') }
                    }
                }
            }
            fun withoutPassword() {
                AlertDialog.Builder(context).setTitle(R.string.sync_plain)
                    .setMessage(R.string.sync_plain_hint)
                    .setNegativeButton(R.string.ui_cancel, null)
                    .setPositiveButton(R.string.ui_ok) { _, _ ->
                        if (model.isCurrentAccount(session)) runSecure(password) { sync.connectPlain(session, mode) }
                    }.show()
            }
            when (mode) {
                BackupMode.Encrypted -> withPassword()
                BackupMode.Plain -> withoutPassword()
                BackupMode.Empty -> AlertDialog.Builder(context).setTitle(R.string.sync_protection)
                    .setItems(arrayOf(getString(R.string.sync_encrypted), getString(R.string.sync_plain))) { _, index ->
                        if (index == 0) withPassword() else withoutPassword()
                    }.setNegativeButton(R.string.ui_cancel, null).show()
            }
        }
        true
    }
    automatic.setOnPreferenceChangeListener { _, value ->
        val session = model.accountSession() ?: return@setOnPreferenceChangeListener false
        val prefs = sync.options(session)
        prefs.edit().putBoolean("automatic", value == true).apply()
        if (value == true) (sync.scope(session)).forEach {
            com.snaix.pikpak.sync.PersonalChanges.notify(session.account.dataScope, it)
        }
        true
    }
    options.setOnPreferenceClickListener {
        val session = model.accountSession() ?: return@setOnPreferenceClickListener false
        val prefs = sync.options(session)
        val selected = sync.scope(session)
        val checked = groups.map { it in selected }.toBooleanArray()
        AlertDialog.Builder(context).setTitle(R.string.sync_scope)
            .setMultiChoiceItems(labels.toTypedArray(), checked) { box, index, value ->
                checked[index] = value
                (box as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked.any { it }
            }
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_ok) { _, _ ->
                if (model.isCurrentAccount(session)) {
                    val scope = groups.filterIndexed { index, _ -> checked[index] }.toSet()
                    fun save() {
                        if (!model.isCurrentAccount(session)) return
                        prefs.edit().putStringSet("scope_v2", scope).apply()
                        status(sync.syncing.value)
                        if (prefs.getBoolean("automatic", true)) scope.forEach {
                            com.snaix.pikpak.sync.PersonalChanges.notify(session.account.dataScope, it)
                        }
                    }
                    if (CONNECTIONS_SCOPE in scope && CONNECTIONS_SCOPE !in selected && !sync.encrypted(session)) {
                        AlertDialog.Builder(context).setTitle(R.string.sync_connections)
                            .setMessage(R.string.sync_secret_hint)
                            .setNegativeButton(R.string.ui_cancel, null)
                            .setPositiveButton(R.string.ui_ok) { _, _ -> save() }.show()
                    } else save()
                }
            }.show()
        true
    }
    val names = listOf("file-annotations", "folder-covers", "roots", "screen-bindings", "categories",
        "tmdb-matches", "tmdb-artwork", "metatube-matches", "collection", "marks", "skips",
        "danmaku-seasons", "danmaku-offsets", "providers", "appearance", "library", "matching", "video",
        "subtitles", "danmaku", "cache", "schedule", "language", "services").zip(getString(R.string.archive_names).split('/')).toMap()
    fun label(path: String) = when {
        path == "settings/device" -> getString(R.string.sync_review)
        path == "sources/settings/metadata" -> getString(R.string.metadata_metatube)
        path == "sources/settings/providers" -> getString(R.string.test_sample)
        path.startsWith("sources/") -> "MetaTube · " + path.substringAfterLast('/')
        path.startsWith("connections/") -> getString(R.string.sync_connections)
        else -> names[path.substringAfter('/')] ?: labels[groups.indexOf(path.substringBefore('/')).coerceAtLeast(0)]
    }
    fun localDate(value: String) = runCatching {
        DateFormat.getDateTimeInstance(3, 3).format(java.util.Date.from(java.time.Instant.parse(value)))
    }.getOrDefault(value.substringBefore('T'))
    history.setOnPreferenceClickListener {
        val session = model.accountSession() ?: return@setOnPreferenceClickListener false
        fun runAction(action: suspend () -> Unit) {
            owner.lifecycleScope.launch {
                history.setSummary(R.string.metadata_source_syncing)
                status(sync.syncing.value)
                try { action() }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    if (model.isCurrentAccount(session)) Toast.makeText(context, R.string.metadata_source_sync_failed, Toast.LENGTH_LONG).show()
                } finally {
                    history.summary = null
                    status(sync.syncing.value)
                }
            }
        }
        runAction {
            val scope = sync.scope(session)
            val entries = sync.history(session).filter { it.path.substringBefore('/') in scope }
            if (!model.isCurrentAccount(session) || !isResumed) return@runAction
            if (entries.isEmpty()) Toast.makeText(context, R.string.archive_empty, Toast.LENGTH_SHORT).show()
            else AlertDialog.Builder(context).setTitle(R.string.sync_archive)
                .setItems(entries.map {
                    (if (it.conflict) getString(R.string.archive_conflict) + " · " else "") +
                        label(it.path) + "\n" + localDate(it.modified)
                }.toTypedArray()) { _, which ->
                    val item = entries[which]
                    AlertDialog.Builder(context).setTitle(R.string.archive_restore)
                        .setMessage(getString(R.string.archive_prompt, label(item.path) + " · " + localDate(item.modified)))
                        .setNegativeButton(R.string.ui_cancel, null)
                        .setPositiveButton(R.string.archive_restore) { _, _ ->
                            if (model.isCurrentAccount(session)) runAction {
                                sync.restore(session, item)
                                if (model.isCurrentAccount(session)) Toast.makeText(context, R.string.personal_sync_done, Toast.LENGTH_SHORT).show()
                            }
                        }.show()
                }.show()
        }
        true
    }
}

private fun PreferenceFragmentCompat.syncPasswordDialog(create: Boolean, accept: (CharArray) -> Unit) {
    val context = requireContext()
    val fields = android.widget.LinearLayout(context).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        val inset = (24 * resources.displayMetrics.density).toInt()
        setPadding(inset, 0, inset, 0)
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }
    fun input(label: Int) = androidx.appcompat.widget.AppCompatEditText(context).apply {
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setSingleLine()
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        isSaveEnabled = false
        setHint(label)
        fields.addView(this)
    }
    val first = input(if (create) R.string.sync_min else R.string.sync_enter)
    val second = if (create) input(R.string.sync_repeat) else null
    val dialog = AlertDialog.Builder(context)
        .setTitle(if (create) R.string.sync_create else R.string.sync_enter)
        .setMessage(R.string.sync_vault_hint).setView(fields)
        .setNegativeButton(R.string.ui_cancel, null).setPositiveButton(R.string.ui_ok, null).create()
    dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    dialog.setOnDismissListener { first.text?.clear(); second?.text?.clear() }
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val value = first.text ?: return@setOnClickListener
        when {
            create && value.length < 10 -> first.error = getString(R.string.sync_min)
            second != null && !android.text.TextUtils.equals(value, second.text) ->
                second.error = getString(R.string.sync_mismatch)
            value.isNotEmpty() -> {
                accept(CharArray(value.length) { value[it] })
                dialog.dismiss()
            }
        }
    }
}
