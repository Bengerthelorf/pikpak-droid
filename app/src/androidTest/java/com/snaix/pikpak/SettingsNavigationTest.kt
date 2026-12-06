package com.snaix.pikpak

import android.content.Intent
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
            }
            val expected = mapOf(
                SettingsSection.Display to "app_language",
                SettingsSection.Playback to "player_video_processing",
                SettingsSection.Cache to "cache_directory_now",
                SettingsSection.Cleanup to "clear_drive_search_index",
            )
            for ((section, key) in expected) {
                awaitFixtureActivity(SettingsActivity::class.java) {
                    overview.onActivity { checkNotNull(it.preferences().findPreference<Preference>(section.name)).performClick() }
                }.use { page ->
                    page.onActivity {
                        assertNotNull(it.preferences().findPreference<Preference>(key))
                        if (section == SettingsSection.Cache) {
                            assertNotNull(it.preferences().findPreference<Preference>("cache_previews_now"))
                            assertNotNull(it.preferences().findPreference<Preference>(PreviewCacheLimits.SIZE_ENABLED_KEY))
                            assertNull(it.preferences().findPreference<Preference>("clear_preview_cache"))
                            assertNull(it.preferences().findPreference<Preference>("clear_drive_search_index"))
                        }
                        it.onBackPressedDispatcher.onBackPressed()
                    }
                }
                overview.onActivity { assertFalse(it.isFinishing) }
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

    private fun SettingsActivity.preferences() = supportFragmentManager.findFragmentById(
        R.id.workspace_settings_preferences,
    ) as PreferenceFragmentCompat
}
