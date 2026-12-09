package com.snaix.pikpak

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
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

    @Test fun recognizesDroidHotfixesWithoutChangingCoreReleaseVersions() {
        fun releaseMetadata(tag: String): JSONObject {
            val name = "PikPak-Droid-${tag.removePrefix("v")}-arm64.apk"
            val asset = JSONObject().put("name", name).put("state", "uploaded").put("size", 123)
                .put("browser_download_url", "${DroidReleases.REPOSITORY_URL}/releases/download/$tag/$name")
            return JSONObject().put("tag_name", tag).put("draft", false).put("prerelease", false)
                .put("assets", JSONArray().put(asset))
        }
        val fix = DroidReleases.parse(releaseMetadata("v0.1.7.fix.1"))
        assertEquals("0.1.7.fix.1", fix.version)
        assertEquals("PikPak-Droid-0.1.7.fix.1-arm64.apk", fix.apkName)
        assertTrue(fix.isNewerThan("0.1.7"))
        assertFalse(fix.isNewerThan("0.1.7.fix.1-test"))
        assertFalse(fix.isNewerThan("0.1.7.fix.2"))
        assertTrue(DroidReleases.parse(releaseMetadata("v0.1.7.fix.10")).isNewerThan("0.1.7.fix.2"))
        assertTrue(DroidReleases.parse(releaseMetadata("v0.1.8")).isNewerThan(fix.version))
        assertNull(stableReleaseVersionParts(fix.tag))
        for (tag in listOf("v0.1.7.fix.0", "v0.1.7.fix.01", "v0.1.7.fix.1.2", "v0.1.7-rc1")) {
            assertTrue("Accepted invalid tag $tag", runCatching { DroidReleases.parse(releaseMetadata(tag)) }.isFailure)
        }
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
                        val attribution = it.findViewById<TextView>(R.id.about_tmdb_attribution)
                        assertTrue(attribution.isShown)
                        assertEquals(
                            "This product uses the TMDB API but is not endorsed or certified by TMDB.",
                            attribution.text.toString(),
                        )
                        val toolbar = it.findViewById<ToolbarLayout>(R.id.about_toolbar).toolbar
                        assertEquals(0, toolbar.menu.size())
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
        fun View.centerInWindow(): android.graphics.Point {
            val location = IntArray(2).also(::getLocationInWindow)
            return android.graphics.Point(location[0] + width / 2, location[1] + height / 2)
        }
        launchFixtureActivity(AboutActivity::class.java, intent).use { about ->
            val (entryTop, buttonCenter) = about.onActivity {
                val button = it.findViewById<Button>(R.id.about_check_updates)
                val center = button.centerInWindow()
                assertTrue(button.performClick())
                it.findViewById<View>(R.id.about_core).windowTop() to center
            }
            val deadline = SystemClock.elapsedRealtime() + 18_000L
            do {
                val result = about.onActivity { activity ->
                    val button = activity.findViewById<Button>(R.id.about_check_updates)
                    if (!button.isEnabled || button.alpha < 1f) return@onActivity null
                    val status = activity.findViewById<TextView>(R.id.about_update_status)
                    if (status.isShown) return@onActivity status.text.toString()
                    if (button.text == activity.getString(R.string.app_update_check)) return@onActivity null
                    val version = activity.installedAppVersion().name.removeSuffix("-test")
                    assertEquals(activity.getString(R.string.app_update_current, version), button.text.toString())
                    val center = button.centerInWindow()
                    assertTrue(kotlin.math.abs(center.x - buttonCenter.x) <= 1)
                    assertTrue(kotlin.math.abs(center.y - buttonCenter.y) <= 1)
                    val layout = checkNotNull(button.layout)
                    assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    button.text.toString()
                }
                if (result != null) {
                    assertTrue("Expected a GitHub release version, received: $result",
                        droidReleaseVersionParts(result.substringAfterLast(' ')) != null)
                    assertEquals(entryTop, about.onActivity { it.findViewById<View>(R.id.about_core).windowTop() })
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
                    }
                    instrument.waitForIdleSync()
                    val pendingCoreTop = about.onActivity { it.findViewById<View>(R.id.about_core).windowTop() }
                    about.onActivity { it.findViewById<DriveActivityCard>(R.id.about_drive_activity).showActivity(data) }
                    instrument.waitForIdleSync()
                    assertEquals(pendingCoreTop, about.onActivity { it.findViewById<View>(R.id.about_core).windowTop() })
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
                        assertTrue(button.background is RippleDrawable)
                        val artwork = activity.findViewById<View>(R.id.about_artwork)
                        val buttonBounds = android.graphics.Rect(0, 0, button.width, button.height)
                        panel.offsetDescendantRectToMyCoords(button, buttonBounds)
                        val centerX = if (panel.layoutDirection == View.LAYOUT_DIRECTION_RTL) panel.width / 4 else panel.width * 3 / 4
                        assertTrue(kotlin.math.abs(buttonBounds.centerX() - centerX) <= 2)
                        assertTrue(kotlin.math.abs(buttonBounds.centerY() - artwork.height / 2) <= 2)
                        assertTrue(kotlin.math.abs(artwork.height * 4 - panel.height * 3) <= activity.dp(12))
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

    @Test fun aboutButterflyPlaysTheReferenceFramesForwardAndBack() {
        val frames = BitmapFactory.decodeResource(context.resources, R.drawable.about_butterfly_frames)
        try {
            assertEquals(1280, frames.width)
            assertEquals(900, frames.height)
            assertEquals(0, AboutButterflyBackdrop.frameAt(0))
            assertEquals(39, AboutButterflyBackdrop.frameAt(2600))
            assertEquals(78, AboutButterflyBackdrop.frameAt(5200))
            assertEquals(39, AboutButterflyBackdrop.frameAt(7800))
            assertEquals(0, AboutButterflyBackdrop.frameAt(10400))
            val first = IntArray(160 * 90)
            val open = IntArray(first.size)
            frames.getPixels(first, 0, 160, 0, 0, 160, 90)
            frames.getPixels(open, 0, 160, 7 * 160, 4 * 90, 160, 90)
            assertTrue(first.indices.count { first[it] != open[it] } > first.size / 4)
        } finally {
            frames.recycle()
        }
    }

    @Test fun aboutButterflyPosterUsesTheResolvedPalette() {
        val themed = ContextThemeWrapper(context, R.style.AppTheme)
        val accent = themed.getColor(R.color.app_accent)
        val palette = AboutButterflyBackdrop.Palette.from(themed)
        assertEquals(ColorUtils.blendARGB(Color.BLACK, accent, .38f), palette.shadow)
        assertEquals(ColorUtils.blendARGB(accent, Color.WHITE, .97f), palette.paper)
        val frames = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        frames.eraseColor(Color.WHITE)
        val poster = AboutButterflyBackdrop(frames, palette).poster
        try {
            val expected = ColorUtils.blendARGB(palette.high, palette.paper, .86f - .12f * (.5f / 90) / .42f)
            assertEquals(expected, poster.getPixel(0, 0))
        } finally {
            poster.recycle()
            frames.recycle()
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
        await("A press did not activate the liquid-glass highlight") { _, glass -> glass.pressure > .96f }
        touch(MotionEvent.ACTION_MOVE, .78f, .55f)
        assertTrue(sample { activity, glass ->
            glass.touchX > activity.findViewById<View>(R.id.about_glass_panel).width * .7f
        })
        if (captureEnabled) captureAbout(page, "qa-about-glass-pressed.png")
        touch(MotionEvent.ACTION_MOVE, .78f, .12f)
        assertTrue(page.onActivity { it.findViewById<NestedScrollView>(R.id.about_scroll).scrollY > 0 })
        touch(MotionEvent.ACTION_UP, .78f, .12f)
        await("The glass did not rebound") { _, glass -> glass.pressure < -.025f }
        await("The glass did not settle") { _, glass -> glass.pressure == 0f }
    }

    private fun View.windowTop(): Int = IntArray(2).also(::getLocationInWindow)[1]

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
