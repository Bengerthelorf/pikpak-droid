package com.snaix.pikpak

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.allViews
import androidx.core.widget.NestedScrollView
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import dev.oneuiproject.oneui.layout.ToolbarLayout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AppUpdatesTest {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext

    @Test fun comparesDroidReleasesNumericallyAndRecognizesTestBuilds() {
        val metadata = JSONObject().put("tag_name", "v0.10.0").put("draft", false).put("prerelease", false)
        val name = "PikPak-Droid-0.10.0-arm64.apk"
        val url = "${DroidReleases.REPOSITORY_URL}/releases/download/v0.10.0/$name"
        val apk = JSONObject().put("name", name).put("state", "uploaded").put("size", 123)
            .put("browser_download_url", url).put("digest", "sha256:${"a".repeat(64)}")
        metadata.put("assets", JSONArray().put(apk))
        val release = DroidReleases.parse(metadata)
        assertEquals("${DroidReleases.REPOSITORY_URL}/releases/tag/v0.10.0", release.page)
        assertEquals(url, release.apkUrl)
        assertEquals(123L, release.apkSize)
        assertEquals("a".repeat(64), release.apkSha256)
        assertTrue(release.isNewerThan("0.9.99-test"))
        assertFalse(release.isNewerThan("0.10.0-test"))
        assertFalse(release.isNewerThan("0.10.1"))
        fun rejects(altered: JSONObject) = assertTrue(runCatching { DroidReleases.parse(altered) }.isFailure)
        rejects(JSONObject(metadata.toString()).put("prerelease", true))
        rejects(JSONObject(metadata.toString()).put("tag_name", "v0.10.0-rc1"))
        rejects(JSONObject(metadata.toString()).put("assets", JSONArray().put(JSONObject(apk.toString())
            .put("browser_download_url", "https://example.invalid/$name"))))
        rejects(JSONObject(metadata.toString()).put("assets", JSONArray().put(apk).put(apk)))
        rejects(metadata.put("assets", JSONArray().put(apk.put("name", "pikpaktui-android-arm64-v8a-api1.so"))))
    }

    @Test fun automaticChecksRespectTheSwitchAndIntervalWhileManualChecksRemainAvailable() = runBlocking {
        val name = "app-updates-fixture-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, 0)
        val release = DroidRelease("v0.2.0", 123, null)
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
                        val toolbar = it.findViewById<ToolbarLayout>(R.id.about_toolbar).toolbar
                        val action = toolbar.menu.findItem(R.id.about_background_action)
                        assertEquals(it.getString(R.string.about_background_title), action?.title)
                        assertTrue(toolbar.menu.performIdentifierAction(R.id.about_background_action, 0))
                    }
                    instrument.waitForIdleSync()
                    page.onActivity {
                        val choose = WindowInspector.getGlobalWindowViews().first { root ->
                            root.allViews.filterIsInstance<Button>().any { button ->
                                button.text.toString() == it.getString(R.string.about_background_choose)
                            }
                        }
                        assertTrue(choose.findViewById<Button>(android.R.id.button2).performClick())
                    }
                    instrument.waitForIdleSync()
                    page.onActivity {
                        assertTrue(it.findViewById<Button>(R.id.about_design).performClick())
                    }
                    instrument.waitForIdleSync()
                    page.onActivity { activity ->
                        val description = WindowInspector.getGlobalWindowViews().asSequence()
                            .flatMap { it.allViews }.filterIsInstance<TextView>()
                            .any { it.text.toString() == activity.getString(R.string.about_design_description) }
                        assertTrue(description)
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
                        val live = it.findViewById<DriveActivityCard>(R.id.about_drive_activity)
                        val parent = live.parent as ViewGroup
                        val index = parent.indexOfChild(live)
                        // Keep the layout and theme while keeping the test independent of the installed account's cache.
                        parent.removeViewAt(index)
                        val card = DriveActivityCard(live.context).apply { id = live.id }
                        parent.addView(card, index, live.layoutParams)
                        assertFalse(card.heatmap.isShown)
                        card.showActivity(data)
                    }
                    instrument.waitForIdleSync()
                    about.onActivity { activity ->
                        val drive = activity.findViewById<DriveActivityCard>(R.id.about_drive_activity)
                        val panel = activity.findViewById<AboutGlassPanel>(R.id.about_glass_panel)
                        val links = activity.findViewById<View>(R.id.about_details)
                        assertTrue(drive.parent === panel.parent && links.parent === panel.parent)
                        assertTrue(panel.bottom < drive.top && drive.bottom < links.top)
                        assertTrue(drive.background is GradientDrawable && links.background is GradientDrawable)
                        assertTrue(panel.clipToOutline)
                        val heatmap = drive.heatmap
                        assertTrue(heatmap.isShown && heatmap.width > 0 && heatmap.height > 0)
                        assertEquals(5, (0..4).map(heatmap::tone).toSet().size)
                        val accent = assertUsesOneUiAccent(heatmap.context)
                        assertEquals(accent, heatmap.tone(4))
                        val button = activity.findViewById<Button>(R.id.about_check_updates)
                        val fill = (button.background as RippleDrawable).getDrawable(0) as GradientDrawable
                        assertEquals(accent, fill.color?.getColorForState(button.drawableState, 0))
                        for (linkId in listOf(R.id.about_core, R.id.about_design, R.id.about_github)) {
                            val link = activity.findViewById<Button>(linkId)
                            assertTrue("About link contrast in $mode", ColorUtils.calculateContrast(
                                link.currentTextColor, activity.raisedSurfaceColor(),
                            ) >= 4.5)
                        }
                        val days = checkNotNull(heatmap.accessibilityNodeProvider)
                        val selected = data.counts.indexOfFirst { it >= 3 }
                        assertTrue(days.performAction(selected, AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertTrue(days.createAccessibilityNodeInfo(selected)?.isSelected == true)
                    }
                    verifyGlassClipping(about)
                    if (captureEnabled) captureAbout(about, "qa-about-heatmap-${mode.name.lowercase()}.png")
                    if (mode == ThemeMode.Dark && Build.VERSION.SDK_INT >= 33 && ValueAnimator.areAnimatorsEnabled()) {
                        verifyGlassInteraction(about)
                    }
                }
            }
        } finally {
            prefs.edit().putString(APPEARANCE_THEME, saved).commit()
        }
    }

    private fun verifyGlassClipping(page: FixtureActivity<AboutActivity>) {
        val frame = copyAbout(page)
        try {
            page.onActivity { activity ->
                val panel = activity.findViewById<AboutGlassPanel>(R.id.about_glass_panel)
                val location = IntArray(2).also(panel::getLocationInWindow)
                val inset = activity.dp(4)
                val y = location[1] + inset
                val margin = frame.getPixel(location[0] - inset, y)
                assertEquals("The rounded corner should show the page background", margin, frame.getPixel(location[0] + inset, y))
            }
        } finally {
            frame.recycle()
        }
    }

    @Test fun customAboutPhotoPersistsAndCanRestoreTheme() = runBlocking {
        WorkspaceFixtureApplication(context).use { fixture ->
            val input = File(fixture.cacheDir, "photo.png")
            val bitmap = Bitmap.createBitmap(1800, 450, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(29, 67, 173))
            try {
                input.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally {
                bitmap.recycle()
            }
            val photo = AboutBackdropPhoto(fixture)
            assertNull(photo.load())
            photo.save(Uri.fromFile(input)).recycle()
            val restored = checkNotNull(AboutBackdropPhoto(fixture).load())
            try {
                assertTrue(restored.width in 900..1440)
                assertEquals(4f, restored.width.toFloat() / restored.height, .03f)
                val pixel = restored.getPixel(10, 10)
                assertTrue(Color.blue(pixel) > Color.red(pixel) * 4)
            } finally {
                restored.recycle()
            }
            photo.clear()
            assertNull(AboutBackdropPhoto(fixture).load())
            assertTrue(input.isFile)
        }
    }

    private fun verifyGlassInteraction(page: FixtureActivity<AboutActivity>) {
        fun sample(action: (AboutActivity, AboutGlassSurface) -> Boolean) = page.onActivity { activity ->
            val surface = activity.findViewById<AboutGlassPanel>(R.id.about_glass_panel).background as AboutGlassSurface
            action(activity, surface)
        }
        fun await(message: String, until: (AboutActivity, AboutGlassSurface) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 3000
            do {
                if (sample(until)) return
                SystemClock.sleep(14)
            } while (SystemClock.uptimeMillis() < deadline)
            fail(message)
        }
        val initialDrift = page.onActivity {
            (it.findViewById<AboutGlassPanel>(R.id.about_glass_panel).background as AboutGlassSurface).driftX
        }
        await("The hardware glass background did not move") { _, glass -> glass.driftX != initialDrift }
        val flat = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(117, 122, 125)) }
        val normalSpacing = fluteRidges(page, flat)
        val downTime = SystemClock.uptimeMillis()
        fun touch(action: Int, x: Float, y: Float) = page.onActivity { activity ->
            val artwork = activity.findViewById<View>(R.id.about_artwork)
            val point = IntArray(2).also(artwork::getLocationOnScreen)
            val origin = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                point[0] + artwork.width * x, point[1] + artwork.height * y, 0)
            try {
                event.offsetLocation(-origin[0].toFloat(), -origin[1].toFloat())
                activity.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        touch(MotionEvent.ACTION_DOWN, .22f, .55f)
        await("A press did not activate flute compression") { _, glass -> glass.pressure > .96f }
        touch(MotionEvent.ACTION_MOVE, .78f, .55f)
        assertTrue(sample { activity, glass ->
            glass.touchX > activity.findViewById<View>(R.id.about_glass_panel).width * .7f
        })
        if (captureEnabled) captureAbout(page, "qa-about-glass-pressed.png")
        val compressed = fluteRidges(page, flat)
        assertTrue("Press should increase the ridge count from ${normalSpacing.first.size} to ${compressed.first.size}",
            compressed.first.size > normalSpacing.first.size)
        assertEquals("Pressed ridges must line up at different heights", compressed.first.size, compressed.second.size)
        assertTrue("Pressed ridges shifted laterally between rows: $compressed", compressed.first.zip(compressed.second)
            .all { (top, bottom) -> kotlin.math.abs(top - bottom) <= 2 })
        touch(MotionEvent.ACTION_MOVE, .78f, .12f)
        assertTrue(page.onActivity { it.findViewById<NestedScrollView>(R.id.about_scroll).scrollY > 0 })
        touch(MotionEvent.ACTION_UP, .78f, .12f)
        await("The glass did not rebound") { _, glass -> glass.pressure < -.025f }
        await("The glass did not settle") { _, glass -> glass.pressure == 0f }
    }

    private fun fluteRidges(page: FixtureActivity<AboutActivity>, flat: Bitmap): Pair<List<Int>, List<Int>> {
        page.onActivity { it.findViewById<AboutGlassPanel>(R.id.about_glass_panel).setPhoto(flat) }
        try {
            val window = copyAbout(page)
            try {
                val rows = page.onActivity {
                    val art = it.findViewById<View>(R.id.about_artwork)
                    val location = IntArray(2).also(art::getLocationInWindow)
                    val region = (location[0] + (art.width * .67f).toInt())..(location[0] + (art.width * .93f).toInt())
                    val upper = location[1] + (art.height * .22f).toInt()
                    val lower = location[1] + (art.height * .74f).toInt()
                    region to (upper to lower)
                }
                fun peaks(y: Int): List<Int> {
                    fun luminance(x: Int) = Color.red(window.getPixel(x, y))
                    return rows.first.filter { x ->
                        val value = luminance(x)
                        value >= luminance(x - 1) && value > luminance(x + 1) &&
                            value - minOf(luminance(x - 4), luminance(x + 4)) >= 5
                    }
                }
                return peaks(rows.second.first) to peaks(rows.second.second)
            } finally {
                window.recycle()
            }
        } finally {
            page.onActivity { it.findViewById<AboutGlassPanel>(R.id.about_glass_panel).setPhoto(null) }
        }
    }

    private val captureEnabled get() = InstrumentationRegistry.getArguments().getString("captureAboutHeatmap") == "true"

    private fun captureAbout(page: FixtureActivity<AboutActivity>, filename: String) {
        val bitmap = copyAbout(page)
        try {
            File(context.cacheDir, filename).outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun copyAbout(page: FixtureActivity<AboutActivity>): Bitmap {
        val ready = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        val bitmap = page.onActivity { activity ->
            val root = activity.window.decorView
            val target = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.postOnAnimation {
                root.postOnAnimation {
                    PixelCopy.request(activity.window, target, { status ->
                        result = status
                        ready.countDown()
                    }, Handler(Looper.getMainLooper()))
                }
            }
            target
        }
        try {
            assertTrue("About window did not render", ready.await(5, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, result)
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    private fun SettingsActivity.preferencesFragment() = supportFragmentManager
        .findFragmentById(R.id.workspace_settings_preferences) as PreferenceFragmentCompat
}
