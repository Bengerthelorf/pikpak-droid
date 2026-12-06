package com.snaix.pikpak

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.text.NumberFormat

class PlaybackDiagnosticsTest {
    @get:Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private val prefs get() = context.appearancePreferences()

    @Test fun sevenVersionTapsRevealDeveloperOptionsAndTurningThemOffHidesTheEntry() = withDeveloperPreferences {
        launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { overview ->
            overview.onActivity { assertFalse(it.preference<Preference>(SettingsSection.Developer.name).isVisible) }
            awaitFixtureActivity(AboutActivity::class.java) {
                overview.onActivity { it.preference<Preference>("about_app").performClick() }
            }.use { about ->
                instrument.waitForIdleSync()
                about.onActivity { activity ->
                    val version = activity.findViewById<Button>(R.id.about_version)
                    val clipboard = activity.getSystemService(ClipboardManager::class.java)
                    val previous = clipboard.primaryClip
                    try {
                        repeat(6) { assertTrue(version.performClick()) }
                        assertFalse(DeveloperOptions.isEnabled(context))
                        assertTrue(version.performClick())
                        assertTrue(DeveloperOptions.isEnabled(context))
                    } finally {
                        if (previous != null) clipboard.setPrimaryClip(previous)
                        else if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                    }
                }
            }
            instrument.waitForIdleSync()
            awaitFixtureActivity(SettingsActivity::class.java) {
                overview.onActivity {
                    val row = it.preference<Preference>(SettingsSection.Developer.name)
                    assertTrue(row.isVisible)
                    row.performClick()
                }
            }.use { options ->
                options.onActivity {
                    val source = it.preference<SwitchPreferenceCompat>(DeveloperOptions.SOURCE_INFO)
                    val stats = it.preference<SwitchPreferenceCompat>(DeveloperOptions.PLAYBACK_STATS)
                    assertFalse(source.isChecked)
                    assertFalse(stats.isChecked)
                    source.performClick()
                    assertTrue(prefs.getBoolean(DeveloperOptions.SOURCE_INFO, false))
                    assertFalse(prefs.getBoolean(DeveloperOptions.PLAYBACK_STATS, false))
                    stats.performClick()
                    assertTrue(prefs.getBoolean(DeveloperOptions.PLAYBACK_STATS, false))
                    it.preference<SwitchPreferenceCompat>(DeveloperOptions.ENABLED).performClick()
                    assertFalse(DeveloperOptions.isEnabled(context))
                }
            }
            instrument.waitForIdleSync()
            overview.onActivity { assertFalse(it.preference<Preference>(SettingsSection.Developer.name).isVisible) }
        }
    }

    @Test fun playbackOverlayShowsSourceAndMeasuresInterpolatedSurfaceFrames() = withDeveloperPreferences {
        prefs.edit().putBoolean(DeveloperOptions.ENABLED, true).putBoolean(DeveloperOptions.SOURCE_INFO, true)
            .putBoolean(DeveloperOptions.PLAYBACK_STATS, true).apply()
        val quality = VideoQualitySettings(prefs)
        quality.saveProcessing(quality.mode, 2)
        val uri = Uri.parse("android.resource://${instrument.context.packageName}/raw/upscale_portrait")
        val launch = PlaybackActivity.localIntent(context, uri, "Playback diagnostics test")
        launchFixtureActivity(PlaybackActivity::class.java, launch).use { screen ->
            var measured: Double? = null
            var lastText = ""
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (SystemClock.elapsedRealtime() < deadline) {
                measured = screen.onActivity { activity ->
                    val panel = activity.findViewById<TextView>(R.id.playback_diagnostics)
                    assertEquals(View.VISIBLE, panel.visibility)
                    lastText = panel.text.toString()
                    val numbers = NumberFormat.getNumberInstance(activity.resources.configuration.locales[0])
                    val sourceLine = activity.getString(
                        R.string.developer_source_video, "192×108",
                        activity.getString(R.string.developer_fps, numbers.format(24)),
                    )
                    if (sourceLine !in lastText || activity.getString(R.string.video_frame_active, 24, 48) !in lastText) {
                        return@onActivity null
                    }
                    val prefix = activity.getString(R.string.developer_surface_fps, "@", "@").substringBefore("@")
                    val fpsLine = lastText.lineSequence().firstOrNull { it.startsWith(prefix) }
                    fpsLine?.removePrefix(prefix)?.let { value -> runCatching { numbers.parse(value)?.toDouble() }.getOrNull() }
                }
                if (measured != null && measured in 38.0..58.0) break
                SystemClock.sleep(100)
            }
            assertTrue("Expected near 48 submitted fps, got $measured\n$lastText", measured != null && measured in 38.0..58.0)
        }
    }

    private fun <T : Preference> SettingsActivity.preference(key: String): T {
        val page = supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences) as PreferenceFragmentCompat
        return checkNotNull(page.findPreference<T>(key))
    }

    private fun withDeveloperPreferences(test: () -> Unit) {
        val keys = listOf(DeveloperOptions.ENABLED, DeveloperOptions.SOURCE_INFO, DeveloperOptions.PLAYBACK_STATS)
        val saved = prefs.all.filterKeys { it in keys }
        prefs.edit().apply { keys.forEach(::remove) }.commit()
        try {
            test()
        } finally {
            prefs.edit().apply {
                keys.forEach(::remove)
                saved.forEach { (key, value) -> if (value is Boolean) putBoolean(key, value) }
            }.commit()
        }
    }
}
