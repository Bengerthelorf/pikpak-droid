package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

@OptIn(UnstableApi::class)
@SdkSuppress(minSdkVersion = 29)
class DanmakuServiceUiTest {
    @Test fun settingsAndPlayerUseTheSameDisplayOptions() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val prefs = context.danmakuPreferences()
        val oldOpacity = prefs.all["opacity"] as? Int
        fun opacityDialog(): Pair<View, SeekBar> {
            val label = context.getString(R.string.danmaku_opacity)
            for (root in WindowInspector.getGlobalWindowViews().asReversed()) {
                val slider = root.allViews.filterIsInstance<SeekBar>().firstOrNull { it.contentDescription == label }
                if (slider != null) return root to slider
            }
            error("Danmaku opacity control is missing")
        }
        try {
            launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                screen.onActivity { activity ->
                    val fragment = activity.supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences)
                        as PreferenceFragmentCompat
                    checkNotNull(fragment.findPreference<Preference>("danmaku_appearance")).performClick()
                    val (root, slider) = opacityDialog()
                    slider.progress = 45
                    check(root.findViewById<View>(android.R.id.button1).performClick())
                }
            }
            assertEquals(55, DanmakuAppearance.read(prefs).opacity)
            val video = Uri.parse("android.resource://${instrument.context.packageName}/raw/gesture_playback")
            launchFixtureActivity(PlaybackActivity::class.java, PlaybackActivity.localIntent(context, video, "Danmaku")).use { screen ->
                menu(screen)
                click(screen, R.string.danmaku_appearance)
                screen.onActivity {
                    val (root, slider) = opacityDialog()
                    assertEquals(45, slider.progress)
                    check(root.findViewById<View>(android.R.id.button2).performClick())
                }
            }
            assertEquals(55, DanmakuAppearance.read(prefs).opacity)
        } finally {
            prefs.edit().apply {
                if (oldOpacity != null) putInt("opacity", oldOpacity) else remove("opacity")
            }.commit()
        }
    }

    @Test fun liveMovieFromPlayerMenu() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDanmaku") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(!context.getSharedPreferences("danmaku_service", Context.MODE_PRIVATE).contains("address"))
        val video = Uri.parse("android.resource://${instrumentation.context.packageName}/raw/gesture_playback")
        val intent = PlaybackActivity.localIntent(context, video, "你的名字.2016.1080p.mp4")
        launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
            menu(screen)
            click(screen, R.string.danmaku_search)
            click(screen, R.string.danmaku_find)
            val movie = await(screen, "official movie result") { activity ->
                dialogViews(activity).filterIsInstance<ListView>().flatMap { it.allViews }
                    .filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.startsWith("你的名字") }
                    ?.text?.toString()
            }
            click(screen, movie)
            loaded(screen)
            screen.onActivity { activity ->
                val layer = activity.videoLayer!!.view as DanmakuOverlay
                assertTrue(layer.isShown && layer.isAttachedToWindow)
                android.util.Log.i("DanmakuLive", "Player loaded ${layer.comments.size} comments")
            }
            menu(screen)
            click(screen, R.string.danmaku_off)
            assertFalse(screen.onActivity { (it.videoLayer!!.view as DanmakuOverlay).loaded })
        }
    }

    @Test fun switchServiceAndRestoreOnlyItsOwnEpisodeThroughPlayerMenu() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = WorkspaceFixtureApplication(context)
        val owner = UUID.randomUUID().toString()
        val history = TransferHistory(fixture).apply { activate(owner) }
        val bindings = fixture.getSharedPreferences("danmaku_matches", Context.MODE_PRIVATE)
        val controllers = java.util.WeakHashMap<PlaybackActivity, PlaybackDanmaku>()
        val file = CloudFile(UUID.randomUUID().toString(), "Private.File.S01E02.mkv", false, parentId = "synthetic-season")
        val next = file.copy(id = UUID.randomUUID().toString(), name = "Private.File.S01E03.mkv")
        val video = Uri.parse("android.resource://${instrumentation.context.packageName}/raw/gesture_playback")
        val tls = loopbackTls(instrumentation.context)
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        tls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val address = "https://127.0.0.1:${server.localPort}"
            val sourceA = "$address/library-a/token"
            val sourceB = "$address/library-b/token"
            val requests = CopyOnWriteArrayList<String>()
            val worker = thread(isDaemon = true, name = "danmaku UI fixture") {
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (error: SocketException) {
                        if (server.isClosed) break else throw error
                    }
                    client.use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().orEmpty().substringAfter("GET ").substringBefore(" HTTP")
                        while (!reader.readLine().isNullOrEmpty()) {}
                        requests.add(path)
                        val body = when (path) {
                            "/library-a/token/api/v2/search/episodes?anime=Example&v2=true&episode=2" ->
                                """{"animes":[{"animeTitle":"Example","episodes":[{"episodeId":7,"episodeTitle":"Two"}]}]}"""
                            "/library-a/token/api/v2/search/episodes?anime=Season%20Pair&v2=true" ->
                                """{"animes":[{"animeId":429,"animeTitle":"Synthetic season","episodes":[
                                    {"episodeId":22,"episodeTitle":"Episode 2"},{"episodeId":33,"episodeTitle":"Episode 3"},
                                    {"episodeId":44,"episodeTitle":"SP 1"}]}]}"""
                            "/library-a/token/api/v2/comment/22?withRelated=true" ->
                                """{"comments":[{"p":"1,1,255,123","m":"Season match two"}]}"""
                            "/library-a/token/api/v2/comment/33?withRelated=true" ->
                                """{"comments":[{"p":"2,1,255,123","m":"Season match three"}]}"""
                            "/library-a/token/api/v2/comment/7?withRelated=true" ->
                                """{"comments":[{"p":"1,1,255,123","m":"Fixture"}]}"""
                            else -> "{}"
                        }
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray())
                    }
                }
            }
            fun launch(snapshot: Bundle? = null, media: CloudFile = file): FixtureActivity<PlaybackActivity> {
                val intent = PlaybackActivity.localIntent(context, video, media.name)
                return launchFixtureActivity(PlaybackActivity::class.java, intent).also { screen ->
                    screen.onActivity { activity ->
                        val overlay = activity.videoLayer?.view as DanmakuOverlay
                        val controller = PlaybackDanmaku(activity, overlay, media.name, media.id, owner,
                            dataContext = fixture, playbackWork = { playbackWork(media, null) },
                            ownsPlayback = { history.verifiedAccountScope() == owner && InAppPlayback.isCurrent(activity) }) {}
                        controllers[activity] = controller
                        controller.restore(snapshot)
                        activity.findViewById<ImageButton>(R.id.playback_danmaku).setOnClickListener { controller.menu() }
                    }
                }
            }
            val match = digestKey("danmaku-match", "$owner:${file.id}", DanDanPlay.compatible(sourceA, DanmakuCache(fixture.cacheDir, owner)).serviceId)
            try {
                HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
                val snapshot = launch().use { screen ->
                    menu(screen)
                    configure(screen, "$sourceA/api/v2/")
                    click(screen, R.string.danmaku_search_custom)
                    await(screen, "editable title and episode") { activity ->
                        val fields = dialogViews(activity).filterIsInstance<EditText>().filter { it.isShown }.toList()
                        if (fields.size != 2) return@await null
                        assertEquals("Private File", fields[0].text.toString())
                        assertEquals("2", fields[1].text.toString())
                        fields[0].setText("Example")
                        true
                    }
                    assertTrue("No filename sent before search", requests.isEmpty())
                    click(screen, R.string.danmaku_find)
                    click(screen, "Example · Two")
                    loaded(screen)
                    assertEquals(7L, bindings.getLong(match, 0))
                    screen.onActivity { activity -> Bundle().also { checkNotNull(controllers[activity]).save(it) } }
                }
                launch(snapshot).use { screen ->
                    loaded(screen)
                    menu(screen)
                    configure(screen, sourceB)
                    assertNull(screen.onActivity { label(it, it.getString(R.string.danmaku_matched)) })
                    assertFalse(screen.onActivity { (it.videoLayer?.view as? DanmakuOverlay)?.loaded == true })
                    configure(screen, sourceA)
                    click(screen, R.string.danmaku_matched)
                    loaded(screen)
                    menu(screen)
                    configure(screen, sourceB)
                }
                launch(snapshot).use { screen ->
                    menu(screen)
                    await(screen, "second service menu") { label(it, it.getString(R.string.danmaku_search_custom)) }
                    assertFalse(screen.onActivity { (it.videoLayer?.view as? DanmakuOverlay)?.loaded == true })
                    assertNull(screen.onActivity { label(it, it.getString(R.string.danmaku_matched)) })
                }
                assertEquals(1, requests.count { "/search/" in it })
                assertEquals(1, requests.count { "/comment/" in it })
                assertTrue(requests.all { it.startsWith("/library-a/") })
                launch().use { screen ->
                    menu(screen)
                    configure(screen, sourceA)
                    click(screen, R.string.danmaku_season)
                    await(screen, "consent and editable title") { activity ->
                        dialogViews(activity).filterIsInstance<EditText>().singleOrNull { it.isShown }?.also {
                            assertEquals("Private File", it.text.toString())
                            it.setText("Season Pair")
                        }
                    }
                    assertEquals(1, requests.count { "/search/" in it })
                    click(screen, R.string.danmaku_find)
                    click(screen, "Synthetic season · 3")
                    assertEquals("Fixture", loaded(screen).comments.single().text)
                    menu(screen)
                    click(screen, R.string.danmaku_season_use)
                    await(screen, "per-episode correction removed") {
                        (it.videoLayer?.view as? DanmakuOverlay)?.comments?.singleOrNull()
                            ?.takeIf { comment -> comment.text == "Season match two" }
                    }
                    menu(screen)
                    click(screen, R.string.danmaku_offset)
                    await(screen, "offset input") { activity ->
                        dialogViews(activity).filterIsInstance<EditText>().singleOrNull { it.isShown }?.also { it.setText("700") }
                    }
                    click(screen, R.string.ui_save)
                    screen.onActivity { activity ->
                        activity.miniPlayer.setPlaybackSpeed(1.5f)
                        activity.miniPlayer.seekTo(1_400)
                        val overlay = activity.videoLayer?.view as DanmakuOverlay
                        assertEquals(700, overlay.offset)
                        assertEquals("Season match two", overlay.comments.single().text)
                    }
                }
                launch(media = next).use { screen ->
                    assertEquals("Season match three", loaded(screen).comments.single().text)
                    assertEquals(0, screen.onActivity { (it.videoLayer?.view as DanmakuOverlay).offset })
                    menu(screen)
                    click(screen, R.string.danmaku_season_remove)
                    assertFalse(screen.onActivity { (it.videoLayer?.view as DanmakuOverlay).loaded })
                }
                assertEquals(2, requests.count { "/search/" in it })
                assertEquals(3, requests.count { "/comment/" in it })
                assertTrue(requests.none { "Private" in it || file.id in it || next.id in it })
            } finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(previous)
                server.close()
                worker.join(5_000)
                fixture.close()
            }
        }
    }

    private fun dialogViews(activity: PlaybackActivity): Sequence<View> =
        WindowInspector.getGlobalWindowViews().asReversed().asSequence()
            .filter { it !== activity.window.decorView && it.display?.displayId == activity.window.decorView.display?.displayId &&
                it.hasWindowFocus() }
            .flatMap { it.allViews }

    private fun label(activity: PlaybackActivity, name: String): TextView? =
        dialogViews(activity).filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == name }

    private fun <T : Any> await(screen: FixtureActivity<PlaybackActivity>, description: String, read: (PlaybackActivity) -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        do {
            screen.onActivity(read)?.let { return it }
            SystemClock.sleep(40)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Timed out waiting for $description")
    }

    private fun click(screen: FixtureActivity<PlaybackActivity>, res: Int) = click(screen, screen.onActivity { it.getString(res) })

    private fun click(screen: FixtureActivity<PlaybackActivity>, name: String) {
        await(screen, name) { activity ->
            val view = label(activity, name) ?: return@await null
            val list = view.rootView.allViews.filterIsInstance<ListView>().firstOrNull { it.getPositionForView(view) >= 0 }
            val clicked = if (list == null) view.performClick() else {
                val pos = list.getPositionForView(view)
                list.performItemClick(list.getChildAt(pos - list.firstVisiblePosition), pos, list.getItemIdAtPosition(pos))
            }
            true.takeIf { clicked }
        }
    }

    private fun menu(screen: FixtureActivity<PlaybackActivity>) {
        await(screen, "danmaku beside subtitles") { activity ->
            val surface = activity.window.decorView.allViews.filterIsInstance<PlayerView>().firstOrNull()
            if (surface?.player?.playbackState != Player.STATE_READY) return@await null
            surface.showController()
            val button = surface.findViewById<ImageButton>(R.id.playback_danmaku)
            if (!button.isShown || !button.isLaidOut) return@await null
            val subtitles = surface.findViewById<ImageButton>(R.id.playback_subtitles)
            val row = surface.findViewById<ViewGroup>(R.id.playback_secondary_controls)
            assertSame(row, button.parent)
            assertSame(subtitles, row.getChildAt(row.indexOfChild(button) + 1))
            assertEquals(subtitles.left, button.right)
            assertEquals(subtitles.top, button.top)
            assertEquals(subtitles.width, button.width)
            assertEquals(subtitles.height, button.height)
            assertEquals(subtitles.imageTintList?.defaultColor, button.imageTintList?.defaultColor)
            assertNotNull(button.drawable)
            assertEquals(activity.getString(R.string.danmaku_title), button.contentDescription)
            val menu = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first().menu
            assertFalse((0 until menu.size()).any { menu.getItem(it).title == activity.getString(R.string.danmaku_title) })
            true.takeIf { button.performClick() }
        }
    }

    private fun configure(screen: FixtureActivity<PlaybackActivity>, address: String) {
        click(screen, R.string.danmaku_service)
        await(screen, "service address") { activity ->
            dialogViews(activity).filterIsInstance<EditText>().singleOrNull { it.isShown }?.also { it.setText(address) }
        }
        click(screen, R.string.ui_done)
        await(screen, "configured service menu") { label(it, it.getString(R.string.danmaku_search_custom)) }
    }

    private fun loaded(screen: FixtureActivity<PlaybackActivity>) =
        await(screen, "matched comments") { (it.videoLayer?.view as? DanmakuOverlay)?.takeIf { overlay -> overlay.loaded } }
}
