package com.snaix.pikpak

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceViewHolder
import androidx.preference.SeslSwitchPreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class CacheSettingsFragment : PreferenceFragmentCompat() {
    private lateinit var warmDirectory: Preference
    private lateinit var warmPreviews: Preference
    private lateinit var sizeLimit: CacheLimitPreference
    private lateinit var countLimit: CacheLimitPreference
    private var pendingWarmup: CacheWarmupTarget? = null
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
        pendingWarmup = CacheWarmupTarget.entries.firstOrNull { it.name == pending }
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        val context = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(context).apply {
            category(R.string.ui_directory_cache).apply {
                warmDirectory = warmupPreference(CacheWarmupTarget.Directory, "cache_directory_now")
                addPreference(warmDirectory)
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
                warmPreviews = warmupPreference(CacheWarmupTarget.Previews, "cache_previews_now")
                addPreference(warmPreviews)
                sizeLimit = cacheLimit(PreviewCacheLimits.SIZE_ENABLED_KEY, PreviewCacheLimits.SIZE_KEY, R.string.preview_cache_size_limit)
                countLimit = cacheLimit(PreviewCacheLimits.COUNT_ENABLED_KEY, PreviewCacheLimits.COUNT_KEY, R.string.preview_cache_count_limit)
                addPreference(sizeLimit)
                addPreference(countLimit)
            }
            applySummaryColors()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        childFragmentManager.setFragmentResultListener(CACHE_ACTION_RESULT, viewLifecycleOwner) { _, result ->
            val key = result.getString(CACHE_ACTION_KEY) ?: return@setFragmentResultListener
            applyLimit(key, result.getInt(CACHE_ACTION_VALUE))
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(PreviewWarmupService.state, PreviewWarmupService.clearingDirectory) { _, _ -> Unit }
                    .collect { renderWarmup() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        requireContext().appearancePreferences().registerOnSharedPreferenceChangeListener(cacheChanges)
        renderWarmup()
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

    private fun warmupPreference(target: CacheWarmupTarget, preferenceKey: String) = Preference(requireContext()).apply {
        key = preferenceKey
        setTitle(target.title)
        isPersistent = false
        isIconSpaceReserved = false
        setOnPreferenceClickListener {
            val state = PreviewWarmupService.state.value
            if (state.running) {
                if (state.target == target) PreviewWarmupService.cancel(context)
            } else if (pendingWarmup == null) {
                if (Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingWarmup = target
                    requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else beginWarmup(target)
            }
            true
        }
    }

    private fun beginWarmup(target: CacheWarmupTarget) {
        runCatching { PreviewWarmupService.start(requireContext(), target) }
            .onFailure { Toast.makeText(requireContext(), R.string.ui_cache_start_failed, Toast.LENGTH_LONG).show() }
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
        render(warmPreviews, CacheWarmupTarget.Previews, available = images)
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
