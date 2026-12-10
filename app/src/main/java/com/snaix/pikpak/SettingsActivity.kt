package com.snaix.pikpak

import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.library.metadata.LibraryMetadataProvider
import com.snaix.pikpak.library.tmdb.validTmdbToken
import com.snaix.pikpak.player.MiniPlayerHostActivity
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.player.danmaku.addDanmakuSettings
import com.snaix.pikpak.player.danmaku.playbackSettingsSummary
import com.snaix.pikpak.player.video.VideoQualitySettings
import com.snaix.pikpak.player.video.frameInterpolationLabel
import com.snaix.pikpak.player.video.showVideoProcessingDefaults
import com.snaix.pikpak.settings.*
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.update.AUTO_APP_UPDATE_CHECK
import com.snaix.pikpak.update.AUTO_APP_UPDATE_DEFAULT
import com.snaix.pikpak.update.installedAppVersion
import com.snaix.pikpak.workspace.DrawerQuotaDensity
import com.snaix.pikpak.workspace.DrawerQuotaKind
import com.snaix.pikpak.workspace.DrawerQuotaPreferences
import com.snaix.pikpak.workspace.Page
import dev.oneuiproject.oneui.layout.ToolbarLayout

private const val SETTINGS_SECTION = "settings_section"
private const val LIBRARY_FOLDER_ID = "library_metadata_folder_id"
private const val LIBRARY_FOLDER_OWNER = "library_metadata_folder_owner"
private const val OPEN_DIRECTORY_CACHE = "open_directory_cache"
private const val NOTIFICATIONS = "app_notifications"

internal enum class SettingsSection(val title: Int, val summary: Int, val icon: Symbol) {
    Display(R.string.settings_display, R.string.settings_display_summary, Symbol.Sun),
    Playback(R.string.settings_playback, playbackSettingsSummary, Symbol.Play),
    Metadata(R.string.metadata_settings, R.string.metadata_settings_summary, Symbol.Movie),
    MetadataTmdb(R.string.metadata_tmdb, R.string.metadata_tmdb_language, Symbol.Movie),
    MetadataMetaTube(R.string.metadata_metatube, R.string.metadata_metatube_setup_summary, Symbol.Link),
    MetadataSite(R.string.site_address, R.string.site_help, Symbol.Link),
    MetadataThePornDb(R.string.metadata_theporndb, R.string.metadata_theporndb_setup_summary, Symbol.Link),
    LibraryFolders(R.string.library_metadata_folders, R.string.library_metadata_folders_summary, Symbol.Folder),
    LibraryFolderPolicy(R.string.library_metadata_folder_policy, R.string.library_metadata_folders_summary, Symbol.Folder),
    Tmdb(R.string.tmdb_settings, R.string.tmdb_settings_summary, Symbol.Movie),
    SystemIntegration(R.string.settings_system_integration, R.string.settings_system_integration_summary, Symbol.Document),
    Cache(R.string.settings_cache, R.string.settings_cache_summary, Symbol.Folder),
    Backup(R.string.backup_title, R.string.backup_settings_summary, Symbol.Clock),
    Cleanup(R.string.settings_cleanup, R.string.settings_cleanup_summary, Symbol.Trash),
    Developer(R.string.developer_options_title, R.string.developer_options_summary, Symbol.Settings),
}

internal fun settingsIntent(context: Context, section: SettingsSection): Intent =
    Intent(context, SettingsActivity::class.java).putExtra(SETTINGS_SECTION, section.name)

internal fun libraryMetadataFolderIntent(context: Context, access: PlaybackAccess, folderId: String): Intent =
    settingsIntent(context, SettingsSection.LibraryFolderPolicy)
        .putExtra(LIBRARY_FOLDER_ID, folderId).putExtra(LIBRARY_FOLDER_OWNER, access.owner)

internal fun Context.hasBundledTmdb() = validTmdbToken(getString(R.string.tmdb_app_read_token))

private fun Intent.opensBundledTmdbSettings(context: Context) =
    getStringExtra(SETTINGS_SECTION) == SettingsSection.Tmdb.name && context.hasBundledTmdb()

private fun Intent.settingsSection(context: Context): SettingsSection? {
    val value = getStringExtra(SETTINGS_SECTION)
    return SettingsSection.entries.firstOrNull { it.name == value }
        ?.takeUnless { it == SettingsSection.Developer && !DeveloperOptions.isEnabled(context) }
        ?.takeUnless { it == SettingsSection.Tmdb && context.hasBundledTmdb() }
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
        if (CoreRuntime.active == null) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.workspace_settings)
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).showBackButton(onBackPressedDispatcher::onBackPressed)
        afterAppUnlock {
            section = intent.settingsSection(this)
            if (savedInstanceState == null || intent.opensBundledTmdbSettings(this)) showSection() else updateTitle()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        afterAppUnlock {
            val folderChanged = this.intent.getStringExtra(LIBRARY_FOLDER_ID) != intent.getStringExtra(LIBRARY_FOLDER_ID) ||
                this.intent.getStringExtra(LIBRARY_FOLDER_OWNER) != intent.getStringExtra(LIBRARY_FOLDER_OWNER)
            setIntent(intent)
            val next = intent.settingsSection(this)
            if (section != next || intent.opensBundledTmdbSettings(this) ||
                (next == SettingsSection.LibraryFolderPolicy && folderChanged)) {
                section = next
                showSection()
            }
        }
    }

    private fun updateTitle() {
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).setTitle(
            if (section == SettingsSection.MetadataSite) intent.deviceSource.label else getString(section?.title ?: R.string.workspace_settings_title),
        )
    }

    internal fun showLibraryFolderTitle(name: String?) {
        if (section != SettingsSection.LibraryFolderPolicy) return
        if (name == null) updateTitle()
        else findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).setTitle(name)
    }

    private fun showSection() {
        updateTitle()
        val fragment = when (section) {
            SettingsSection.Cache -> CacheSettingsFragment()
            SettingsSection.Backup -> BackupSettingsFragment()
            SettingsSection.Cleanup -> CleanupSettingsFragment()
            SettingsSection.Metadata -> MediaMetadataSettingsFragment()
            SettingsSection.MetadataTmdb -> MediaMetadataSettingsFragment.provider(LibraryMetadataProvider.Tmdb)
            SettingsSection.MetadataMetaTube -> MediaMetadataSettingsFragment.provider(LibraryMetadataProvider.MetaTube)
            SettingsSection.MetadataSite -> DeviceSiteFragment()
            SettingsSection.MetadataThePornDb -> MediaMetadataSettingsFragment.provider(LibraryMetadataProvider.ThePornDb)
            SettingsSection.LibraryFolders -> LibraryFolderMetadataSettingsFragment()
            SettingsSection.LibraryFolderPolicy -> LibraryFolderMetadataSettingsFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(LibraryFolderMetadataSettingsFragment.FOLDER_DETAIL, true)
                    putString(LibraryFolderMetadataSettingsFragment.FOLDER_ID, intent.getStringExtra(LIBRARY_FOLDER_ID))
                    putString(LibraryFolderMetadataSettingsFragment.FOLDER_OWNER, intent.getStringExtra(LIBRARY_FOLDER_OWNER))
                }
            }
            SettingsSection.Tmdb -> TmdbSettingsFragment()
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
                SettingsSection.SystemIntegration -> addDocumentAccessSettings()
                SettingsSection.Developer -> addDeveloperSettings()
                else -> addOverview()
            }
            applySummaryColors()
        }
    }

    private fun PreferenceGroup.addOverview() {
        category(R.string.settings_experience_category).apply {
            settingsLink(SettingsSection.Display)
            settingsLink(SettingsSection.Playback)
            addWidgetPinAction()
        }
        category(R.string.settings_data_integration_category).apply {
            settingsLink(SettingsSection.Metadata)
            settingsLink(SettingsSection.SystemIntegration)
        }
        category(R.string.settings_storage_backup_category).apply {
            settingsLink(SettingsSection.Cache)
            settingsLink(SettingsSection.Backup)
            settingsLink(SettingsSection.Cleanup)
        }
        category(R.string.settings_privacy_notifications_category).addPrivacyAndNotificationSettings()
        category(R.string.app_update_category).addAboutAndUpdateSettings()
        settingsLink(SettingsSection.Developer)
        findPreference<Preference>(SettingsSection.Developer.name)?.isVisible = DeveloperOptions.isEnabled(context)
    }

    private fun PreferenceGroup.addWidgetPinAction() {
        addPreference(Preference(context).apply {
            key = "pin_continue_watching_widget"
            setTitle(R.string.widget_sections_title)
            setSummary(R.string.widget_sections_summary)
            isPersistent = false
            icon = context.icon(Symbol.Play, context.accentColor())
            setOnPreferenceClickListener {
                val manager = AppWidgetManager.getInstance(context)
                val provider = ComponentName(context, WorkspaceWidgetProvider::class.java)
                val requested = try {
                    manager.isRequestPinAppWidgetSupported && manager.requestPinAppWidget(provider,
                        android.os.Bundle().apply {
                            putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, WorkspaceWidget.preview(context))
                        }, null)
                } catch (_: IllegalStateException) {
                    false
                }
                if (!requested) Toast.makeText(context, R.string.settings_widget_pin_hint, Toast.LENGTH_LONG).show()
                true
            }
        })
    }

    private fun PreferenceGroup.addPrivacyAndNotificationSettings() {
        addPreference(SwitchPreferenceCompat(context).apply {
            key = "app_lock"
            setTitle(R.string.privacy_title)
            setSummary(R.string.privacy_summary)
            icon = context.icon(Symbol.Lock, context.accentColor())
            isPersistent = false
            val privacy = (requireActivity() as SettingsActivity).privacy
            isChecked = privacy.state.value.enabled
            setOnPreferenceChangeListener { _, enabled ->
                privacy.configure(enabled == true).also { saved ->
                    if (!saved) Toast.makeText(context, R.string.privacy_credential_required, Toast.LENGTH_LONG).show()
                }
            }
        })
        addPreference(Preference(context).apply {
            key = NOTIFICATIONS
            setTitle(R.string.ui_app_notifications)
            icon = context.icon(Symbol.Clock, context.accentColor())
            isPersistent = false
            setOnPreferenceClickListener {
                openNotificationSettings()
                true
            }
        })
    }

    private fun PreferenceGroup.addDocumentAccessSettings() {
        addPreference(SwitchPreferenceCompat(context).apply {
            key = "drive_documents"
            setTitle(R.string.drive_documents_title)
            setSummary(R.string.drive_documents_summary)
            icon = context.icon(Symbol.Document, context.accentColor())
            isPersistent = false
            val documents = (requireActivity().application as DroidApplication).driveDocuments
            isChecked = documents.enabled
            setOnPreferenceChangeListener { _, value -> documents.setEnabled(value == true) }
        })
    }

    private fun PreferenceGroup.addAboutAndUpdateSettings() {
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
            summary = CoreRuntime.active?.description ?: getString(R.string.core_setup_needed)
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                startActivity(Intent(context, CoreSettingsActivity::class.java))
                true
            }
        })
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
            val pages = listOf(Page.Files, Page.Library)
            key = APPEARANCE_STARTUP_PAGE
            setTitle(R.string.workspace_settings_startup_page)
            setDialogTitle(R.string.workspace_settings_startup_page)
            entries = arrayOf(getString(R.string.drawer_drive_destination), getString(R.string.library_title))
            entryValues = pages.map(Page::name).toTypedArray()
            setDefaultValue(Page.Files.name)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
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
        category(R.string.settings_library_display_category).apply {
            addPreference(SwitchPreferenceCompat(context).apply {
                key = LIBRARY_NSFW_IN_WATCHING
                setTitle(R.string.library_nsfw_in_watching)
                setDefaultValue(false)
                isIconSpaceReserved = false
            })
            addPreference(SwitchPreferenceCompat(context).apply {
                key = LIBRARY_NSFW_EXPANDED_DEFAULT
                setTitle(R.string.library_nsfw_expanded_default)
                setDefaultValue(false)
                isIconSpaceReserved = false
            })
        }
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
