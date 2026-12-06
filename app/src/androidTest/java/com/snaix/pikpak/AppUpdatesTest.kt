package com.snaix.pikpak

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.util.UUID

class AppUpdatesTest {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext

    @Test fun comparesDroidReleasesNumericallyAndRecognizesTestBuilds() {
        val metadata = JSONObject().put("tag_name", "v0.10.0").put("draft", false).put("prerelease", false)
        val apk = JSONObject().put("name", "PikPak-Droid-0.10.0-arm64.apk").put("state", "uploaded").put("size", 123)
        metadata.put("assets", JSONArray().put(apk))
        val release = DroidReleases.parse(metadata)
        assertEquals("${DroidReleases.REPOSITORY_URL}/releases/tag/v0.10.0", release.page)
        assertTrue(release.isNewerThan("0.9.99-test"))
        assertFalse(release.isNewerThan("0.10.0-test"))
        assertFalse(release.isNewerThan("0.10.1"))
        fun rejects(altered: JSONObject) = assertTrue(runCatching { DroidReleases.parse(altered) }.isFailure)
        rejects(JSONObject(metadata.toString()).put("prerelease", true))
        rejects(JSONObject(metadata.toString()).put("tag_name", "v0.10.0-rc1"))
        rejects(metadata.put("assets", JSONArray().put(apk.put("name", "pikpaktui-android-arm64-v8a-api1.so"))))
    }

    @Test fun automaticChecksRespectTheSwitchAndIntervalWhileManualChecksRemainAvailable() = runBlocking {
        val name = "app-updates-fixture-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, 0)
        val release = DroidRelease("v0.2.0")
        var requests = 0
        val day = 24 * 60 * 60 * 1000L
        var now = day * 2
        val checks = AppUpdateChecks(prefs, source = { requests++; release }, clock = { now })
        try {
            assertEquals(release, checks.automatic())
            assertNull(checks.automatic())
            now += day - 1
            assertNull(checks.automatic())
            now++
            assertEquals(release, checks.automatic())
            prefs.edit().putBoolean(AUTO_APP_UPDATE_CHECK, false).apply()
            now += day
            assertNull(checks.automatic())
            assertEquals(release, checks.manual())
            assertEquals(3, requests)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun settingsOpensAboutAndKeepsTheAutomaticCheckChoice() {
        val prefs = context.appearancePreferences()
        val saved = prefs.all[AUTO_APP_UPDATE_CHECK] as? Boolean
        val settingsIntent = Intent(context, SettingsActivity::class.java)
        try {
            prefs.edit().remove(AUTO_APP_UPDATE_CHECK).commit()
            launchFixtureActivity(SettingsActivity::class.java, settingsIntent).use { settings ->
                val about = awaitFixtureActivity(AboutActivity::class.java) {
                    settings.onActivity {
                        val fragment = it.preferencesFragment()
                        val toggle = checkNotNull(fragment.findPreference<SwitchPreferenceCompat>(AUTO_APP_UPDATE_CHECK))
                        assertTrue(toggle.isChecked)
                        toggle.performClick()
                        assertFalse(toggle.isChecked)
                        checkNotNull(fragment.findPreference<Preference>("about_app")).performClick()
                    }
                }
                about.use { page ->
                    page.onActivity {
                        val version = it.installedAppVersion()
                        assertEquals(it.getString(R.string.about_version, version.name, version.build),
                            it.findViewById<Button>(R.id.about_version).text.toString())
                        assertTrue(it.findViewById<Button>(R.id.about_check_updates).isShown)
                        assertTrue(it.findViewById<Button>(R.id.about_github).isShown)
                    }
                }
            }
            launchFixtureActivity(SettingsActivity::class.java, settingsIntent).use { settings ->
                settings.onActivity {
                    assertFalse(checkNotNull(it.preferencesFragment().findPreference<SwitchPreferenceCompat>(AUTO_APP_UPDATE_CHECK)).isChecked)
                }
            }
        } finally {
            prefs.edit().apply {
                if (saved == null) remove(AUTO_APP_UPDATE_CHECK) else putBoolean(AUTO_APP_UPDATE_CHECK, saved)
            }.commit()
        }
    }

    @Test fun manualCheckShowsLiveGitHubResult() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("checkLiveDroidRelease") == "true")
        val intent = Intent(context, AboutActivity::class.java)
        launchFixtureActivity(AboutActivity::class.java, intent).use { about ->
            about.onActivity { assertTrue(it.findViewById<Button>(R.id.about_check_updates).performClick()) }
            val deadline = SystemClock.elapsedRealtime() + 18_000L
            do {
                val status = about.onActivity {
                    it.findViewById<TextView>(R.id.about_update_status).takeIf { view -> view.isShown }?.text?.toString()
                }
                if (status != null) {
                    assertTrue("Expected a GitHub release version, received: $status",
                        Regex("""[0-9]+\.[0-9]+\.[0-9]+$""").containsMatchIn(status))
                    return
                }
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            fail("Release check did not finish")
        }
    }

    @Test fun activityHeatmapSupportsDaySelectionInBothThemes() {
        val prefs = context.appearancePreferences()
        val saved = prefs.getString(APPEARANCE_THEME, null)
        val data = DriveActivity(LocalDate.of(2026, 8, 23), List(106) { day ->
            when ((day * 13 + day / DAYS_IN_WEEK * 9) % 19) {
                0 -> 1
                1, 4 -> 3
                8 -> 8
                11 -> 12
                else -> 0
            }
        }, incomplete = false)
        try {
            for (mode in listOf(ThemeMode.Light, ThemeMode.Dark)) {
                prefs.edit().putString(APPEARANCE_THEME, mode.name).commit()
                launchFixtureActivity(AboutActivity::class.java, Intent(context, AboutActivity::class.java)).use { about ->
                    about.onActivity {
                        val card = it.findViewById<DriveActivityCard>(R.id.about_drive_activity)
                        assertFalse(card.heatmap.isShown)
                        card.showActivity(data)
                    }
                    instrument.waitForIdleSync()
                    about.onActivity { activity ->
                        val heatmap = activity.findViewById<DriveActivityCard>(R.id.about_drive_activity).heatmap
                        assertTrue(heatmap.isShown && heatmap.width > 0 && heatmap.height > 0)
                        assertEquals(5, (0..4).map(heatmap::tone).toSet().size)
                        val accent = assertUsesOneUiAccent(heatmap.context)
                        assertEquals(accent, heatmap.tone(4))
                        val button = activity.findViewById<Button>(R.id.about_check_updates)
                        val fill = (button.background as RippleDrawable).getDrawable(0) as GradientDrawable
                        assertEquals(accent, fill.color?.getColorForState(button.drawableState, 0))
                        val days = checkNotNull(heatmap.accessibilityNodeProvider)
                        val selected = data.counts.indexOfFirst { it >= 3 }
                        assertTrue(days.performAction(selected, AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertTrue(days.createAccessibilityNodeInfo(selected)?.isSelected == true)
                        if (InstrumentationRegistry.getArguments().getString("captureAboutHeatmap") == "true") {
                            val root = activity.window.decorView
                            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                            try {
                                root.draw(Canvas(bitmap))
                                File(context.cacheDir, "qa-about-heatmap-${mode.name.lowercase()}.png").outputStream().use {
                                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                                }
                            } finally {
                                bitmap.recycle()
                            }
                        }
                    }
                }
            }
        } finally {
            prefs.edit().putString(APPEARANCE_THEME, saved).commit()
        }
    }

    private fun SettingsActivity.preferencesFragment() = supportFragmentManager
        .findFragmentById(R.id.workspace_settings_preferences) as PreferenceFragmentCompat
}
