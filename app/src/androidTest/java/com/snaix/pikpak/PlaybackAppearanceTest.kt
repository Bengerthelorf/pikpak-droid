package com.snaix.pikpak

import android.animation.ValueAnimator
import android.app.UiAutomation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Animatable2
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ListView
import android.widget.RadioButton
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.ColorUtils
import androidx.core.view.allViews
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class PlaybackAppearanceTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val sampleName = "示例影片 · 山间的云与风"

    @Test
    fun seekBoundsStayFixedWhenClocksChange() = instrument.runOnMainSync {
        val context = ContextThemeWrapper(instrument.targetContext, R.style.AppTheme)
        val transport = LayoutInflater.from(context).inflate(R.layout.playback_transport, null)
        val seek = transport.findViewById<View>(androidx.media3.ui.R.id.exo_progress)
        val timeline = seek.parent as View
        val position = transport.findViewById<TextView>(androidx.media3.ui.R.id.exo_position)
        val duration = transport.findViewById<TextView>(androidx.media3.ui.R.id.exo_duration)
        val unknown = transport.findViewById<TextView>(R.id.playback_unknown_duration)
        listOf(position, duration, unknown).forEach { it.textSize = 24f }

        for (width in listOf(context.dp(240), context.dp(720))) {
            fun seekBounds(): Pair<Int, Int> {
                timeline.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), 0)
                timeline.layout(0, 0, width, timeline.measuredHeight)
                return seek.left to seek.right
            }
            position.text = "00:00"
            duration.visibility = View.GONE
            unknown.visibility = View.VISIBLE
            val initial = seekBounds()
            assertTrue(seek.width >= (width - timeline.paddingLeft - timeline.paddingRight) / 2)

            duration.text = "1:59:03"
            duration.visibility = View.VISIBLE
            unknown.visibility = View.GONE
            assertEquals(initial, seekBounds())

            position.text = "120:01:01"
            duration.text = "500:34:21"
            assertEquals(initial, seekBounds())
        }
    }

    @Test
    fun bufferingIndicatorRepeatsUntilVideoIsReady() {
        val sendVideo = CountDownLatch(1)
        withNetworkVideo(instrument.context, beforeResponse = { sendVideo.await(7, TimeUnit.SECONDS) }) { url, _ ->
            val source = JSONObject().put("label", "Fixture").put("url", url.toString()).put("available", true)
            val intent = Intent(instrument.targetContext, PlaybackActivity::class.java)
                .putExtra("name", sampleName)
                .putExtra("sources", JSONObject().put("play", JSONArray().put(source)).toString())
            val indicatorId = androidx.media3.ui.R.id.exo_buffering
            launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                val indicator = try {
                    val spinner = awaitView(screen) { activity ->
                        activity.fullVideoSurface?.findViewById<View>(indicatorId)?.takeIf {
                            activity.miniPlayer.playbackState == Player.STATE_BUFFERING && it.isShown && it.width > 0
                        }
                    }
                    screen.onActivity {
                        assertTrue("Player should use the same progress indicator as thumbnails", spinner is LoadingIndicator)
                        val mini = it.layoutInflater.inflate(R.layout.playback_mini, null)
                        assertTrue("Mini player should use the same progress indicator", mini.findViewById<View>(indicatorId) is LoadingIndicator)
                    }

                    if (screen.onActivity { ValueAnimator.areAnimatorsEnabled() }) {
                        val animation = screen.onActivity { (spinner as LoadingIndicator).indeterminateDrawable as Animatable2 }
                        val loops = CountDownLatch(2)
                        val callback = object : Animatable2.AnimationCallback() {
                            override fun onAnimationEnd(drawable: Drawable) { loops.countDown() }
                        }
                        screen.onActivity { animation.registerAnimationCallback(callback) }
                        try {
                            assertTrue("Buffering animation should repeat", loops.await(5, TimeUnit.SECONDS))
                        } finally {
                            screen.onActivity { animation.unregisterAnimationCallback(callback) }
                        }
                    }
                    screen.onActivity { it.miniPlayer.pause() }
                    awaitView(screen) { spinner.takeIf { spinner.visibility == View.GONE } }
                    screen.onActivity { it.miniPlayer.play() }
                    awaitView(screen) { spinner.takeIf { spinner.isShown } }
                } finally {
                    sendVideo.countDown()
                }
                awaitView(screen) { activity ->
                    indicator.takeIf { activity.miniPlayer.playbackState == Player.STATE_READY && it.visibility == View.GONE }
                }
            }
        }
    }

    @Test
    fun refreshedQualityTracksMediaIdAcrossRotatedLinksAndDuplicateLabels() {
        fun variants(signature: String, ids: List<String?>): List<PlaybackSource> {
            val play = ids.mapIndexed { index, id ->
                JSONObject().put("label", "HD").put("available", true)
                    .put("url", "https://media.example/$index?signature=$signature")
                    .put("media_id", id).put("is_original", false).put("width", 1280).put("height", 720)
            }
            return PlaybackSource.from(JSONObject().put("play", JSONArray(play)))
        }
        val original = variants("old", listOf("a", "b"))
        val picked = original.last()
        val renewed = variants("new", listOf("b", "a"))
        assertEquals(renewed.first(), renewed.matchingQuality(picked.mediaId, picked.isOriginal, picked.uniqueLabelIn(original), picked.uri))
        assertEquals(1280, picked.width)
        assertEquals(720, picked.height)
        assertEquals(false, picked.isOriginal)
        assertEquals(null, renewed.matchingQuality("removed", false, "HD"))
        val legacy = variants("old", listOf(null, null))
        val ambiguous = legacy.first()
        assertEquals(null, variants("new", listOf(null)).matchingQuality(null, null, ambiguous.uniqueLabelIn(legacy), ambiguous.uri))
        val unique = variants("new", listOf(null))
        assertEquals(unique.single(), unique.matchingQuality(null, null, "HD"))
    }

    @Test
    fun qualityChoiceRequestsSelectedStreamAndKeepsPausedPosition() {
        assumeTrue(Build.VERSION.SDK_INT >= 30)
        withNetworkVideo(instrument.context, "gesture_playback") { first, firstRequests ->
            withNetworkVideo(instrument.context, "subtitle_video") { second, secondRequests ->
                fun variant(label: String, url: Uri, available: Boolean = true) =
                    JSONObject().put("label", label).put("url", url.toString()).put("available", available)
                val options = JSONArray().put(variant("First", first)).put(variant("Second", second))
                    .put(variant("Restricted", first.buildUpon().appendQueryParameter("locked", "1").build(), false))
                val intent = Intent(instrument.targetContext, PlaybackActivity::class.java)
                    .putExtra("name", sampleName).putExtra("sources", JSONObject().put("play", options).toString())
                launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                    val surface = awaitView(screen) { activity ->
                        activity.fullVideoSurface?.takeIf {
                            activity.miniPlayer.playbackState == Player.STATE_READY && activity.miniPlayer.videoFormat?.width == 64
                        }
                    }
                    screen.onActivity { activity ->
                        activity.miniPlayer.pause()
                        activity.miniPlayer.seekTo(4_000L)
                        surface.showController()
                    }
                    assertTrue(firstRequests.get() > 0)
                    assertEquals(0, secondRequests.get())
                    fun openQuality() {
                        val button = awaitView(screen) { activity ->
                            activity.window.decorView.allViews.firstOrNull {
                                it.isShown && it.isClickable && it.contentDescription?.startsWith(activity.getString(R.string.ui_quality)) == true
                            }
                        }
                        screen.onActivity { assertTrue(button.performClick()) }
                    }
                    openQuality()
                    val row = awaitView(screen) { windowLabel(it, "Second") }
                    screen.onActivity {
                        val column = row.parent as android.view.ViewGroup
                        assertEquals(2, column.allViews.filterIsInstance<android.widget.RadioButton>().count())
                        assertTrue(row.performClick())
                        assertTrue(column.rootView.findViewById<View>(android.R.id.button1).performClick())
                    }
                    awaitView(screen) { activity ->
                        surface.takeIf { activity.miniPlayer.playbackState == Player.STATE_READY && activity.miniPlayer.videoFormat?.width == 128 }
                    }
                    assertTrue(secondRequests.get() > 0)
                    val label = screen.onActivity { activity ->
                        val player = activity.miniPlayer
                        assertEquals(second, player.currentMediaItem!!.localConfiguration!!.uri)
                        assertEquals(72, player.videoFormat!!.height)
                        assertEquals(4_000L, player.currentPosition)
                        assertTrue(!player.playWhenReady)
                        surface.showController()
                        activity.getString(R.string.playback_source_resolution, "Second", 72)
                    }
                    openQuality()
                    val selectedRow = awaitView(screen) { windowLabel(it, label) }
                    screen.onActivity {
                        assertEquals("128×72", selectedRow.tooltipText)
                        selectedRow.rootView.findViewById<View>(android.R.id.button2).performClick()
                    }
                    val restored = awaitFixtureActivity(PlaybackActivity::class.java) {
                        screen.onActivity { activity ->
                            // The launch intent can still contain the pre-refresh signatures.
                            val expired = variant("HD", second.buildUpon().path("/expired").build())
                            activity.intent.putExtra("sources", JSONObject().put("play", JSONArray().put(expired)).toString())
                            chooseBalancedProcessing(activity)
                        }
                    }
                    restored.use { current ->
                        awaitView(current) { activity ->
                            activity.fullVideoSurface?.takeIf {
                                activity.miniPlayer.currentMediaItem?.localConfiguration?.uri == second &&
                                    activity.miniPlayer.playbackState == Player.STATE_READY
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun playingVideoKeepsOpenMenusVisiblePastControllerTimeout() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val uri = Uri.parse("android.resource://${instrument.context.packageName}/raw/native_playback")
        launchFixtureActivity(PlaybackActivity::class.java,
            PlaybackActivity.localIntent(instrument.targetContext, uri, sampleName)).use { screen ->
            val surface = awaitView(screen) { activity ->
                activity.window.decorView.allViews.filterIsInstance<PlayerView>().firstOrNull {
                    it.player?.playbackState == Player.STATE_READY
                }
            }
            val toolbar = screen.onActivity { activity ->
                surface.player!!.apply {
                    volume = 0f
                    repeatMode = Player.REPEAT_MODE_ONE
                    play()
                }
                activity.window.decorView.allViews.filterIsInstance<Toolbar>().first()
            }
            for (overflow in listOf(true, false)) {
                val label = screen.onActivity { activity ->
                    activity.getString(if (overflow) R.string.ui_import_local_subtitles else R.string.ui_playback_speed)
                }
                screen.onActivity {
                    surface.controllerShowTimeoutMs = 800
                    surface.showController()
                    if (overflow) assertTrue(toolbar.showOverflowMenu())
                    else assertTrue(surface.findViewById<View>(androidx.media3.ui.R.id.exo_settings).performClick())
                }
                awaitView(screen) { windowLabel(it, label) }
                SystemClock.sleep(1400)
                screen.onActivity {
                    assertTrue("Video should keep playing", surface.player!!.isPlaying)
                    assertTrue("Lost $label while choosing", windowLabel(it, label)?.isShown == true)
                    assertTrue(surface.isControllerFullyVisible)
                    if (overflow) toolbar.dismissPopupMenus()
                }
            }
        }
    }

    @Test
    fun playbackRecoveryButtonsHaveSpaceBetweenThem() {
        val context = instrument.targetContext
        val missingVideo = Uri.parse("android.resource://${instrument.context.packageName}/raw/missing_spacing_fixture")
        val intent = PlaybackActivity.localIntent(context, missingVideo, sampleName)
        launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
            fun action(activity: PlaybackActivity, title: Int) = activity.window.decorView.allViews
                .filterIsInstance<Button>().firstOrNull {
                    it.isShown && it.isLaidOut && it.text.toString() == activity.getString(title)
                }
            val retry = awaitView(screen) { action(it, R.string.ui_retry_playback) }
            val external = awaitView(screen) { action(it, R.string.ui_external_player) }
            screen.onActivity { assertEquals(it.dp(8), external.top - retry.bottom) }
        }
    }

    @Test
    fun bufferingToolbarAndQualityDialogRemainLegible() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        checkAppearances(::checkToolbarAndQuality)
    }

    private fun checkToolbarAndQuality(mode: ThemeMode) {
        // Hold the connection until the dialog is inspected using the advertised stream sizes.
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val labels = listOf("原畫 · 1080p", "1080p", "720p")
            val sizes = listOf(1920 to 1080, 1920 to 1080, 1280 to 720)
            val sources = JSONArray(labels.mapIndexed { i, label ->
                val (width, height) = sizes[i]
                JSONObject().put("available", true).put("label", if (i == 0) label else label.uppercase())
                    .put("is_original", i == 0).put("width", width).put("height", height)
                    .put("url", "https://127.0.0.1:${server.localPort}/$i")
            })
            val intent = Intent(instrument.targetContext, PlaybackActivity::class.java)
                .putExtra("name", sampleName).putExtra("sources", JSONObject().put("play", sources).toString())
            launchFixtureActivity(PlaybackActivity::class.java, intent).use { scenario ->
                val toolbar = awaitView(scenario) { activity ->
                    activity.window.decorView.allViews.filterIsInstance<Toolbar>().firstOrNull { bar ->
                        bar.width > 0 && bar.findViewById<View>(R.id.playback_quality)?.isShown == true
                    }
                }
                scenario.onActivity { activity ->
                    assertEquals(if (mode == ThemeMode.Dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO,
                        activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                    val surface = activity.window.decorView.allViews.filterIsInstance<PlayerView>().first()
                    assertEquals(Configuration.UI_MODE_NIGHT_YES,
                        surface.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                    val title = toolbar.allViews.filterIsInstance<TextView>().first { it.text == sampleName }
                    assertReadable(title, toolbar, Color.WHITE)
                    assertTrue(title.width > activity.dp(72))
                    assertWhiteIcon(checkNotNull(toolbar.navigationIcon))
                    assertWhiteIcon(checkNotNull(toolbar.menu.getItem(0).icon))
                    assertWhiteIcon(checkNotNull(toolbar.overflowIcon))
                    assertTrue(activity.findViewById<TextView>(R.id.playback_unknown_duration).isShown)
                }
                capture(scenario, toolbar.rootView, "toolbar", mode, sampleName, darkSurface = true)
                scenario.onActivity { assertTrue(toolbar.findViewById<View>(R.id.playback_quality).performClick()) }
                val choice = awaitView(scenario) { activity -> windowLabel(activity, labels.first()) }
                val panel = scenario.onActivity { choice.rootView }
                scenario.onActivity { activity ->
                    val title = activity.getString(R.string.video_processing_title)
                    val cancel = activity.getString(android.R.string.cancel)
                    for (name in listOf(title, cancel)) {
                        assertReadable(label(panel, name)!!, panel, backing(mode))
                    }
                    labels.forEachIndexed { index, name ->
                        val row = checkNotNull(label(panel, name))
                        val (width, height) = sizes[index]
                        assertEquals("${width}×${height}", row.tooltipText)
                        assertReadable(row, panel, backing(mode))
                    }
                    assertTrue((choice as RadioButton).isChecked)
                    assertTrue(label(panel, activity.getString(R.string.video_window))!!.performClick())
                }
                val target = awaitView(scenario) { activity -> windowLabel(activity, activity.getString(R.string.video_window)) }
                scenario.onActivity { assertRoutingAccent(target as RadioButton) }
                capture(scenario, panel, "quality", mode, labels.first())
                scenario.onActivity { assertTrue(panel.findViewById<View>(android.R.id.button2).performClick()) }
                scenario.onActivity { assertTrue(toolbar.showOverflowMenu()) }
                val overflow = awaitView(scenario) { windowLabel(it, it.getString(R.string.ui_import_local_subtitles)) }
                capture(scenario, overflow.rootView, "overflow", mode, overflow.text.toString())
                scenario.onActivity { toolbar.dismissPopupMenus() }
            }
        }
    }

    @Test
    fun speedPopupAndDialogUsePlayerPaletteAndUpdatePlayer() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        checkAppearances(::checkSpeedAndTracks)
    }

    private fun checkSpeedAndTracks(mode: ThemeMode) {
        val uri = Uri.parse("android.resource://${instrument.context.packageName}/raw/native_playback")
        launchFixtureActivity(PlaybackActivity::class.java,
            PlaybackActivity.localIntent(instrument.targetContext, uri, sampleName)).use { scenario ->
            val surface = awaitView(scenario) { activity ->
                activity.window.decorView.allViews.filterIsInstance<PlayerView>()
                    .firstOrNull { it.player?.playbackState == Player.STATE_READY }
            }
            val total = scenario.onActivity {
                surface.player!!.pause()
                surface.showController()
                val panel = surface.findViewById<View>(R.id.playback_transport)
                val position = surface.findViewById<TextView>(androidx.media3.ui.R.id.exo_position)
                val duration = surface.findViewById<TextView>(androidx.media3.ui.R.id.exo_duration)
                assertTrue(duration.isShown)
                assertReadable(position, panel, Color.BLACK)
                assertReadable(duration, panel, Color.BLACK)
                duration.text.toString()
            }
            capture(scenario, surface.rootView, "transport", mode, total, darkSurface = true)
            scenario.onActivity {
                assertTrue(surface.findViewById<View>(androidx.media3.ui.R.id.exo_settings).performClick())
            }
            val speed = awaitView(scenario) { windowLabel(it, it.getString(R.string.ui_playback_speed)) }
            scenario.onActivity {
                assertReadable(speed, speed.rootView, backing(mode))
            }
            capture(scenario, speed.rootView, "settings", mode, speed.text.toString())
            scenario.onActivity {
                clickListRow(speed)
            }
            val normal = awaitView(scenario) { windowLabel(it, it.getString(R.string.ui_normal_speed)) }
            scenario.onActivity {
                assertReadable(normal, normal.rootView, backing(mode))
                assertReadable(normal.rootView.findViewById(android.R.id.button2), normal.rootView, backing(mode))
            }
            capture(scenario, normal.rootView, "speed", mode, normal.text.toString())
            scenario.onActivity {
                clickListRow(label(normal.rootView, "1.5×")!!)
                assertEquals(1.5f, surface.player!!.playbackParameters.speed, 0.001f)
            }
            fun audioChoices(): ListView {
                scenario.onActivity {
                    surface.showController()
                    assertTrue(surface.findViewById<View>(androidx.media3.ui.R.id.exo_settings).performClick())
                }
                val audio = awaitView(scenario) { windowLabel(it, it.getString(R.string.ui_audio_track)) }
                scenario.onActivity { clickListRow(audio) }
                val automatic = awaitView(scenario) { windowLabel(it, it.getString(R.string.ui_automatic)) }
                return scenario.onActivity { automatic.rootView.allViews.filterIsInstance<ListView>().first() }
            }
            val automatic = audioChoices()
            capture(scenario, automatic.rootView, "audio", mode, surface.context.getString(R.string.ui_automatic))
            scenario.onActivity {
                assertTrue(automatic.isItemChecked(0))
                assertTrue(automatic.performItemClick(automatic.getChildAt(1), 1, automatic.adapter.getItemId(1)))
                assertTrue(surface.player!!.trackSelectionParameters.overrides.values.any { it.type == C.TRACK_TYPE_AUDIO })
            }
            val manual = audioChoices()
            scenario.onActivity {
                assertTrue(manual.isItemChecked(1))
                assertTrue(manual.performItemClick(manual.getChildAt(0), 0, manual.adapter.getItemId(0)))
                assertTrue(surface.player!!.trackSelectionParameters.overrides.values.none { it.type == C.TRACK_TYPE_AUDIO })
                surface.showController()
                assertTrue(surface.findViewById<View>(R.id.playback_subtitles).performClick())
            }
            val captions = awaitView(scenario) { windowLabel(it, it.getString(R.string.ui_subtitles_off)) }
            capture(scenario, captions.rootView, "subtitles", mode, captions.text.toString())
            scenario.onActivity { assertTrue(captions.rootView.findViewById<View>(android.R.id.button2).performClick()) }
        }
    }

    private fun checkAppearances(check: (ThemeMode) -> Unit) {
        val prefs = instrument.targetContext.appearancePreferences()
        val previous = prefs.getString(APPEARANCE_THEME, null)
        try {
            for (mode in listOf(ThemeMode.Light, ThemeMode.Dark)) {
                assertTrue(prefs.edit().putString(APPEARANCE_THEME, mode.name).commit())
                check(mode)
            }
        } finally {
            assertTrue(prefs.edit().putString(APPEARANCE_THEME, previous).commit())
        }
    }

    private fun backing(mode: ThemeMode) = if (mode == ThemeMode.Dark) Color.BLACK else Color.WHITE

    private fun label(root: View, name: String) = root.allViews.filterIsInstance<TextView>()
        .firstOrNull { it.isShown && it.width > 0 && it.text.toString() == name }

    private fun windowLabel(activity: PlaybackActivity, name: String) = WindowInspector.getGlobalWindowViews()
        .filter { it !== activity.window.decorView && it.display?.displayId == activity.display?.displayId }
        .firstNotNullOfOrNull { label(it, name) }

    private fun clickListRow(label: TextView) {
        val list = label.rootView.allViews.filterIsInstance<ListView>().first { it.getPositionForView(label) >= 0 }
        val position = list.getPositionForView(label)
        assertTrue(list.performItemClick(list.getChildAt(position - list.firstVisiblePosition),
            position, list.adapter.getItemId(position)))
    }

    private fun <V : View> awaitView(scenario: FixtureActivity<PlaybackActivity>, find: (PlaybackActivity) -> V?): V {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            scenario.onActivity(find)?.let { return it }
            SystemClock.sleep(75)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Playback control did not appear")
    }

    private fun assertReadable(text: TextView, container: View, behind: Int) {
        val fg = text.currentTextColor
        val original = text.textColors
        val position = IntArray(2).also(text::getLocationInWindow)
        val offset = IntArray(2).also(container::getLocationInWindow)
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            // Draw the actual surface at the center of the label, removing only the glyphs.
            text.setTextColor(Color.TRANSPARENT)
            val canvas = Canvas(pixel)
            canvas.drawColor(behind)
            canvas.translate((offset[0] - position[0] - text.width / 2).toFloat(),
                (offset[1] - position[1] - text.height / 2).toFloat())
            container.draw(canvas)
            val bg = ColorUtils.compositeColors(pixel.getPixel(0, 0), behind)
            val contrast = ColorUtils.calculateContrast(fg, bg)
            assertTrue("${text.text}: fg=${Integer.toHexString(fg)}, bg=${Integer.toHexString(bg)}, ratio=$contrast",
                contrast >= 4.5)
        } finally {
            text.setTextColor(original)
            pixel.recycle()
        }
    }

    private fun assertWhiteIcon(icon: Drawable) {
        val saved = Rect(icon.bounds)
        val rendered = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        try {
            icon.setBounds(0, 0, 48, 48)
            icon.draw(Canvas(rendered))
            val pixels = IntArray(48 * 48)
            rendered.getPixels(pixels, 0, 48, 0, 0, 48, 48)
            val solid = pixels.filter { Color.alpha(it) >= 200 }
            assertTrue("Player icon has no visible white glyph",
                solid.isNotEmpty() && solid.all { ColorUtils.calculateLuminance(it) > 0.85 })
        } finally {
            icon.bounds = saved
            rendered.recycle()
        }
    }

    private fun capture(scenario: FixtureActivity<PlaybackActivity>, root: View, name: String,
                        mode: ThemeMode, sample: String, darkSurface: Boolean = mode == ThemeMode.Dark) {
        instrument.waitForIdleSync()
        // Include the settled One UI window tint and blur after the dialog entrance animation.
        SystemClock.sleep(400)
        val physicalId = InstrumentationRegistry.getArguments().getString("captureDisplayId")?.toULongOrNull()
        val composed = physicalId?.let {
            val automation = instrument.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("screencap -p -d $it"))
                .use(BitmapFactory::decodeStream)
        }
        val screen = composed ?: scenario.onActivity {
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }
        }
        try {
            File(instrument.targetContext.cacheDir, "qa-player-${mode.name.lowercase()}-$name.png").outputStream().use {
                screen.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            val rect = Rect()
            val foreground = scenario.onActivity {
                val text = checkNotNull(label(root, sample)) { "Missing $sample on $name" }
                val xy = IntArray(2).also(text::getLocationOnScreen)
                if (composed == null) {
                    val origin = IntArray(2).also(root::getLocationOnScreen)
                    xy[0] -= origin[0]
                    xy[1] -= origin[1]
                }
                rect.set(xy[0], xy[1], xy[0] + text.width, xy[1] + text.height)
                text.currentTextColor
            }
            assertTrue("$sample outside captured window: $rect", rect.intersect(0, 0, screen.width, screen.height))
            val colors = ArrayList<Int>()
            for (y in rect.top until rect.bottom step 4) for (x in rect.left until rect.right step 4) {
                colors.add(ColorUtils.compositeColors(screen.getPixel(x, y), if (darkSurface) Color.BLACK else Color.WHITE))
            }
            // A blurred One UI popup has many background shades. The flat glyph fill can be
            // the single most common color even though most pixels belong to its surface.
            colors.sortBy(ColorUtils::calculateLuminance)
            val bg = colors[colors.size / 2]
            val contrast = ColorUtils.calculateContrast(foreground, bg)
            val description = "${mode.name}/$name $sample rect=$rect fg=${foreground.toUInt().toString(16)} bg=${bg.toUInt().toString(16)}"
            assertTrue("$description contrast=$contrast", contrast >= 4.5)
            assertEquals(description, darkSurface, ColorUtils.calculateLuminance(bg) < 0.32)
        } finally {
            screen.recycle()
        }
    }
}
