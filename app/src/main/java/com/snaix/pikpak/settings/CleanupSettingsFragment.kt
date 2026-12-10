package com.snaix.pikpak.settings

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.PreviewWarmupService
import com.snaix.pikpak.R
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.account.DeviceSignInStore
import com.snaix.pikpak.applySummaryColors
import com.snaix.pikpak.drive.preview.CacheWarmupTarget
import com.snaix.pikpak.drive.preview.PreviewDiskCache
import com.snaix.pikpak.transfer.TransferOwnerChanged
import com.snaix.pikpak.ui.themeColor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class CleanupAction(
    val key: String,
    val title: Int,
    val question: Int,
    val explanation: Int,
    val confirmation: Int,
    val failure: Int,
) {
    Previews("clear_preview_cache", R.string.preview_cache_clear, R.string.preview_cache_clear_question,
        R.string.preview_cache_clear_message, R.string.preview_cache_clear_confirm, R.string.preview_cache_cleanup_failed),
    Directory("clear_drive_search_index", R.string.search_clear_index, R.string.settings_clear_index_question,
        R.string.settings_clear_index_message, R.string.preview_cache_clear_confirm, R.string.search_clear_failed),
    Metadata("clear_library_metadata_cache", R.string.metadata_cache_clear, R.string.metadata_cache_clear_question,
        R.string.metadata_cache_clear_summary, R.string.preview_cache_clear_confirm, R.string.metadata_cache_clear_failed),
    Password("forget_password", R.string.ui_forget_password, R.string.settings_forget_password_question,
        R.string.ui_forget_password_description, R.string.settings_forget_password_confirm, R.string.ui_forget_password_failed),
}

internal const val CONFIRMED_CLEANUP = "confirmed_local_cleanup"
internal const val CLEANUP_ACTION = "action"
internal const val CLEANUP_OWNER = "owner"
internal const val CLEANUP_GENERATION = "generation"

class CleanupSettingsFragment : PreferenceFragmentCompat() {
    private lateinit var actions: Map<CleanupAction, Preference>
    private var cleaning = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            actions = CleanupAction.entries.associateWith { action ->
                Preference(context).apply {
                    key = action.key
                    setTitle(action.title)
                    isPersistent = false
                    isIconSpaceReserved = false
                    setSummary(action.explanation)
                    isVisible = action != CleanupAction.Password
                    setOnPreferenceClickListener {
                        confirm(action)
                        true
                    }
                    addPreference(this)
                }
            }
            applySummaryColors()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = requireContext().applicationContext as DroidApplication
        childFragmentManager.setFragmentResultListener(CONFIRMED_CLEANUP, viewLifecycleOwner) { _, result ->
            val action = CleanupAction.entries.firstOrNull { it.name == result.getString(CLEANUP_ACTION) }
                ?: return@setFragmentResultListener
            clear(action, result.getString(CLEANUP_OWNER), result.getString(CLEANUP_GENERATION))
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(PreviewWarmupService.state, PreviewWarmupService.clearingDirectory, app.accounts.current) { state, clearing, stamp ->
                    Triple(state.running, clearing, stamp)
                }.collectLatest { (running, clearing, stamp) ->
                    actions.getValue(CleanupAction.Password).isVisible = withContext(Dispatchers.IO) {
                        stamp != null && runCatching {
                            app.accounts.access(stamp) { DeviceSignInStore.forAccount(app, stamp.account).hasSavedPassword() }
                        }.getOrDefault(false)
                    }
                    renderActions()
                    do {
                        if (!cleaning) refreshUsage()
                        if (running && !clearing) delay(3000)
                    } while (running && !clearing)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.cloudModel.libraryCacheStatus.collect { renderActions() }
            }
        }
    }

    private fun confirm(action: CleanupAction) {
        if (cleaning || !actions.getValue(action).isEnabled ||
            childFragmentManager.findFragmentByTag(CONFIRMED_CLEANUP) != null
        ) return
        val app = requireContext().applicationContext as DroidApplication
        val stamp = app.accounts.current.value
        CleanupConfirmationDialog().apply {
            arguments = bundleOf(CLEANUP_ACTION to action.name, CLEANUP_OWNER to stamp?.account?.dataScope,
                CLEANUP_GENERATION to stamp?.generation)
        }.showNow(childFragmentManager, CONFIRMED_CLEANUP)
    }

    private fun clear(action: CleanupAction, owner: String?, generation: String?) {
        if (cleaning) return
        val app = requireContext().applicationContext as DroidApplication
        val stamp = app.accounts.current.value
        if ((action != CleanupAction.Previews && (stamp?.generation != generation || stamp?.account?.dataScope != owner)) ||
            (action == CleanupAction.Metadata && stamp == null)) {
            Toast.makeText(app, R.string.model_cache_account_changed, Toast.LENGTH_SHORT).show()
            return
        }
        cleaning = true
        renderActions()
        viewLifecycleOwner.lifecycleScope.launch {
            val message = try {
                when (action) {
                    CleanupAction.Previews -> {
                        val usage = withContext(NonCancellable + Dispatchers.IO) { PreviewWarmupService.clearPreviewCache(app) }
                        if (usage.entries == 0) R.string.preview_cache_cleared else action.failure
                    }
                    CleanupAction.Directory -> if (PreviewWarmupService.clearDirectoryIndex(app, stamp)) {
                        R.string.search_index_cleared
                    } else R.string.settings_clear_index_busy
                    CleanupAction.Metadata -> {
                        val cleared = withContext(NonCancellable) {
                            if (stamp == null) throw TransferOwnerChanged()
                            app.cloudModel.clearLibraryMetadataCache(stamp)
                        }
                        if (cleared) R.string.metadata_cache_cleared else action.failure
                    }
                    CleanupAction.Password -> {
                        withContext(NonCancellable + Dispatchers.IO) {
                            if (stamp == null) throw TransferOwnerChanged()
                            app.accounts.access(stamp) { DeviceSignInStore.forAccount(app, stamp.account).clear() }
                        }
                        actions.getValue(action).isVisible = false
                        R.string.ui_password_forgotten
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: TransferOwnerChanged) {
                R.string.model_cache_account_changed
            } catch (_: Exception) {
                action.failure
            } finally {
                cleaning = false
                renderActions()
            }
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            if (action == CleanupAction.Previews) refreshUsage()
        }
    }

    private fun renderActions() {
        val directoryBusy = PreviewWarmupService.state.value.running || PreviewWarmupService.clearingDirectory.value
        val app = requireContext().applicationContext as DroidApplication
        actions.forEach { (action, preference) ->
            preference.isEnabled = !cleaning && when (action) {
                CleanupAction.Directory -> !directoryBusy
                CleanupAction.Metadata -> app.accounts.current.value != null &&
                    !app.cloudModel.libraryCacheStatus.value.blocksAutomaticWork
                else -> true
            }
        }
        actions.getValue(CleanupAction.Directory).setSummary(
            if (directoryBusy) R.string.settings_clear_index_busy else R.string.search_clear_index_summary,
        )
    }

    private suspend fun refreshUsage() {
        val app = requireContext().applicationContext
        val usage = try {
            withContext(Dispatchers.IO) { PreviewDiskCache(app) { null }.usage() }
        } catch (_: IOException) {
            null
        }
        if (cleaning) return
        actions.getValue(CleanupAction.Previews).summary = if (usage != null) {
            val amount = when {
                usage.bytes < 1024L -> getString(R.string.preview_cache_used_bytes, usage.bytes)
                usage.bytes < 1024L * 1024 -> getString(R.string.preview_cache_used_kib, usage.bytes / 1024.0)
                else -> getString(R.string.preview_cache_used_mib, usage.bytes / (1024.0 * 1024))
            }
            getString(R.string.preview_cache_usage, amount, usage.entries)
        } else getString(R.string.preview_cache_usage_unavailable)
    }
}

class CleanupConfirmationDialog : DialogFragment() {
    internal companion object {
        fun forCache(target: CacheWarmupTarget?, stamp: AccountSession?) = CleanupConfirmationDialog().apply {
            val action = when (target) {
                CacheWarmupTarget.Directory -> CleanupAction.Directory
                CacheWarmupTarget.Previews -> CleanupAction.Previews
                null -> CleanupAction.Metadata
            }
            arguments = bundleOf(CLEANUP_ACTION to action.name, CLEANUP_OWNER to stamp?.account?.dataScope,
                CLEANUP_GENERATION to stamp?.generation)
        }

        fun forLibrary(stamp: AccountSession) = forCache(null, stamp)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val action = CleanupAction.valueOf(requireNotNull(args.getString(CLEANUP_ACTION)))
        return AlertDialog.Builder(requireContext())
            .setTitle(action.question)
            .setMessage(action.explanation)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(action.confirmation) { _, _ -> parentFragmentManager.setFragmentResult(CONFIRMED_CLEANUP, args) }
            .create()
    }

    override fun onStart() {
        super.onStart()
        (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)
            .setTextColor(requireContext().themeColor(com.google.android.material.R.attr.colorError))
    }
}
