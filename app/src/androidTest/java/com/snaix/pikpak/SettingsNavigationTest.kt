package com.snaix.pikpak

import android.content.Intent
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeslSwitchPreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsNavigationTest {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext

    @Test fun overviewOpensSeparateSettingsAndBackReturnsToTheOverview() {
        launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { overview ->
            overview.onActivity {
                val root = it.preferences()
                assertNull(root.findPreference<Preference>("clear_preview_cache"))
                assertNull(root.findPreference<Preference>("app_language"))
                assertNull(root.findPreference<Preference>("drive_documents"))
                assertNull(root.findPreference<Preference>("continue_watching_widget_enabled"))
                val widget = checkNotNull(root.findPreference<Preference>("pin_continue_watching_widget"))
                assertFalse(widget is SwitchPreferenceCompat)
                assertSame(root.findPreference<Preference>(SettingsSection.Display.name)?.parent, widget.parent)
                assertSame(root.findPreference<Preference>(SettingsSection.Metadata.name)?.parent,
                    root.findPreference<Preference>(SettingsSection.SystemIntegration.name)?.parent)
            }
            val expected = mapOf(
                SettingsSection.Display to "app_language",
                SettingsSection.Playback to "player_video_processing",
                SettingsSection.SystemIntegration to "drive_documents",
                SettingsSection.Cache to "cache_directory_now",
                SettingsSection.Cleanup to "clear_drive_search_index",
            )
            for ((section, key) in expected) {
                awaitFixtureActivity(SettingsActivity::class.java) {
                    overview.onActivity { checkNotNull(it.preferences().findPreference<Preference>(section.name)).performClick() }
                }.use { page ->
                    page.onActivity {
                        assertNotNull(it.preferences().findPreference<Preference>(key))
                        if (section == SettingsSection.Display) {
                            assertNotNull(it.preferences().findPreference<SwitchPreferenceCompat>(LIBRARY_NSFW_IN_WATCHING))
                            assertNotNull(it.preferences().findPreference<SwitchPreferenceCompat>(LIBRARY_NSFW_EXPANDED_DEFAULT))
                        }
                        if (section == SettingsSection.SystemIntegration) {
                            val app = it.application as DroidApplication
                            assertEquals(app.driveDocuments.enabled,
                                it.preferences().findPreference<SwitchPreferenceCompat>(key)?.isChecked)
                        }
                        if (section == SettingsSection.Cache) {
                            val cache = it.preferences()
                            assertNotNull(cache.findPreference<Preference>(PreviewCacheLimits.SIZE_ENABLED_KEY))
                            for ((update, clear, title) in listOf(
                                Triple("cache_directory_now", "clear_drive_search_index", R.string.ui_directory_cache),
                                Triple("cache_previews_now", "clear_preview_cache", R.string.ui_preview_cache),
                                Triple("cache_library_now", "clear_library_metadata_cache", R.string.ui_library_cache),
                            )) {
                                val updateRow = checkNotNull(cache.findPreference<Preference>(update))
                                val clearRow = checkNotNull(cache.findPreference<Preference>(clear))
                                assertSame(updateRow.parent, clearRow.parent)
                                assertEquals(it.getString(title), updateRow.parent?.title)
                            }
                        }
                        it.onBackPressedDispatcher.onBackPressed()
                    }
                }
                overview.onActivity { assertFalse(it.isFinishing) }
            }
        }
    }

    @Test fun metadataOverviewLinksToProviderDetails() {
        launchFixtureActivity(SettingsActivity::class.java, settingsIntent(context, SettingsSection.Metadata)).use { overview ->
            overview.onActivity {
                val prefs = it.preferences()
                assertNotNull(prefs.findPreference<Preference>(SettingsSection.LibraryFolders.name))
                assertNull(prefs.findPreference<Preference>(LIBRARY_NSFW_IN_WATCHING))
                assertNull(prefs.findPreference<Preference>(LIBRARY_NSFW_EXPANDED_DEFAULT))
                assertNull(prefs.findPreference<Preference>(TMDB_METADATA_LANGUAGE))
                assertNull(prefs.findPreference<Preference>(METATUBE_LIBRARY_CONCURRENCY))
            }
            val controls = mapOf(
                SettingsSection.MetadataTmdb to TMDB_METADATA_LANGUAGE,
                SettingsSection.MetadataMetaTube to "metadata_metatube_setup",
                SettingsSection.MetadataThePornDb to "metadata_theporndb_setup",
            )
            for ((section, key) in controls) {
                awaitFixtureActivity(SettingsActivity::class.java) {
                    overview.onActivity {
                        checkNotNull(it.preferences().findPreference<SeslSwitchPreferenceScreen>(section.name)).performClick()
                    }
                }.use { detail ->
                    detail.onActivity {
                        assertNotNull(it.preferences().findPreference<Preference>(key))
                        it.onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        }
    }

    @Test fun cleanupDispatchesAnActionOnlyFromItsConfirmationButton() {
        launchFixtureActivity(SettingsActivity::class.java, settingsIntent(context, SettingsSection.Cleanup)).use { cleanup ->
            val confirmed = mutableListOf<String>()
            cleanup.onActivity { activity ->
                val page = activity.preferences()
                // Intercept the result before it can reach the account or caches on the installed device.
                page.childFragmentManager.setFragmentResultListener("confirmed_local_cleanup", page.viewLifecycleOwner) { _, result ->
                    confirmed.add(checkNotNull(result.getString("action")))
                }
            }
            for ((key, action, confirmLabel) in listOf(
                Triple("clear_preview_cache", "Previews", R.string.preview_cache_clear_confirm),
                Triple("clear_drive_search_index", "Directory", R.string.preview_cache_clear_confirm),
                Triple("forget_password", "Password", R.string.settings_forget_password_confirm),
            )) {
                fun click(button: Int) = cleanup.onActivity { activity ->
                    val page = activity.preferences()
                    val preference = checkNotNull(page.findPreference<Preference>(key))
                    preference.isVisible = true
                    preference.performClick()
                    val dialog = page.childFragmentManager.fragments.filterIsInstance<CleanupConfirmationDialog>()
                        .single().requireDialog() as AlertDialog
                    assertEquals(activity.getString(confirmLabel), dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
                    assertTrue(dialog.getButton(button).performClick())
                }
                val previous = confirmed.size
                click(AlertDialog.BUTTON_NEGATIVE)
                instrument.waitForIdleSync()
                assertEquals(previous, confirmed.size)
                click(AlertDialog.BUTTON_POSITIVE)
                instrument.waitForIdleSync()
                assertEquals(listOf(action), confirmed.drop(previous))
            }
        }
    }

    @Test fun metaTubeConcurrencyDefaultsToSixAndPersistsInMetadataSettings() {
        val preferences = context.appearancePreferences()
        val previous = preferences.getString(METATUBE_LIBRARY_CONCURRENCY, null)
        val intent = settingsIntent(context, SettingsSection.MetadataMetaTube)
        try {
            check(preferences.edit().remove(METATUBE_LIBRARY_CONCURRENCY).commit())
            assertEquals(6, metaTubeLibraryLookups(context))
            launchFixtureActivity(SettingsActivity::class.java, intent).use { settings ->
                settings.onActivity {
                    val row = checkNotNull(it.preferences().findPreference<ListPreference>(METATUBE_LIBRARY_CONCURRENCY))
                    assertEquals("6", row.value)
                    assertEquals(listOf("3", "6", "8", "12", "16"), row.entryValues.map(CharSequence::toString))
                    row.value = "16"
                }
            }
            assertEquals(16, metaTubeLibraryLookups(context))
            launchFixtureActivity(SettingsActivity::class.java, intent).use { settings ->
                settings.onActivity {
                    assertEquals("16", it.preferences().findPreference<ListPreference>(METATUBE_LIBRARY_CONCURRENCY)?.value)
                }
            }
            check(preferences.edit().putString(METATUBE_LIBRARY_CONCURRENCY, "99").commit())
            assertEquals(6, metaTubeLibraryLookups(context))
        } finally {
            val editor = preferences.edit()
            if (previous == null) editor.remove(METATUBE_LIBRARY_CONCURRENCY)
            else editor.putString(METATUBE_LIBRARY_CONCURRENCY, previous)
            check(editor.commit())
        }
    }

    private fun SettingsActivity.preferences() = supportFragmentManager.findFragmentById(
        R.id.workspace_settings_preferences,
    ) as PreferenceFragmentCompat
}
