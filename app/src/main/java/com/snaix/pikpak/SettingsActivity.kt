package com.snaix.pikpak

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceViewHolder
import androidx.preference.SeslSwitchPreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import dev.oneuiproject.oneui.layout.ToolbarLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal const val OPEN_DIRECTORY_CACHE = "open_directory_cache"

internal fun PreferenceGroup.applySummaryColors() {
    val supporting = context.contentTextColors(secondary = true) ?: return
    for (index in 0 until preferenceCount) {
        val child = getPreference(index)
        if (child is PreferenceGroup) child.applySummaryColors() else child.seslSetSummaryColor(supporting)
    }
}

class SettingsActivity : MiniPlayerHostActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.workspace_settings)
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).apply {
            setTitle(getString(R.string.workspace_settings_title))
            showBackButton(onBackPressedDispatcher::onBackPressed)
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.workspace_settings_preferences, WorkspacePreferencesFragment())
                .commitNow()
        }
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
}

class WorkspacePreferencesFragment : PreferenceFragmentCompat() {
    private lateinit var forgetPassword: Preference
    private lateinit var warmDirectory: Preference
    private lateinit var warmPreviews: Preference
    private var pendingWarmup: CacheWarmupTarget? = null
    private lateinit var notifications: Preference
    private lateinit var sizeLimit: CacheLimitPreference
    private lateinit var countLimit: CacheLimitPreference
    private lateinit var clearPreviews: Preference
    private val previewDisk by lazy { PreviewDiskCache(requireContext().applicationContext) { null } }
    private var usageRevision = 0L
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (isAdded) {
            renderNotificationSettings()
            val target = pendingWarmup
            pendingWarmup = null
            if (target != null) beginWarmup(target)
        }
    }
    private val cacheChanges = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (key) {
            APPEARANCE_PREVIEW_CACHE -> renderCache()
            PreviewCacheLimits.SIZE_KEY, PreviewCacheLimits.COUNT_KEY -> renderLimits()
            PreviewCacheLimits.SIZE_ENABLED_KEY, PreviewCacheLimits.COUNT_ENABLED_KEY -> {
                renderLimits()
                PreviewWarmupService.resetFinishedState()
                if (prefs.getBoolean(key, true)) refreshPreviewUsage(clearing = false)
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val pending = savedInstanceState?.getString(PENDING_CACHE_TARGET)
        pendingWarmup = CacheWarmupTarget.entries.firstOrNull { it.name == pending }
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        val context = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(context).apply {
            addPreference(Preference(context).apply {
                key = "app_language"
                setTitle(R.string.app_language_title)
                isPersistent = false
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    AppLanguages.open(requireActivity() as AppCompatActivity)
                    true
                }
            })
            addPreference(ListPreference(context).apply {
                key = APPEARANCE_THEME
                setTitle(R.string.workspace_settings_appearance)
                setDialogTitle(R.string.workspace_settings_appearance)
                entries = ThemeMode.entries.map(ThemeMode::label).toTypedArray()
                entryValues = ThemeMode.entries.map(ThemeMode::name).toTypedArray()
                setDefaultValue(ThemeMode.System.name)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            })
            addPreference(SwitchPreferenceCompat(context).apply {
                key = APPEARANCE_THUMBNAILS
                setTitle(R.string.workspace_settings_thumbnails)
                setSummary(R.string.workspace_settings_thumbnails_description)
                setDefaultValue(true)
                isIconSpaceReserved = false
            })
            val videoSettings = VideoQualitySettings(context.appearancePreferences())
            addPreference(Preference(context).apply {
                key = "player_video_processing"
                setTitle(R.string.video_processing_title)
                isPersistent = false
                isIconSpaceReserved = false
                fun updateSummary() {
                    summary = getString(R.string.video_mode_button, getString(videoSettings.mode.label)) + "\n" +
                        getString(R.string.video_frame_interpolation) + " · " +
                        context.frameInterpolationLabel(videoSettings.frameMultiplier)
                }
                updateSummary()
                setOnPreferenceClickListener {
                    showVideoProcessingDefaults(context, videoSettings) { updateSummary() }
                    true
                }
            })
            addDanmakuSettings(this)
            val drawer = PreferenceCategory(context).apply { setTitle(R.string.drawer_quota_category) }
            addPreference(drawer)
            drawer.addPreference(MultiSelectListPreference(context).apply {
                key = DrawerQuotaPreferences.VISIBLE_KEY
                setTitle(R.string.drawer_quota_selection)
                setDialogTitle(R.string.drawer_quota_selection)
                entries = DrawerQuotaKind.entries.map { getString(it.labelRes) }.toTypedArray()
                entryValues = DrawerQuotaKind.entries.map { it.name }.toTypedArray()
                setDefaultValue(DrawerQuotaPreferences.defaultVisible)
                summaryProvider = Preference.SummaryProvider<MultiSelectListPreference> { preference ->
                    DrawerQuotaKind.entries.filter { it.name in preference.values }.joinToString(" · ") { getString(it.labelRes) }
                        .ifEmpty { getString(R.string.drawer_quota_none) }
                }
                isIconSpaceReserved = false
            })
            drawer.addPreference(ListPreference(context).apply {
                key = DrawerQuotaPreferences.DENSITY_KEY
                setTitle(R.string.drawer_quota_density)
                setDialogTitle(R.string.drawer_quota_density)
                entries = DrawerQuotaDensity.entries.map { getString(it.labelRes) }.toTypedArray()
                entryValues = DrawerQuotaDensity.entries.map { it.name }.toTypedArray()
                setDefaultValue(DrawerQuotaDensity.Simple.name)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            })
            val directoryCache = PreferenceCategory(context).apply { setTitle(R.string.ui_directory_cache) }
            addPreference(directoryCache)
            warmDirectory = warmupPreference(CacheWarmupTarget.Directory)
            directoryCache.addPreference(warmDirectory)
            directoryCache.addPreference(SwitchPreferenceCompat(context).apply {
                key = DRIVE_FOLDER_STATS
                setTitle(R.string.workspace_settings_folder_stats)
                setSummary(R.string.workspace_settings_folder_stats_description)
                setDefaultValue(true)
                isIconSpaceReserved = false
            })
            directoryCache.addPreference(Preference(context).apply {
                key = "clear_drive_search_index"
                setTitle(R.string.search_clear_index)
                setSummary(R.string.search_clear_index_summary)
                isPersistent = false
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    val app = context.applicationContext
                    viewLifecycleOwner.lifecycleScope.launch {
                        val message = try {
                            withContext(Dispatchers.IO) {
                                val history = TransferHistory(app)
                                history.withOwner {
                                    DriveSearchCache(app).clearAccountIndex(CloudApi(app), history.verifiedAccountScope() != null)
                                }
                            }
                            appString(R.string.search_index_cleared)
                        } catch (error: Exception) {
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            appString(R.string.search_clear_failed)
                        }
                        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            })
            val previewCache = PreferenceCategory(context).apply { setTitle(R.string.ui_preview_cache) }
            addPreference(previewCache)
            previewCache.addPreference(SwitchPreferenceCompat(context).apply {
                key = APPEARANCE_PREVIEW_CACHE
                setTitle(R.string.workspace_settings_preview_cache)
                setSummary(R.string.workspace_settings_preview_cache_description)
                setDefaultValue(false)
                isIconSpaceReserved = false
            })
            warmPreviews = warmupPreference(CacheWarmupTarget.Previews)
            previewCache.addPreference(warmPreviews)
            sizeLimit = cacheLimit(PreviewCacheLimits.SIZE_ENABLED_KEY, PreviewCacheLimits.SIZE_KEY, R.string.preview_cache_size_limit)
            countLimit = cacheLimit(PreviewCacheLimits.COUNT_ENABLED_KEY, PreviewCacheLimits.COUNT_KEY, R.string.preview_cache_count_limit)
            clearPreviews = Preference(context).apply {
                key = CLEAR_PREVIEW_CACHE
                setTitle(R.string.preview_cache_clear)
                isPersistent = false
                isIconSpaceReserved = false
                setOnPreferenceClickListener { openCacheDialog(CLEAR_PREVIEW_CACHE) }
            }
            previewCache.addPreference(sizeLimit)
            previewCache.addPreference(countLimit)
            previewCache.addPreference(clearPreviews)
            notifications = Preference(context).apply {
                title = getString(R.string.ui_cache_progress_notification)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val intent = if (Build.VERSION.SDK_INT >= 36 && manager.areNotificationsEnabled())
                        Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                    else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    try {
                        startActivity(intent)
                    } catch (_: android.content.ActivityNotFoundException) {
                        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    }
                    true
                }
            }
            addPreference(notifications)
            forgetPassword = Preference(context).apply {
                title = getString(R.string.ui_forget_password)
                summary = getString(R.string.ui_forget_password_description)
                isPersistent = false
                isIconSpaceReserved = false
                isVisible = false
                setOnPreferenceClickListener {
                    val app = context.applicationContext
                    viewLifecycleOwner.lifecycleScope.launch {
                        val cleared = withContext(Dispatchers.IO) {
                            runCatching { TransferHistory(app).withOwner { DeviceSignInStore(app).clear() } }.isSuccess
                        }
                        if (cleared) forgetPassword.isVisible = false
                        Toast.makeText(app, if (cleared) getString(R.string.ui_password_forgotten) else getString(R.string.ui_forget_password_failed), Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
            addPreference(forgetPassword)
            val about = PreferenceCategory(context).apply { setTitle(R.string.app_update_category) }
            addPreference(about)
            about.addPreference(Preference(context).apply {
                key = "about_app"
                title = getString(R.string.about_app_title, getString(R.string.app_name))
                summary = context.installedAppVersion().name
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    startActivity(Intent(context, AboutActivity::class.java))
                    true
                }
            })
            about.addPreference(SwitchPreferenceCompat(context).apply {
                key = AUTO_APP_UPDATE_CHECK
                setTitle(R.string.app_update_auto_check)
                setSummary(R.string.app_update_auto_check_summary)
                setDefaultValue(AUTO_APP_UPDATE_DEFAULT)
                isIconSpaceReserved = false
            })
            about.addPreference(Preference(context).apply {
                title = "PikPak Core"
                val core = CoreRuntime.active
                summary = getString(if (core.sha256.isEmpty()) R.string.ui_bundled_core_version else R.string.ui_standalone_core_version,
                    core.description)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    startActivity(android.content.Intent(context, CoreSettingsActivity::class.java))
                    true
                }
            })
            applySummaryColors()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (activity?.intent?.getBooleanExtra(OPEN_DIRECTORY_CACHE, false) == true) {
            scrollToPreference(warmDirectory)
        }
        val disk = previewDisk
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            forgetPassword.isVisible = withContext(Dispatchers.IO) {
                runCatching { TransferHistory(app).withOwner { DeviceSignInStore(app).hasSavedPassword() } }.getOrDefault(false)
            }
        }
        childFragmentManager.setFragmentResultListener(CACHE_ACTION_RESULT, viewLifecycleOwner) { _, result ->
            applyCacheAction(result.getString(CACHE_ACTION_KEY) ?: return@setFragmentResultListener, result.getInt(CACHE_ACTION_VALUE))
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { PreviewWarmupService.state.collect { renderCache() } }
                PreviewWarmupService.state.map { it.running }.distinctUntilChanged().collectLatest { running ->
                    do {
                        val revision = usageRevision
                        val usage = try { withContext(Dispatchers.IO) { disk.usage() } } catch (_: IOException) { null }
                        if (revision == usageRevision) {
                            if (usage != null) showUsage(usage) else clearPreviews.setSummary(R.string.preview_cache_usage_unavailable)
                        }
                        if (running) delay(3000)
                    } while (running)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        requireContext().appearancePreferences().registerOnSharedPreferenceChangeListener(cacheChanges)
        renderCache()
        renderLimits()
        renderNotificationSettings()
    }

    override fun onPause() {
        requireContext().appearancePreferences().unregisterOnSharedPreferenceChangeListener(cacheChanges)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PENDING_CACHE_TARGET, pendingWarmup?.name)
    }

    private fun warmupPreference(target: CacheWarmupTarget) = Preference(requireContext()).apply {
        key = if (target == CacheWarmupTarget.Directory) "cache_directory_now" else "cache_previews_now"
        setTitle(target.title)
        isPersistent = false
        isIconSpaceReserved = false
        setOnPreferenceClickListener {
            val state = PreviewWarmupService.state.value
            if (state.running) {
                if (state.target == target) PreviewWarmupService.cancel(context)
            } else if (pendingWarmup == null) {
                if (Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    pendingWarmup = target
                    requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else beginWarmup(target)
            }
            true
        }
    }

    private fun beginWarmup(target: CacheWarmupTarget) {
        runCatching { PreviewWarmupService.start(requireContext(), target) }
            .onFailure { Toast.makeText(requireContext(), getString(R.string.ui_cache_start_failed), Toast.LENGTH_LONG).show() }
    }

    private fun cacheLimit(enabledKey: String, valueKey: String, titleRes: Int) = CacheLimitPreference(requireContext()).apply {
        key = enabledKey
        setTitle(titleRes)
        setDefaultValue(true)
        isIconSpaceReserved = false
        setOnPreferenceClickListener { isChecked && openCacheDialog(valueKey) }
    }

    private fun openCacheDialog(key: String): Boolean {
        PreviewCacheSettingsDialog.newInstance(key).show(childFragmentManager, CACHE_ACTION_RESULT)
        return true
    }

    private fun renderLimits() {
        val limits = PreviewCacheLimits.read(requireContext().appearancePreferences())
        sizeLimit.render(limits.sizeEnabled, getString(R.string.preview_cache_mib, limits.maxMiB))
        countLimit.render(limits.countEnabled, getString(R.string.preview_cache_count, limits.maxEntries))
    }

    private fun CacheLimitPreference.render(enabled: Boolean, value: String) {
        isChecked = enabled
        isSelectable = enabled
        summary = if (enabled) value else getString(R.string.preview_cache_limit_unlimited)
    }

    private fun showUsage(usage: PreviewCacheUsage) {
        val amount = when {
            usage.bytes < 1024L -> getString(R.string.preview_cache_used_bytes, usage.bytes)
            usage.bytes < 1024L * 1024 -> getString(R.string.preview_cache_used_kib, usage.bytes / 1024.0)
            else -> getString(R.string.preview_cache_used_mib, usage.bytes / (1024.0 * 1024))
        }
        clearPreviews.summary = getString(R.string.preview_cache_usage, amount, usage.entries)
    }

    private fun applyCacheAction(key: String, value: Int) {
        val clearing = key == CLEAR_PREVIEW_CACHE
        if (!clearing) {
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
        }
        refreshPreviewUsage(clearing)
    }

    private fun refreshPreviewUsage(clearing: Boolean) {
        val app = requireContext().applicationContext
        val disk = previewDisk
        val revision = ++usageRevision
        viewLifecycleOwner.lifecycleScope.launch {
            val usage = try {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (clearing) PreviewWarmupService.clearPreviewCache(app) else disk.applyLimits()
                }
            } catch (_: IOException) {
                Toast.makeText(app, R.string.preview_cache_cleanup_failed, Toast.LENGTH_LONG).show()
                clearPreviews.setSummary(R.string.preview_cache_usage_unavailable)
                return@launch
            }
            if (revision == usageRevision) {
                usageRevision++
                showUsage(usage)
                if (clearing && usage.entries == 0) Toast.makeText(app, R.string.preview_cache_cleared, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderCache() {
        val images = requireContext().appearancePreferences().getBoolean(APPEARANCE_PREVIEW_CACHE, false)
        val state = PreviewWarmupService.state.value
        fun render(preference: Preference, target: CacheWarmupTarget, available: Boolean) {
            val selected = state.target == target
            val active = selected && state.running
            preference.setTitle(if (active) R.string.ui_stop_cache else target.title)
            preference.isEnabled = active || !state.running && available
            preference.summary = when {
                selected && state.summary.isNotBlank() -> state.summary
                available -> getString(target.description)
                else -> getString(R.string.ui_cache_previews_disabled_hint)
            }
        }
        render(warmDirectory, CacheWarmupTarget.Directory, available = true)
        render(warmPreviews, CacheWarmupTarget.Previews, available = images)
        findPreference<Preference>("clear_drive_search_index")?.isEnabled = !state.running
    }

    private fun renderNotificationSettings() {
        val manager = requireContext().getSystemService(NotificationManager::class.java)
        notifications.summary = when {
            !manager.areNotificationsEnabled() -> getString(R.string.ui_notification_disabled_hint)
            Build.VERSION.SDK_INT >= 36 && !manager.canPostPromotedNotifications() -> getString(R.string.ui_notification_promoted_hint)
            Build.VERSION.SDK_INT >= 36 && Build.MANUFACTURER.equals("samsung", true) -> getString(R.string.ui_notification_nowbar_hint)
            else -> getString(R.string.ui_notification_action_hint)
        }
    }

    private companion object {
        const val PENDING_CACHE_TARGET = "pending_cache_target"
    }
}
