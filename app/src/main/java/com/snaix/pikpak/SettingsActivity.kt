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
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
import com.snaix.pikpak.player.PlaybackQuality
import com.snaix.pikpak.player.danmaku.addDanmakuSettings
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
import dev.oneuiproject.oneui.ktx.provideSummary
import com.snaix.pikpak.workspace.DrawerQuotaPreferences
import com.snaix.pikpak.workspace.Page
import dev.oneuiproject.oneui.layout.ToolbarLayout

private const val SETTINGS_SECTION = "settings_section"
private const val LIBRARY_FOLDER_ID = "library_metadata_folder_id"
private const val LIBRARY_FOLDER_OWNER = "library_metadata_folder_owner"
private const val OPEN_DIRECTORY_CACHE = "open_directory_cache"
private const val NOTIFICATIONS = "app_notifications"

internal enum class SettingsSection(val title: Int, val summary: Int, val icon: Symbol) {
    Navigation(R.string.settings_nav, R.string.nav_hint, Symbol.ViewOptions),
    Sync(R.string.settings_sync, R.string.sync_hint, Symbol.Refresh),
    Library(R.string.library_title, R.string.lib_hint, Symbol.OfflineLibrary),
    Display(R.string.settings_display, R.string.settings_display_summary, Symbol.Sun),
    Playback(R.string.settings_playback, R.string.settings_playback_summary, Symbol.Play),
    MetadataTmdb(R.string.metadata_tmdb, R.string.metadata_tmdb_language, Symbol.Movie),
    MetadataMetaTube(R.string.metadata_metatube, R.string.metadata_metatube_setup_summary, Symbol.Link),
    MetadataSites(R.string.local_sites, R.string.local_engine, Symbol.Link),
    MetadataSite(R.string.site_address, R.string.site_help, Symbol.Link),
    MetadataThePornDb(R.string.metadata_theporndb, R.string.metadata_theporndb_setup_summary, Symbol.Link),
    LibraryFolders(R.string.library_metadata_folders, R.string.library_metadata_folders_summary, Symbol.Folder),
    LibraryFolderPolicy(R.string.library_metadata_folder_policy, R.string.library_metadata_folders_summary, Symbol.Folder),
    Tmdb(R.string.tmdb_settings, R.string.tmdb_settings_summary, Symbol.Movie),
    SystemIntegration(R.string.system_group, R.string.system_hint, Symbol.GridView),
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
    if (value == "Metadata") return SettingsSection.Library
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
        setContentView(R.layout.workspace_settings)
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).showBackButton(onBackPressedDispatcher::onBackPressed)
        addMenuProvider(object : androidx.core.view.MenuProvider {
            override fun onCreateMenu(menu: android.view.Menu, inflater: android.view.MenuInflater) {
                if (section != null) return
                menu.add(R.string.preferences_search).apply {
                    icon = this@SettingsActivity.toolbarIcon(Symbol.Search)
                    setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
                    setOnMenuItemClickListener {
                        (supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences) as? WorkspacePreferencesFragment)
                            ?.searchPreferences()
                        true
                    }
                }
            }

            override fun onMenuItemSelected(item: android.view.MenuItem) = false
        })
        lifecycleScope.launch {
            (application as DroidApplication).awaitCore()
            lifecycle.withResumed {
                if (CoreRuntime.active == null) {
                    startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
                    finish()
                } else afterAppUnlock {
                    section = intent.settingsSection(this@SettingsActivity)
                    if (supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences) == null ||
                        intent.opensBundledTmdbSettings(this@SettingsActivity)) showSection() else updateTitle()
                }
            }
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

    internal fun updateTitle() {
        val title = if (section == SettingsSection.MetadataSite) intent.deviceSource(this)?.label else null
        val layout = findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar)
        layout.setTitle(title ?: getString(section?.title ?: R.string.workspace_settings_title))
        invalidateOptionsMenu()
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
            SettingsSection.Library -> MediaMetadataSettingsFragment()
            SettingsSection.MetadataTmdb -> MediaMetadataSettingsFragment.provider(LibraryMetadataProvider.Tmdb)
            SettingsSection.MetadataMetaTube -> MediaMetadataSettingsFragment.provider(LibraryMetadataProvider.MetaTube)
            SettingsSection.MetadataSites -> MediaMetadataSettingsFragment.provider(LibraryMetadataProvider.MetaTube).apply {
                requireArguments().putBoolean("sites", true)
            }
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
        intent.getStringExtra("focusPreference")?.let { key ->
            findViewById<android.view.View>(R.id.workspace_settings_preferences).post {
                if (fragment.isAdded && fragment.view != null) fragment.highlightPreference(key)
            }
        }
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
                SettingsSection.Navigation -> addNavigationSettings()
                SettingsSection.Sync -> {
                    category(R.string.sync_protection).apply {
                        metadataAction("sync_password", R.string.sync_password) {}
                        metadataAction("clear_backups", R.string.clear_backups) {}
                    }
                    category(R.string.sync_options).apply {
                        addPreference(SwitchPreferenceCompat(context).apply {
                            key = "personal_auto"
                            isPersistent = false
                            isIconSpaceReserved = false
                            setTitle(R.string.auto_personal)
                        })
                        metadataAction("personal_options", R.string.sync_scope) {}
                        metadataAction("device_review", R.string.sync_review) {}
                        addPersonalSyncAction()
                        metadataAction("personal_history", R.string.sync_archive) {}
                    }
                }
                SettingsSection.SystemIntegration -> {
                    addWidgetPinAction()
                    addDocumentAccessSettings()
                }
                SettingsSection.Developer -> addDeveloperSettings()
                else -> addOverview()
            }
            applySummaryColors()
        }
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindPersonalSync(preferenceScreen)

    }

    private fun PreferenceGroup.addOverview() {
        category(R.string.settings_general).apply {
            settingsLink(SettingsSection.Display)
            settingsLink(SettingsSection.Navigation)
            settingsLink(SettingsSection.SystemIntegration)
        }
        category(R.string.settings_media).apply {
            settingsLink(SettingsSection.Library)
            settingsLink(SettingsSection.Playback)
        }
        category(R.string.settings_data).apply {
            settingsLink(SettingsSection.Sync)
            settingsLink(SettingsSection.Backup)
            settingsLink(SettingsSection.Cache)
        }
        category(R.string.settings_privacy_notifications_category).addPrivacyAndNotificationSettings()
        category(R.string.app_update_category).addAboutAndUpdateSettings()
        settingsLink(SettingsSection.Developer)
        findPreference<Preference>(SettingsSection.Developer.name)?.isVisible = DeveloperOptions.isEnabled(context)
    }

    private fun PreferenceGroup.addPersonalSyncAction() {
        addPreference(Preference(context).apply {
            key = "personal_now"
            setTitle(R.string.personal_sync_title)
            setSummary(R.string.personal_sync_hint)
            isIconSpaceReserved = false
            isPersistent = false
            setOnPreferenceClickListener {
                val model = (requireActivity().application as DroidApplication).cloudModel
                val session = model.accountSession()
                if (session == null) {
                    Toast.makeText(context, R.string.watch_requires_signin, Toast.LENGTH_SHORT).show()
                } else viewLifecycleOwner.lifecycleScope.launch {
                    isEnabled = false
                    setSummary(R.string.metadata_source_syncing)
                    try {
                        model.syncPersonalData()
                        if (model.isCurrentAccount(session)) setSummary(R.string.personal_sync_done)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        if (model.isCurrentAccount(session)) summary =
                            getString(R.string.sync_problem)
                    } finally {
                        if (!model.isCurrentAccount(session)) setSummary(R.string.personal_sync_hint)
                        isEnabled = model.accountSession()?.let(model.accountDataSync::unlocked) == true
                    }
                }
                true
            }
        })
    }

    private fun PreferenceGroup.addWidgetPinAction() {
        addPreference(Preference(context).apply {
            key = "pin_continue_watching_widget"
            setTitle(R.string.widget_add)
            isPersistent = false
            icon = context.icon(Symbol.GridView, context.accentColor())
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
            icon = context.icon(Symbol.Person, context.accentColor())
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
            icon = context.icon(Symbol.Refresh, context.accentColor())
        })
        addPreference(Preference(context).apply {
            key = "core"
            title = "PikPak Core"
            summary = CoreRuntime.active?.description?.substringBefore(" · ") ?: getString(R.string.core_setup_needed)
            icon = context.icon(Symbol.Settings, context.accentColor())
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
            key = APPEARANCE_THEME
            setTitle(R.string.settings_light_dark)
            setDialogTitle(R.string.settings_light_dark)
            entries = ThemeMode.entries.map(ThemeMode::label).toTypedArray()
            entryValues = ThemeMode.entries.map(ThemeMode::name).toTypedArray()
            setDefaultValue(ThemeMode.System.name)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })
        // An active Samsung overlay owns the palette, including dialogs and switches.
        if (android.os.Build.VERSION.SDK_INT >= 31 && !context.hasOneUiPalette()) addPreference(SwitchPreferenceCompat(context).apply {
            key = APPEARANCE_SYSTEM_COLORS
            setTitle(R.string.settings_system_colors)
            setSummaryOn(R.string.settings_palette_system)
            setSummaryOff(R.string.settings_palette_blue)
            setDefaultValue(true)
            isIconSpaceReserved = false
        })
    }

    private fun PreferenceScreen.addNavigationSettings() {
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
        category(R.string.drawer_drive_destination).apply {
            addPreference(SwitchPreferenceCompat(context).apply {
                key = APPEARANCE_THUMBNAILS
                setTitle(R.string.workspace_settings_thumbnails)
                setSummary(R.string.workspace_settings_thumbnails_description)
                setDefaultValue(true)
                isIconSpaceReserved = false
            })
            addPreference(SwitchPreferenceCompat(context).apply {
                key = DRIVE_FOLDER_STATS
                setTitle(R.string.workspace_settings_folder_stats)
                setSummary(R.string.workspace_settings_folder_stats_description)
                setDefaultValue(true)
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
        addPreference(ListPreference(context).apply {
            key = PLAYBACK_DEFAULT_QUALITY
            setTitle(R.string.playback_default_quality)
            setDialogTitle(R.string.playback_default_quality)
            entries = PlaybackQuality.entries.map { it.label(context) }.toTypedArray()
            entryValues = PlaybackQuality.entries.map { it.value }.toTypedArray()
            setDefaultValue(PlaybackQuality.Original.value)
            provideSummary {
                val choice = PlaybackQuality.read(value)
                if (choice == PlaybackQuality.Original) choice.label(context)
                else getString(R.string.playback_default_quality_summary, choice.label(context))
            }
            isIconSpaceReserved = false
        })
        addPreference(Preference(context).apply {
            key = "player_video_processing"
            setTitle(R.string.video_processing_title)
            isPersistent = false
            isIconSpaceReserved = false
            fun updateSummary() {
                summary = buildList {
                    add(getString(video.mode.label))
                    add(getString(R.string.video_frame_interpolation) + " " + context.frameInterpolationLabel(video.frameMultiplier))
                    if (video.sharpen) add(getString(R.string.video_sharpen))
                }.joinToString(" · ")
            }
            updateSummary()
            setOnPreferenceClickListener {
                showVideoProcessingDefaults(context, video, ::updateSummary)
                true
            }
        })
        addPreference(ListPreference(context).apply {
            key = PLAYBACK_RATE_DISPLAY
            setTitle(R.string.playback_rate_title)
            setDialogTitle(R.string.playback_rate_title)
            entries = RateDisplay.entries.map { getString(it.label) }.toTypedArray()
            entryValues = RateDisplay.entries.map { it.name }.toTypedArray()
            setDefaultValue(RateDisplay.Automatic.name)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })
        metadataAction("subtitle_defaults", R.string.subtitle_settings) {
            val memory = com.snaix.pikpak.player.SubtitleMemory(context)
            com.snaix.pikpak.player.showSubtitleOptions(context, memory.defaults(), { isResumed }, memory::saveDefaults)
        }
        addDanmakuSettings(category(R.string.playback_comments_group))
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
        findPreference<ListPreference>(PLAYBACK_DEFAULT_QUALITY)?.let {
            it.value = VideoQualitySettings(requireContext().appearancePreferences()).defaultQuality.value
        }
        findPreference<Preference>(SettingsSection.Developer.name)?.isVisible = DeveloperOptions.isEnabled(requireContext())
        findPreference<Preference>("app_language")?.let { language ->
            val selected = AppLanguages.current(requireContext())[0]
            language.summary = selected?.getDisplayName(selected) ?: getString(R.string.app_language_system)
        }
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
