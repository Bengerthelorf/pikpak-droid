package com.snaix.pikpak

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import dev.oneuiproject.oneui.layout.ToolbarLayout

private const val SETTINGS_SECTION = "settings_section"
private const val OPEN_DIRECTORY_CACHE = "open_directory_cache"
private const val NOTIFICATIONS = "app_notifications"

internal enum class SettingsSection(val title: Int, val summary: Int, val icon: Symbol) {
    Display(R.string.settings_display, R.string.settings_display_summary, Symbol.Sun),
    Playback(R.string.settings_playback, R.string.settings_playback_summary, Symbol.Play),
    Cache(R.string.settings_cache, R.string.settings_cache_summary, Symbol.Folder),
    Cleanup(R.string.settings_cleanup, R.string.settings_cleanup_summary, Symbol.Trash),
    Developer(R.string.developer_options_title, R.string.developer_options_summary, Symbol.Settings),
}

internal fun settingsIntent(context: Context, section: SettingsSection): Intent =
    Intent(context, SettingsActivity::class.java).putExtra(SETTINGS_SECTION, section.name)

private fun Intent.settingsSection(context: Context): SettingsSection? {
    val value = getStringExtra(SETTINGS_SECTION)
    return SettingsSection.entries.firstOrNull { it.name == value }
        ?.takeUnless { it == SettingsSection.Developer && !DeveloperOptions.isEnabled(context) }
        ?: SettingsSection.Cache.takeIf { getBooleanExtra(OPEN_DIRECTORY_CACHE, false) }
}

internal fun PreferenceGroup.applySummaryColors() {
    val supporting = context.contentTextColors(secondary = true) ?: return
    for (index in 0 until preferenceCount) {
        val child = getPreference(index)
        if (child is PreferenceGroup) child.applySummaryColors() else child.seslSetSummaryColor(supporting)
    }
}

internal fun PreferenceGroup.category(title: Int): PreferenceCategory =
    PreferenceCategory(context).also { category ->
        category.setTitle(title)
        addPreference(category)
    }

internal fun PreferenceGroup.settingsLink(section: SettingsSection) = addPreference(Preference(context).apply {
    key = section.name
    setTitle(section.title)
    setSummary(section.summary)
    isPersistent = false
    icon = context.icon(section.icon, context.accentColor())
    setOnPreferenceClickListener {
        context.startActivity(settingsIntent(context, section))
        true
    }
})

class SettingsActivity : MiniPlayerHostActivity() {
    private var section: SettingsSection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        section = intent.settingsSection(this)
        setContentView(R.layout.workspace_settings)
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).showBackButton(onBackPressedDispatcher::onBackPressed)
        if (savedInstanceState == null) showSection() else updateTitle()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val next = intent.settingsSection(this)
        if (section == next) return
        section = next
        showSection()
    }

    private fun updateTitle() {
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).setTitle(
            getString(section?.title ?: R.string.workspace_settings_title),
        )
    }

    private fun showSection() {
        updateTitle()
        val fragment = when (section) {
            SettingsSection.Cache -> CacheSettingsFragment()
            SettingsSection.Cleanup -> CleanupSettingsFragment()
            else -> WorkspacePreferencesFragment()
        }
        supportFragmentManager.beginTransaction().replace(R.id.workspace_settings_preferences, fragment).commitNow()
    }
}

class WorkspacePreferencesFragment : PreferenceFragmentCompat() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        val context = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(context).apply {
            when (requireActivity().intent.settingsSection(context)) {
                SettingsSection.Display -> addDisplaySettings()
                SettingsSection.Playback -> addPlaybackSettings()
                SettingsSection.Developer -> addDeveloperSettings()
                else -> addOverview()
            }
            applySummaryColors()
        }
    }

    private fun PreferenceGroup.addOverview() {
        SettingsSection.entries.forEach { settingsLink(it) }
        findPreference<Preference>(SettingsSection.Developer.name)?.isVisible = DeveloperOptions.isEnabled(context)
        addPreference(Preference(context).apply {
            key = NOTIFICATIONS
            setTitle(R.string.ui_cache_progress_notification)
            icon = context.icon(Symbol.Clock, context.accentColor())
            isPersistent = false
            setOnPreferenceClickListener {
                openNotificationSettings()
                true
            }
        })
        category(R.string.app_update_category).apply {
            addPreference(Preference(context).apply {
                key = "about_app"
                title = getString(R.string.about_app_title, getString(R.string.app_name))
                summary = context.installedAppVersion().name
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    startActivity(Intent(context, AboutActivity::class.java))
                    true
                }
            })
            addPreference(SwitchPreferenceCompat(context).apply {
                key = AUTO_APP_UPDATE_CHECK
                setTitle(R.string.app_update_auto_check)
                setSummary(R.string.app_update_auto_check_summary)
                setDefaultValue(AUTO_APP_UPDATE_DEFAULT)
                isIconSpaceReserved = false
            })
            addPreference(Preference(context).apply {
                title = "PikPak Core"
                val core = CoreRuntime.active
                summary = getString(if (core.sha256.isEmpty()) R.string.ui_bundled_core_version else R.string.ui_standalone_core_version,
                    core.description)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    startActivity(Intent(context, CoreSettingsActivity::class.java))
                    true
                }
            })
        }
    }

    private fun PreferenceGroup.addDisplaySettings() {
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
        category(R.string.drawer_quota_category).apply {
            addPreference(MultiSelectListPreference(context).apply {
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
            addPreference(ListPreference(context).apply {
                key = DrawerQuotaPreferences.DENSITY_KEY
                setTitle(R.string.drawer_quota_density)
                setDialogTitle(R.string.drawer_quota_density)
                entries = DrawerQuotaDensity.entries.map { getString(it.labelRes) }.toTypedArray()
                entryValues = DrawerQuotaDensity.entries.map { it.name }.toTypedArray()
                setDefaultValue(DrawerQuotaDensity.Simple.name)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            })
        }
    }

    private fun PreferenceScreen.addPlaybackSettings() {
        val video = VideoQualitySettings(context.appearancePreferences())
        addPreference(Preference(context).apply {
            key = "player_video_processing"
            setTitle(R.string.video_processing_title)
            isPersistent = false
            isIconSpaceReserved = false
            fun updateSummary() {
                summary = buildList {
                    add(getString(R.string.video_mode_button, getString(video.mode.label)))
                    add(getString(R.string.video_frame_interpolation) + " · " + context.frameInterpolationLabel(video.frameMultiplier))
                    if (video.sharpen) add(getString(R.string.video_sharpen))
                }.joinToString("\n")
            }
            updateSummary()
            setOnPreferenceClickListener {
                showVideoProcessingDefaults(context, video, ::updateSummary)
                true
            }
        })
        addDanmakuSettings(this)
    }

    private fun PreferenceScreen.addDeveloperSettings() {
        addPreference(SwitchPreferenceCompat(context).apply {
            key = DeveloperOptions.ENABLED
            setTitle(R.string.developer_options_title)
            isIconSpaceReserved = false
            setOnPreferenceChangeListener { _, enabled ->
                if (enabled == false) requireActivity().finish()
                true
            }
        })
        category(R.string.settings_playback).apply {
            addPreference(SwitchPreferenceCompat(context).apply {
                key = DeveloperOptions.SOURCE_INFO
                setTitle(R.string.developer_source_info)
                setSummary(R.string.developer_source_info_summary)
                isIconSpaceReserved = false
            })
            addPreference(SwitchPreferenceCompat(context).apply {
                key = DeveloperOptions.PLAYBACK_STATS
                setTitle(R.string.developer_playback_stats)
                setSummary(R.string.developer_playback_stats_summary)
                isIconSpaceReserved = false
            })
        }
    }

    override fun onResume() {
        super.onResume()
        findPreference<Preference>(SettingsSection.Developer.name)?.isVisible = DeveloperOptions.isEnabled(requireContext())
        val notifications = findPreference<Preference>(NOTIFICATIONS) ?: return
        val manager = requireContext().getSystemService(NotificationManager::class.java)
        notifications.summary = when {
            !manager.areNotificationsEnabled() -> getString(R.string.ui_notification_disabled_hint)
            Build.VERSION.SDK_INT >= 36 && !manager.canPostPromotedNotifications() -> getString(R.string.ui_notification_promoted_hint)
            Build.VERSION.SDK_INT >= 36 && Build.MANUFACTURER.equals("samsung", true) -> getString(R.string.ui_notification_nowbar_hint)
            else -> getString(R.string.ui_notification_action_hint)
        }
    }

    private fun openNotificationSettings() {
        val context = requireContext()
        val manager = context.getSystemService(NotificationManager::class.java)
        val action = if (Build.VERSION.SDK_INT >= 36 && manager.areNotificationsEnabled()) Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS
            else Settings.ACTION_APP_NOTIFICATION_SETTINGS
        try {
            startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
}
