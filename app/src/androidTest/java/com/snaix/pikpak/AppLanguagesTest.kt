package com.snaix.pikpak

import android.app.LocaleConfig
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.preference.Preference
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.SwitchPreferenceCompat
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

@SdkSuppress(minSdkVersion = 33)
class AppLanguagesTest {
    @Test fun settingsOverviewGroupsRowsAndKeepsDeveloperLast() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as DroidApplication
        val prefs = app.appearancePreferences()
        val key = DeveloperOptions.ENABLED
        val saved = prefs.all[key] as? Boolean
        val overview = Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(app.packageName)
        val developer = settingsIntent(app, SettingsSection.Developer)
        fun checkOverview(intent: Intent, enabled: Boolean) {
            launchFixtureActivity(SettingsActivity::class.java, intent).use { screen ->
                instrument.waitForIdleSync()
                screen.onActivity { activity ->
                    val fragment = activity.supportFragmentManager.fragments.single() as WorkspacePreferencesFragment
                    val adapter = fragment.listView.adapter as PreferenceGroupAdapter
                    val rows = (0 until adapter.itemCount).map { position ->
                        checkNotNull(adapter.getItem(position)).let { it.key ?: it.title.toString() }
                    }
                    val expected = listOf(
                        activity.getString(R.string.settings_experience_category),
                        SettingsSection.Display.name, SettingsSection.Playback.name, WorkspaceWidget.PREFERENCE,
                        activity.getString(R.string.metadata_settings_category), SettingsSection.Metadata.name,
                        activity.getString(R.string.settings_privacy_system_category),
                        "app_lock", "drive_documents", "app_notifications",
                        activity.getString(R.string.settings_storage_backup_category),
                        SettingsSection.Cache.name, SettingsSection.Backup.name, SettingsSection.Cleanup.name,
                        activity.getString(R.string.app_update_category),
                        "about_app", AUTO_APP_UPDATE_CHECK, "PikPak Core",
                    )
                    assertEquals(if (enabled) expected + SettingsSection.Developer.name else expected, rows)
                    assertEquals(enabled, fragment.findPreference<Preference>(SettingsSection.Developer.name)?.isVisible)
                    assertEquals(app.appPrivacy.state.value.enabled,
                        fragment.findPreference<SwitchPreferenceCompat>("app_lock")?.isChecked)
                    assertEquals(app.driveDocuments.enabled,
                        fragment.findPreference<SwitchPreferenceCompat>("drive_documents")?.isChecked)
                    assertEquals(prefs.getBoolean(AUTO_APP_UPDATE_CHECK, AUTO_APP_UPDATE_DEFAULT),
                        fragment.findPreference<SwitchPreferenceCompat>(AUTO_APP_UPDATE_CHECK)?.isChecked)
                }
            }
        }
        assertFalse(app.appPrivacy.state.value.locked)
        try {
            assertTrue(prefs.edit().putBoolean(key, false).commit())
            checkOverview(developer, enabled = false)
            assertTrue(prefs.edit().putBoolean(key, true).commit())
            checkOverview(overview, enabled = true)
            launchFixtureActivity(SettingsActivity::class.java, developer).use { screen ->
                screen.onActivity {
                    val fragment = it.supportFragmentManager.fragments.single() as WorkspacePreferencesFragment
                    assertTrue(checkNotNull(fragment.findPreference<SwitchPreferenceCompat>(key)).isChecked)
                }
            }
            val legacyCache = Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(app.packageName)
                .putExtra("open_directory_cache", true)
            for (intent in listOf(settingsIntent(app, SettingsSection.Cache), legacyCache)) {
                launchFixtureActivity(SettingsActivity::class.java, intent).use { screen ->
                    screen.onActivity {
                        assertTrue(it.supportFragmentManager.fragments.single() is CacheSettingsFragment)
                    }
                }
            }
        } finally {
            val editor = prefs.edit()
            if (saved == null) editor.remove(key) else editor.putBoolean(key, saved)
            check(editor.commit())
        }
    }

    @Test fun playbackSummaryMatchesPackagedDanmaku() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val enabled = InstrumentationRegistry.getArguments().getString("expectedDanmaku")?.toBooleanStrict()
        assumeTrue(enabled != null)
        val app = instrumentation.targetContext
        val intent = Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(app.packageName)
        val summary = if (enabled == true) R.string.settings_playback_summary else R.string.video_processing_title
        launchFixtureActivity(SettingsActivity::class.java, intent).use { scenario ->
            scenario.onActivity { activity ->
                val settings = activity.supportFragmentManager.fragments.single() as WorkspacePreferencesFragment
                val playback = settings.findPreference<Preference>(SettingsSection.Playback.name)
                assertEquals(activity.getString(summary), playback?.summary)
            }
        }
    }

    @Test fun systemLanguagePickerAndWorkspaceUseTheSameLocale() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext
        val config = LocaleConfig(app)
        assertEquals(LocaleConfig.STATUS_SUCCESS, config.status)
        assertEquals(setOf("en", "zh-Hans", "zh-Hant"), config.supportedLocales!!.toLanguageTags().split(",").toSet())
        val picker = Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", app.packageName, null))
        assertNotNull(app.packageManager.resolveActivity(picker, PackageManager.MATCH_DEFAULT_ONLY))
        val settings = Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(app.packageName)
        assertEquals(SettingsActivity::class.java.name, app.packageManager.resolveActivity(settings, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.name)
        launchFixtureActivity(SettingsActivity::class.java, settingsIntent(app, SettingsSection.Display)).use { scenario ->
            scenario.onActivity { activity ->
                val language = (activity.supportFragmentManager.fragments.single() as WorkspacePreferencesFragment)
                    .findPreference<Preference>("app_language")
                val actual = listOf(language?.title, activity.getString(Page.Trash.titleRes), TaskTab.Cloud.title, activity.getString(R.string.search_drive_title))
                val locale = activity.resources.configuration.locales[0]
                val expected = when (locale.language) {
                    "zh" -> if (locale.script == "Hant" || locale.country in listOf("TW", "HK", "MO")) {
                        listOf("應用程式語言", "垃圾桶", "雲端下載", "搜尋檔案")
                    } else {
                        listOf("应用语言", "回收站", "云下载", "搜索文件")
                    }
                    else -> listOf("App language", "Trash", "Cloud downloads", "Search files")
                }
                assertEquals(expected, actual)
                InstrumentationRegistry.getArguments().getString("expectedLanguage")?.let { tag ->
                    assertEquals(tag, android.icu.util.ULocale.addLikelySubtags(android.icu.util.ULocale.forLocale(locale))
                        .let { if (it.language == "zh") "zh-" + it.script else it.language })
                }
            }
        }
    }
}
