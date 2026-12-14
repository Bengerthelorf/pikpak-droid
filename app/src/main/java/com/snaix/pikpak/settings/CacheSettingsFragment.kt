package com.snaix.pikpak.settings

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SeslProgressBar
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceViewHolder
import androidx.preference.SeslSwitchPreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.*
import com.snaix.pikpak.drive.preview.CacheWarmupTarget
import com.snaix.pikpak.drive.preview.PreviewCacheLimits
import com.snaix.pikpak.drive.preview.PreviewDiskCache
import com.snaix.pikpak.library.cache.LibraryScanProgress
import com.snaix.pikpak.library.cache.bindLibraryScan
import com.snaix.pikpak.transfer.TransferOwnerChanged
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CacheSettingsFragment : PreferenceFragmentCompat() {
    private lateinit var warmDirectory: Preference
    private lateinit var warmPreviews: Preference
    private lateinit var warmLibrary: LibraryCacheProgressPreference
    private lateinit var clearDirectory: Preference
    private lateinit var clearPreviews: Preference
    private lateinit var clearLibrary: Preference
    private lateinit var sizeLimit: CacheLimitPreference
    private lateinit var countLimit: CacheLimitPreference
    private var pendingWarmup: CacheRequest? = null
    private var clearingPreviews = false
    private val app get() = requireContext().applicationContext as DroidApplication

    private enum class CacheRequest(val target: CacheWarmupTarget?) {
        Directory(CacheWarmupTarget.Directory), Previews(CacheWarmupTarget.Previews), Library(null), RetryUnmatched(null),
    }

    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val target = pendingWarmup
        pendingWarmup = null
        if (isAdded && target != null) beginWarmup(target)
    }
    private val cacheChanges = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (key) {
            APPEARANCE_PREVIEW_CACHE -> renderWarmup()
            PreviewCacheLimits.SIZE_KEY, PreviewCacheLimits.COUNT_KEY -> renderLimits()
            PreviewCacheLimits.SIZE_ENABLED_KEY, PreviewCacheLimits.COUNT_ENABLED_KEY -> {
                renderLimits()
                PreviewWarmupService.resetFinishedState()
                if (prefs.getBoolean(key, true)) trimPreviews()
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val pending = savedInstanceState?.getString(PENDING_CACHE_TARGET)
        pendingWarmup = CacheRequest.entries.firstOrNull { it.name == pending }
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        val context = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(context).apply {
            category(R.string.ui_directory_cache).apply {
                warmDirectory = warmupPreference(CacheRequest.Directory, "cache_directory_now")
                addPreference(warmDirectory)
                clearDirectory = clearPreference(CleanupAction.Directory, CacheWarmupTarget.Directory)
                addPreference(clearDirectory)
                addPreference(SwitchPreferenceCompat(context).apply {
                    key = DRIVE_FOLDER_STATS
                    setTitle(R.string.workspace_settings_folder_stats)
                    setSummary(R.string.workspace_settings_folder_stats_description)
                    setDefaultValue(true)
                    isIconSpaceReserved = false
                })
            }
            category(R.string.ui_preview_cache).apply {
                addPreference(SwitchPreferenceCompat(context).apply {
                    key = APPEARANCE_PREVIEW_CACHE
                    setTitle(R.string.workspace_settings_preview_cache)
                    setSummary(R.string.workspace_settings_preview_cache_description)
                    setDefaultValue(false)
                    isIconSpaceReserved = false
                })
                warmPreviews = warmupPreference(CacheRequest.Previews, "cache_previews_now")
                addPreference(warmPreviews)
                clearPreviews = clearPreference(CleanupAction.Previews, CacheWarmupTarget.Previews)
                addPreference(clearPreviews)
                sizeLimit = cacheLimit(PreviewCacheLimits.SIZE_ENABLED_KEY, PreviewCacheLimits.SIZE_KEY, R.string.preview_cache_size_limit)
                countLimit = cacheLimit(PreviewCacheLimits.COUNT_ENABLED_KEY, PreviewCacheLimits.COUNT_KEY, R.string.preview_cache_count_limit)
                addPreference(sizeLimit)
                addPreference(countLimit)
            }
            category(R.string.ui_library_cache).apply {
                warmLibrary = LibraryCacheProgressPreference(context)
                configureWarmup(warmLibrary, CacheRequest.Library, "cache_library_now")
                addPreference(warmLibrary)
                metadataAction("library_queue", R.string.library_cache_details_title) {
                    val owner = app.cloudModel.driveActivityOwner() ?: return@metadataAction
                    com.snaix.pikpak.library.ui.LibraryCacheDetailsSheet.show(requireActivity() as androidx.appcompat.app.AppCompatActivity, owner)
                }.isVisible = false
                metadataAction("retry_unmatched", R.string.match_retry) { requestWarmup(CacheRequest.RetryUnmatched) }
                clearLibrary = clearPreference(CleanupAction.Metadata, target = null)
                addPreference(clearLibrary)
            }
            settingsLink(SettingsSection.Cleanup)
            applySummaryColors()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        childFragmentManager.setFragmentResultListener(CACHE_ACTION_RESULT, viewLifecycleOwner) { _, result ->
            val key = result.getString(CACHE_ACTION_KEY) ?: return@setFragmentResultListener
            applyLimit(key, result.getInt(CACHE_ACTION_VALUE))
        }
        childFragmentManager.setFragmentResultListener(CONFIRMED_CLEANUP, viewLifecycleOwner) { _, result ->
            val action = CleanupAction.entries.firstOrNull { it.name == result.getString(CLEANUP_ACTION) }
                ?: return@setFragmentResultListener
            if (action != CleanupAction.Password) {
                clearCache(action, result.getString(CLEANUP_OWNER), result.getString(CLEANUP_GENERATION))
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(PreviewWarmupService.state, PreviewWarmupService.clearingDirectory, app.accounts.current) { _, _, _ -> Unit }
                        .collect { renderWarmup() }
                }
                launch {
                    combine(app.cloudModel.libraryCacheStatus, app.accounts.current, app.cloudModel.libraryCacheQueue) { _, _, _ -> Unit }
                        .collect { renderLibrary() }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        requireContext().appearancePreferences().registerOnSharedPreferenceChangeListener(cacheChanges)
        renderWarmup()
        renderLibrary()
        renderLimits()
    }

    override fun onPause() {
        requireContext().appearancePreferences().unregisterOnSharedPreferenceChangeListener(cacheChanges)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PENDING_CACHE_TARGET, pendingWarmup?.name)
    }

    private fun warmupPreference(request: CacheRequest, preferenceKey: String) =
        Preference(requireContext()).also { configureWarmup(it, request, preferenceKey) }

    private fun configureWarmup(preference: Preference, request: CacheRequest, preferenceKey: String) = with(preference) {
        key = preferenceKey
        setTitle(request.target?.title ?: R.string.ui_cache_library_now)
        isPersistent = false
        isIconSpaceReserved = false
        setOnPreferenceClickListener {
            val target = request.target
            if (target == null) {
                if (app.cloudModel.libraryCacheStatus.value.running) app.cloudModel.cancelLibraryCache()
                else requestWarmup(request)
            } else {
                val state = PreviewWarmupService.state.value
                if (!state.running) requestWarmup(request)
                else if (state.target == target) PreviewWarmupService.cancel(context)
            }
            true
        }
    }

    private fun requestWarmup(request: CacheRequest) {
        if (pendingWarmup != null) return
        if (Build.VERSION.SDK_INT >= 33 &&
            requireContext().checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingWarmup = request
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else beginWarmup(request)
    }

    private fun beginWarmup(request: CacheRequest) {
        runCatching {
            val target = request.target
            if (target == null) app.cloudModel.updateLibraryCache(retryUnmatched = request == CacheRequest.RetryUnmatched)
            else PreviewWarmupService.start(requireContext(), target)
        }.onFailure { Toast.makeText(requireContext(), R.string.ui_cache_start_failed, Toast.LENGTH_LONG).show() }
    }

    private fun renderWarmup() {
        val images = requireContext().appearancePreferences().getBoolean(APPEARANCE_PREVIEW_CACHE, false)
        val state = PreviewWarmupService.state.value
        val clearing = PreviewWarmupService.clearingDirectory.value
        fun render(preference: Preference, target: CacheWarmupTarget, available: Boolean) {
            val selected = state.target == target
            val active = selected && state.running
            preference.setTitle(if (active) R.string.ui_stop_cache else target.title)
            preference.isEnabled = active || !state.running && !clearing && available
            preference.summary = when {
                clearing -> getString(R.string.settings_index_clearing)
                selected && state.summary.isNotBlank() -> state.summary
                available -> getString(target.description)
                else -> getString(R.string.ui_cache_previews_disabled_hint)
            }
        }
        render(warmDirectory, CacheWarmupTarget.Directory, available = true)
        render(warmPreviews, CacheWarmupTarget.Previews, available = images && !clearingPreviews)
        clearDirectory.isEnabled = !state.running && !clearing && app.accounts.current.value != null
        clearDirectory.setSummary(if (state.running || clearing) R.string.settings_clear_index_busy else R.string.settings_clear_index_message)
        clearPreviews.isEnabled = !clearingPreviews
    }

    private fun renderLibrary() {
        val signedIn = app.accounts.current.value != null
        val status = app.cloudModel.libraryCacheStatus.value
        warmLibrary.setTitle(if (status.running) R.string.ui_stop_cache else R.string.ui_cache_library_now)
        warmLibrary.isEnabled = signedIn && !status.clearing
        clearLibrary.isEnabled = warmLibrary.isEnabled && !status.running
        findPreference<Preference>("retry_unmatched")?.isEnabled = clearLibrary.isEnabled
        findPreference<Preference>("library_queue")?.isVisible =
            signedIn && app.cloudModel.libraryCacheQueue.value.entries.isNotEmpty()
        warmLibrary.progress = status.progress.takeIf { signedIn && status.running }
        warmLibrary.summary = when {
            !signedIn -> getString(R.string.model_sign_in_first)
            status.clearing -> getString(R.string.ui_cache_library_clearing)
            status.progress != null -> getString(status.progress.phase.title) + "\n" + status.progress.details(resources)
            !status.message.isNullOrBlank() -> status.message
            status.running -> getString(R.string.model_cache_preparing)
            else -> getString(R.string.ui_cache_library_description)
        }
    }

    private fun clearPreference(action: CleanupAction, target: CacheWarmupTarget?) = Preference(requireContext()).apply {
        key = action.key
        setTitle(action.title)
        setSummary(action.explanation)
        isPersistent = false
        isIconSpaceReserved = false
        setOnPreferenceClickListener {
            if (isEnabled && childFragmentManager.findFragmentByTag(CONFIRMED_CLEANUP) == null) {
                CleanupConfirmationDialog.forCache(target, app.accounts.current.value)
                    .showNow(childFragmentManager, CONFIRMED_CLEANUP)
            }
            true
        }
    }

    private fun clearCache(action: CleanupAction, owner: String?, generation: String?) {
        val app = app
        val stamp = app.accounts.current.value
        val previews = action == CleanupAction.Previews
        if (!previews && (stamp == null || stamp.account.dataScope != owner || stamp.generation != generation)) {
            Toast.makeText(app, R.string.model_cache_account_changed, Toast.LENGTH_SHORT).show()
            return
        }
        if (previews) {
            if (clearingPreviews) return
            clearingPreviews = true
            renderWarmup()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val message = try {
                withContext(NonCancellable) {
                    when (action) {
                        CleanupAction.Directory -> if (PreviewWarmupService.clearDirectoryIndex(app, stamp)) {
                            R.string.search_index_cleared
                        } else R.string.settings_clear_index_busy
                        CleanupAction.Previews -> if (PreviewWarmupService.clearPreviewCache(app).entries == 0) {
                            R.string.preview_cache_cleared
                        } else action.failure
                        CleanupAction.Metadata -> if (app.cloudModel.clearLibraryMetadataCache(checkNotNull(stamp))) {
                            R.string.metadata_cache_cleared
                        } else R.string.ui_cache_library_clear_busy
                        CleanupAction.Password -> error("Unexpected cache action")
                    }
                }
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive()
                R.string.model_cache_account_changed
            } catch (_: TransferOwnerChanged) {
                R.string.model_cache_account_changed
            } catch (_: Exception) {
                action.failure
            } finally {
                if (previews) {
                    clearingPreviews = false
                    if (view != null) renderWarmup()
                }
            }
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun cacheLimit(enabledKey: String, valueKey: String, titleRes: Int) = CacheLimitPreference(requireContext()).apply {
        key = enabledKey
        setTitle(titleRes)
        setDefaultValue(true)
        isIconSpaceReserved = false
        setOnPreferenceClickListener {
            if (isChecked && childFragmentManager.findFragmentByTag(CACHE_ACTION_RESULT) == null) {
                PreviewCacheSettingsDialog.newInstance(valueKey).showNow(childFragmentManager, CACHE_ACTION_RESULT)
            }
            true
        }
    }

    private fun renderLimits() {
        val limits = PreviewCacheLimits.read(requireContext().appearancePreferences())
        sizeLimit.render(limits.sizeEnabled, getString(R.string.preview_cache_mib, limits.maxMiB))
        countLimit.render(limits.countEnabled, getString(R.string.preview_cache_count, limits.maxEntries))
    }

    private fun applyLimit(key: String, value: Int) {
        val prefs = requireContext().appearancePreferences()
        val limits = PreviewCacheLimits.read(prefs)
        val enabled = when (key) {
            PreviewCacheLimits.SIZE_KEY -> limits.sizeEnabled
            PreviewCacheLimits.COUNT_KEY -> limits.countEnabled
            else -> false
        }
        if (!enabled || value <= 0) return
        prefs.edit().putInt(key, value).apply()
        PreviewWarmupService.resetFinishedState()
        trimPreviews()
    }

    private fun trimPreviews() {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(NonCancellable + Dispatchers.IO) { PreviewDiskCache(app) { null }.applyLimits() }
            } catch (_: IOException) {
                Toast.makeText(app, R.string.preview_cache_cleanup_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private companion object {
        const val PENDING_CACHE_TARGET = "pending_cache_target"
    }
}

internal class LibraryCacheProgressPreference(context: Context) : Preference(context) {
    init { layoutResource = R.layout.library_cache_progress_preference }

    var progress: LibraryScanProgress? = null
        set(value) {
            if (field == value) return
            field = value
            notifyChanged()
        }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val bar = holder.findViewById(R.id.library_cache_progress) as SeslProgressBar
        val scan = progress
        bar.visibility = if (scan == null) View.GONE else View.VISIBLE
        if (scan != null) bar.bindLibraryScan(scan)
    }
}

private class CacheLimitPreference(context: Context) : SeslSwitchPreferenceScreen(context) {
    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.findViewById(android.R.id.title)?.isEnabled = isChecked
        holder.findViewById(android.R.id.summary)?.isEnabled = isChecked
        // SESL has separate switch widgets for its regular and large-font layouts.
        holder.findViewById(android.R.id.switch_widget)?.isFocusable = true
        holder.findViewById(androidx.preference.R.id.switch_widget)?.isFocusable = true
    }

    fun render(enabled: Boolean, value: String) {
        isChecked = enabled
        isSelectable = enabled
        summary = if (enabled) value else context.getString(R.string.preview_cache_limit_unlimited)
    }
}
