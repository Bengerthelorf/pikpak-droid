package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@OptIn(UnstableApi::class)
class SubtitleOptionsTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val first = CloudFile("episode-2", "Fixture 2.mp4", false, parentId = "season")
    private val second = CloudFile("episode-10", "Fixture 10.mp4", false, parentId = "season")

    @Test fun matchingRequiresAUniqueLanguageAndSettingsStayWithinAccountAndMedia() {
        val names = listOf("Fixture 2.zh-Hans.srt", "Fixture 2.en.srt", "Fixture 2.zh-Hant.srt")
        assertEquals(1, preferredSubtitleIndex(first.name, names, SubtitleLanguage.English))
        assertEquals(2, preferredSubtitleIndex(first.name, names, SubtitleLanguage.Traditional))
        assertEquals(null, preferredSubtitleIndex(first.name, names + names[1], SubtitleLanguage.English))
        assertEquals(null, preferredSubtitleIndex(second.name, names, SubtitleLanguage.English))
        val text = "測試字幕"
        val big5 = text.toByteArray(Charset.forName("Big5"))
        assertEquals(text, decodeSubtitle(big5, SubtitleEncoding.Big5, SubtitleLanguage.English).decodeToString())
        assertEquals(text, decodeSubtitle(text.toByteArray(Charset.forName("GB18030")), SubtitleEncoding.Auto,
            SubtitleLanguage.Simplified).decodeToString())

        WorkspaceFixtureApplication(instrumentation.targetContext).use { app ->
            val store = SubtitleMemory(app)
            val selection = SubtitleOptions(SubtitleLanguage.Traditional, SubtitleEncoding.Big5, -1_250, 150,
                SubtitlePlacement.Raised, SubtitleStyle.Outline).selecting(SubtitleChoice.Cloud, "stable-id", names.last())
            store.write("fixture-a", first.id, selection)
            assertEquals(selection, SubtitleMemory(app).read("fixture-a", first.id))
            assertEquals(SubtitleOptions(), store.read("fixture-b", first.id))
            assertEquals(SubtitleOptions(), store.read("fixture-a", second.id))
        }
    }

    @Test fun localPlayerUsesPreferredEmbeddedLanguageAndCanAdvanceSubtitles() {
        val target = instrumentation.targetContext
        val raw = Uri.parse("android.resource://${instrumentation.context.packageName}/raw/subtitle_languages")
        val memory = SubtitleMemory(target.applicationContext)
        val owner = "embedded-fixture"
        val intent = PlaybackActivity.localIntent(target, raw, "Local caption fixture").putExtra("playbackAccountScope", owner)
        memory.write(owner, raw.toString(), SubtitleOptions(language = SubtitleLanguage.Japanese, delayMs = -1_000))
        try {
            launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                await("Japanese cue advanced into the first 1.5 seconds") {
                    screen.onActivity { activity ->
                        val player = activity.miniPlayer
                        val present = player.currentCues.cues.any { it.text?.toString() == "日本語の字幕" }
                        if (present) {
                            Log.i("InteractionFixture", "Japanese subtitle cue at_ms=${player.currentPosition} original_start_ms=1600")
                            assertTrue("Cue normally begins at 1.6 seconds", player.currentPosition in 530L until 900L)
                            player.pause()
                        }
                        present
                    }
                }
                screen.onActivity { activity ->
                    assertFalse(activity.miniPlayer.currentCues.cues.any { it.text?.toString() == "Embedded English" })
                }
            }
        } finally { memory.forget(owner) }
    }

    @Test fun sameNameCloudCaptionCanBeCorrectedDecodedDelayedAndReopened() {
        val target = instrumentation.targetContext
        val selectedName = "Fixture 2.zh-Hant.srt"
        val cue = "第二份繁體字幕"
        val ids = listOf("caption-a", "caption-b")
        val links = AtomicInteger()
        WorkspaceFixtureApplication(target).use { app ->
            val history = TransferHistory(app).apply { authenticate("subtitle-options-fixture@example.invalid") {} }
            val scope = checkNotNull(history.verifiedAccountScope())
            val memory = SubtitleMemory(target.applicationContext)
            val options = SubtitleOptions(SubtitleLanguage.Traditional, SubtitleEncoding.Big5, 1_000, 150,
                SubtitlePlacement.Raised, SubtitleStyle.Outline)
            memory.write(scope, first.id, options)
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            try {
                withNetworkVideo(instrumentation.context, rawResource = "subtitle_video") { url, _ ->
                    serveSubtitle("1\n00:00:01,250 --> 00:00:03,750\n$cue\n") { external ->
                        val gateway = fixtureGateway(url, external, ids, selectedName, links)
                        launchFixtureActivity(MainActivity::class.java, Intent(target, MainActivity::class.java)).use { workspace ->
                            val model = workspace.onActivity { activity ->
                                ViewModelProvider(activity, viewModelFactory {
                                    initializer { CloudModel(app, api = gateway, transferHistory = history) }
                                })["subtitle-options-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                            }
                            await("fixture signed in") { workspace.onActivity { model.signedIn && !model.loading } }
                            fun open() = awaitFixtureActivity(PlaybackActivity::class.java) {
                                workspace.onActivity { CloudActions(it, model).openFile(first) }
                            }
                            open().use { screen ->
                                ready(screen, first)
                                assertEquals(0, links.get())
                                screen.onActivity { activity ->
                                    val menu = activity.toolbar().menu
                                    (0 until menu.size()).map(menu::getItem)
                                        .single { it.title == activity.getString(R.string.ui_choose_cloud_subtitles) }
                                        .let { assertTrue((it as androidx.appcompat.view.menu.MenuItemImpl).invoke()) }
                                }
                                val labels = subtitleCandidateLabels(target, listOf(selectedName, selectedName))
                                await("both same-name candidates are distinguishable") {
                                    screen.onActivity { activity -> labels.all { label -> dialogLabel(activity, label) != null } }
                                }
                                screen.onActivity { activity ->
                                    val row = checkNotNull(dialogLabel(activity, labels[1]))
                                    val list = row.rootView.allViews.filterIsInstance<ListView>().first { it.getPositionForView(row) >= 0 }
                                    val position = list.getPositionForView(row)
                                    assertTrue(list.performItemClick(row, position, list.getItemIdAtPosition(position)))
                                }
                                waitForCaption(screen, cue)
                                assertEquals(ids[1], memory.read(scope, first.id).item)
                                assertEquals(options.style, memory.read(scope, first.id).style)
                                screen.onActivity(PlaybackActivity::closePlayback)
                            }
                            val previous = links.get()
                            open().use { screen ->
                                waitForCaption(screen, cue)
                                assertTrue(links.get() > previous)
                                screen.onActivity { activity ->
                                    assertTrue(activity.toolbar().menu.performIdentifierAction(R.id.playback_queue_next, 0))
                                }
                                ready(screen, second)
                                screen.onActivity { activity ->
                                    assertTrue(activity.miniPlayer.currentMediaItem?.localConfiguration?.subtitleConfigurations.orEmpty().isEmpty())
                                    assertFalse(activity.miniPlayer.currentCues.cues.any { it.text?.toString() == cue })
                                }
                                assertEquals(SubtitleOptions(), memory.read(scope, second.id))
                            }
                        }
                    }
                }
            } finally { memory.forget(scope) }
        }
    }

    private fun fixtureGateway(video: Uri, subtitle: Uri, ids: List<String>, label: String, links: AtomicInteger) =
        object : Gateway {
            private fun details(id: String, name: String, folder: Boolean = false, parent: String = "season") =
                JSONObject().put("id", id).put("name", name).put("kind", if (folder) "drive#folder" else "drive#file")
                    .put("parent_id", parent)

            private val files = listOf(details(first.id, first.name), details(second.id, second.name)) +
                ids.map { details(it, label) }

            override fun call(operation: String, vararg args: Pair<String, Any?>): Any {
                val fields = args.toMap()
                val id = fields["id"]
                return when (operation) {
                    "init" -> true
                    "files" -> if (fields["parent"] == "season") JSONArray(files)
                        else JSONArray().put(details("season", "Folder", folder = true, parent = ""))
                    "starred" -> JSONArray()
                    "info" -> if (id == "season") details("season", "Folder", folder = true, parent = "")
                        else files.single { it.getString("id") == id }
                    "links" -> if (id in ids) {
                        assertEquals("The user chose the second same-name caption", ids[1], id)
                        links.incrementAndGet()
                        JSONObject().put("download", subtitle.toString())
                    } else JSONObject().put("play", JSONArray().put(
                        JSONObject().put("available", true).put("label", "Fixture").put("url", video.toString()),
                    ))
                    else -> error("Unexpected fixture operation $operation")
                }
            }
        }

    private fun serveSubtitle(text: String, test: (Uri) -> Unit) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val tls = loopbackTls(instrumentation.context)
        val bytes = text.toByteArray(Charset.forName("Big5"))
        tls.serverSocketFactory.createServerSocket(0, 4, loopback).use { server ->
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    client.use {
                        runCatching {
                            it.soTimeout = 5_000
                            val input = it.getInputStream().bufferedReader()
                            check(input.readLine().startsWith("GET /caption.srt "))
                            while (!input.readLine().isNullOrEmpty()) { }
                            it.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                write(bytes)
                                flush()
                            }
                        }
                    }
                }
            }
            try { test(Uri.parse("https://127.0.0.1:${server.localPort}/caption.srt")) }
            finally { server.close(); worker.join(2_000) }
        }
    }

    private fun ready(screen: FixtureActivity<PlaybackActivity>, file: CloudFile) =
        await("playing ${file.name}") {
            screen.onActivity { activity ->
                val player = activity.miniPlayer
                player.currentMediaItem?.mediaId == file.id && player.playbackState == Player.STATE_READY
            }
        }

    private fun waitForCaption(screen: FixtureActivity<PlaybackActivity>, text: String) {
        await("Big5 cue after requested delay") {
            screen.onActivity { activity ->
                val player = activity.miniPlayer
                val found = player.currentCues.cues.any { it.text?.toString() == text }
                if (found) {
                    val at = player.currentPosition
                    Log.i("InteractionFixture", "Big5 subtitle cue at_ms=$at expected_start_ms=2250")
                    assertTrue("Delayed cue at $at ms", at in 2_175L until 4_825L)
                }
                found
            }
        }
    }

    private fun PlaybackActivity.toolbar() = window.decorView.allViews.filterIsInstance<Toolbar>().first()

    private fun dialogLabel(activity: PlaybackActivity, label: String) = WindowInspector.getGlobalWindowViews()
        .asReversed().asSequence().filter { it.display?.displayId == activity.window.decorView.display?.displayId }
        .flatMap { it.allViews }.filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == label }

    private fun await(label: String, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return
            SystemClock.sleep(35)
        }
        error("Expected $label")
    }
}
