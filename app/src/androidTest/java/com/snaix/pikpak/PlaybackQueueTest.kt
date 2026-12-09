package com.snaix.pikpak

import android.content.Intent
import android.os.Process
import android.widget.TextView
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@OptIn(UnstableApi::class)
class PlaybackQueueTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val first = QueueVideo("2", "Series 2.mp4", "show")
    private val missing = QueueVideo("3", "Series 3.mp4", "show")
    private val second = QueueVideo("10", "Series 10.mp4", "show")
    private val last = QueueVideo("11", "Series 11.mp4", "show")
    private val videos = listOf(first, missing, second, last)

    @Test fun naturalOrderAndEditsKeepStableFileIdentity() {
        val giant = QueueVideo("large", "Series 999999999999999999999999.mp4", "show")
        val ordered = orderQueueVideos(
            (videos.reversed() + first + giant).map(QueueVideo::file) +
                listOf(CloudFile("folder", "Series 1.mp4", true), CloudFile("caption", "Series 1.srt", false)), "show",
        )
        assertEquals(videos + giant, ordered)
        val edited = VideoQueue(ordered, second.id).moving(second, -1).without(first).without(second)
        assertEquals(listOf(second, missing, last, giant), edited.videos)
        assertEquals(second, edited.currentVideo)

        val end = EpisodeGeneration()
        assertTrue(end.acceptEnd(end.value))
        assertFalse(end.acceptEnd(end.value))
        val previous = end.value
        val next = end.changed()
        assertFalse(end.acceptEnd(previous))
        assertTrue(end.acceptEnd(next))
    }

    @Test fun processRestartRestoresOrderPositionAndAutoplayInTheOwningAccount() {
        val phase = InstrumentationRegistry.getArguments().getString("queuePhase")
        val run = InstrumentationRegistry.getArguments().getString("queueRun")
        assumeTrue(phase in listOf("seed", "reopen") && run?.matches(Regex("[a-zA-Z0-9-]+")) == true)
        val directory = File(instrument.targetContext.cacheDir, "queue-restart-$run")
        val app = WorkspaceFixtureApplication(instrument.targetContext, directory)
        val queues = PlaybackQueues(app)
        val pid = File(app.filesDir, "pid")
        val restored = VideoQueue(listOf(first, second, missing), second.id, true, 19_500, 60_000, id = "restart")
        if (phase == "seed") {
            assertNull(queues.read("fixture-a"))
            queues.replace("fixture-a", restored)
            queues.replace("fixture-b", VideoQueue(listOf(last), last.id, id = "other"))
            pid.writeText(Process.myPid().toString())
        } else {
            app.use {
                assertNotEquals(pid.readText(), Process.myPid().toString())
                assertEquals(restored, queues.read("fixture-a"))
                assertEquals(last, queues.read("fixture-b")?.currentVideo)
                assertNull(queues.edit("fixture-b", restored.id) { it.copy(position = 1L) })
                assertNull(queues.edit("fixture-a", restored.id, first.id) { it.copy(position = 1L) })
                queues.forget("fixture-a")
                assertNull(queues.read("fixture-a"))
                assertEquals(last, queues.read("fixture-b")?.currentVideo)
            }
        }
    }

    @Test fun normalWorkspacePlaysDirectoryInOrderAndRendersSavedContinueWatching() {
        WorkspaceFixtureApplication(instrument.targetContext).use { app ->
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            val accounts = TransferHistory(app).apply { authenticate("queue-fixture@example.invalid") {} }
            val owner = checkNotNull(accounts.verifiedAccountScope())
            val directory = listOf(second, first)
            withNetworkVideo(instrument.context) { url, _ ->
                val links = makeLinks(url.toString())
                val gateway = object : Gateway {
                    override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                        val fields = args.toMap()
                        fun videoInfo(video: QueueVideo) = JSONObject().put("id", video.id)
                            .put("name", video.title).put("kind", "drive#file").put("parent_id", "show")
                        val folder = JSONObject().put("id", "show").put("name", "Show")
                            .put("kind", "drive#folder").put("parent_id", "")
                        return when (operation) {
                            "init" -> true
                            "files" -> if (fields["parent"] == "show") JSONArray(directory.map(::videoInfo))
                                else JSONArray().put(folder)
                            "starred" -> JSONArray()
                            "info" -> if (fields["id"] == "show") folder
                                else videoInfo(directory.single { it.id == fields["id"] })
                            "links" -> links
                            else -> error("Unexpected operation $operation")
                        }
                    }
                }
                val context = instrument.targetContext
                launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { workspace ->
                    val model = workspace.onActivity { activity ->
                        ViewModelProvider(activity, viewModelFactory {
                            initializer { CloudModel(app, api = gateway, transferHistory = accounts) }
                        })["playback-queue-fixture", CloudModel::class.java].also(activity::showFixture)
                    }
                    val clock = SystemClock.elapsedRealtime() + 10_000
                    while (!workspace.onActivity { model.signedIn && !model.loading }) {
                        check(SystemClock.elapsedRealtime() < clock) { "Workspace model did not load" }
                        SystemClock.sleep(20)
                    }
                    awaitFixtureActivity(PlaybackActivity::class.java) {
                        workspace.onActivity { activity -> CloudActions(activity, model).openFile(first.file()) }
                    }.use { playback ->
                        awaitReady(playback, first)
                        val stored = checkNotNull(PlaybackQueues(app).read(owner))
                        assertEquals(listOf(first, second), stored.videos)
                        playback.onActivity { it.closePlayback() }
                        PlaybackQueues(app).edit(owner, stored.id) { it.copy(position = 65_000, duration = 180_000) }
                    }
                    workspace.onActivity { model.open(Page.WatchHistory) }
                    val deadline = SystemClock.elapsedRealtime() + 10_000
                    while (!workspace.onActivity { activity ->
                        val visible = activity.window.decorView.allViews.filterIsInstance<TextView>()
                            .filter { it.isShown }.map { it.text.toString() }.toSet()
                        activity.getString(R.string.queue_continue) in visible && first.title in visible &&
                            activity.getString(R.string.watch_progress, "01:05", "03:00") in visible
                    }) {
                        check(SystemClock.elapsedRealtime() < deadline) { "Continue watching heading and stored progress were not rendered" }
                        SystemClock.sleep(20)
                    }
                    awaitFixtureActivity(PlaybackActivity::class.java) {
                        workspace.onActivity { activity ->
                            CloudActions(activity, model).resumeVideoQueue(checkNotNull(model.savedVideoQueue))
                        }
                    }.use { playback ->
                        awaitReady(playback, first)
                        playback.onActivity {
                            assertTrue(it.miniPlayer.currentPosition in 65_000L..67_000L)
                            it.closePlayback()
                        }
                    }
                }
            }
        }
    }

    @Test fun playerSkipsInvalidEpisodeAutoplaysOnceAndStopsWithAutoplayOff() {
        WorkspaceFixtureApplication(instrument.targetContext).use { app ->
            withNetworkVideo(instrument.context, rawResource = "subtitle_video") { url, requests ->
                val queues = PlaybackQueues(app)
                val queue = queues.replace("fixture-a", VideoQueue(videos, first.id))
                val access = PlaybackAccess("fixture-a", null, 1)
                val lookups = mutableListOf<String>()
                val links = makeLinks(url.toString())
                PlaybackQueueHandoffs.offer(queue, PlaybackQueueSession(access, queues, { access }) { _, video ->
                    lookups += video.id
                    if (video == missing) null else EpisodeMedia(video, links, WatchStart(0, false), emptyList(), emptyList())
                })
                val intent = PlaybackActivity.intent(instrument.targetContext, first.file(), links, emptyList(), queueId = queue.id)
                    .apply { removeExtra("accountGeneration") }
                launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                    awaitReady(screen, first)
                    screen.onActivity { activity ->
                        val player = activity.miniPlayer
                        player.setAudioAttributes(AudioAttributes.DEFAULT, false)
                        playToEnd(player)
                    }
                    await(screen, "first episode stays ended with autoplay off") {
                        it.miniPlayer.currentMediaItem?.mediaId == first.id && it.miniPlayer.playbackState == Player.STATE_ENDED
                    }
                    assertTrue(screen.onActivity { lookups.isEmpty() })
                    assertTrue(queues.read(access.owner)?.ended == true)

                    selectMenu(screen, R.id.playback_queue_next)
                    awaitReady(screen, second)
                    assertEquals(listOf(missing.id, second.id), screen.onActivity { lookups.toList() })
                    selectMenu(screen, R.id.playback_queue_previous)
                    awaitReady(screen, first)
                    assertEquals(listOf(missing.id, second.id, missing.id, first.id), screen.onActivity { lookups.toList() })

                    val emptyOverlay = screen.onActivity { activity ->
                        val empty = activity.videoLayer?.snapshot()
                        loadTestDanmaku(activity)
                        queues.edit(access.owner, queue.id) { it.copy(autoplay = true) }
                        activity.miniPlayer.trackSelectionParameters =
                            activity.miniPlayer.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                        empty
                    }
                    await(screen, "autoplay setting reflected in playback menu") {
                        it.findQueueMenu().findItem(R.id.playback_queue_title).isEnabled && queues.read(access.owner)?.autoplay == true
                    }
                    screen.onActivity { playToEnd(it.miniPlayer) }
                    awaitReady(screen, second)
                    screen.onActivity { activity ->
                        assertEquals(emptyOverlay, activity.videoLayer?.snapshot())
                        assertFalse(C.TRACK_TYPE_TEXT in activity.miniPlayer.trackSelectionParameters.disabledTrackTypes)
                        assertTrue(activity.miniPlayer.currentMediaItem?.localConfiguration?.subtitleConfigurations.orEmpty().isEmpty())
                        assertEquals(listOf(missing.id, second.id, missing.id, first.id, missing.id, second.id), lookups)
                        assertTrue(requests.get() >= 4)
                        activity.closePlayback()
                    }
                }
                assertEquals(second.id, queues.read(access.owner)?.current)
            }
        }
    }

    @Test fun delayedEpisodeAfterAccountChangeNeverReplacesMediaOrWritesNextAccount() {
        WorkspaceFixtureApplication(instrument.targetContext).use { app ->
            withNetworkVideo(instrument.context) { url, requests ->
                val queues = PlaybackQueues(app)
                val queue = queues.replace("fixture-a", VideoQueue(videos, first.id))
                val other = queues.replace("fixture-b", VideoQueue(listOf(last), last.id))
                val access = PlaybackAccess("fixture-a", null, 1)
                val current = AtomicReference(access)
                val waiting = CompletableDeferred<Unit>()
                val pending = CompletableDeferred<Unit>()
                val links = makeLinks(url.toString())
                PlaybackQueueHandoffs.offer(queue, PlaybackQueueSession(access, queues, { current.get() }) { _, video ->
                    waiting.complete(Unit)
                    pending.await()
                    EpisodeMedia(video, links, WatchStart(0, false), emptyList(), emptyList())
                })
                val intent = PlaybackActivity.intent(instrument.targetContext, first.file(), links, emptyList(), queueId = queue.id)
                    .apply { removeExtra("accountGeneration") }
                launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                    awaitReady(screen, first)
                    val before = requests.get()
                    selectMenu(screen, R.id.playback_queue_next)
                    await(screen, "old-account episode lookup started") { waiting.isCompleted }
                    current.set(PlaybackAccess("fixture-b", null, 2))
                    pending.complete(Unit)
                    await(screen, "old-account episode lookup discarded") {
                        it.findQueueMenu().findItem(R.id.playback_queue_next).isEnabled
                    }
                    assertEquals(first.id, screen.onActivity { it.miniPlayer.currentMediaItem?.mediaId })
                    assertEquals(before, requests.get())
                    assertEquals(first.id, queues.read(access.owner)?.current)
                    assertEquals(other, queues.read("fixture-b"))
                }
            }
        }
    }

    private fun PlaybackActivity.findQueueMenu() = window.decorView.allViews.filterIsInstance<Toolbar>().first().menu

    private fun selectMenu(screen: FixtureActivity<PlaybackActivity>, id: Int) {
        await(screen, "episode menu item $id enabled") { it.findQueueMenu().findItem(id).isEnabled }
        screen.onActivity { assertTrue(it.findQueueMenu().performIdentifierAction(id, 0)) }
    }

    private fun awaitReady(screen: FixtureActivity<PlaybackActivity>, video: QueueVideo) =
        await(screen, "Media3 ready for ${video.title}") { activity ->
            val player = activity.miniPlayer
            if (player.playbackState != Player.STATE_READY || player.currentMediaItem?.mediaId != video.id) false
            else { player.pause(); true }
        }

    private fun await(screen: FixtureActivity<PlaybackActivity>, label: String, check: (PlaybackActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (screen.onActivity(check)) return
            SystemClock.sleep(25)
        }
        val details = screen.onActivity {
            val player = it.miniPlayer
            "media=${player.currentMediaItem?.mediaId} state=${player.playbackState} " +
                "playWhenReady=${player.playWhenReady} pos=${player.currentPosition} duration=${player.duration} " +
                "lifecycle=${it.lifecycle.currentState} focus=${it.hasWindowFocus()} " +
                "finishing=${it.isFinishing} destroyed=${it.isDestroyed} error=${player.playerError?.errorCodeName}"
        }
        error("Expected $label ($details)")
    }

    private fun playToEnd(player: Player) {
        player.setPlaybackSpeed(2f)
        player.play()
    }

    private fun makeLinks(url: String) = JSONObject().put(
        "play", JSONArray().put(JSONObject().put("available", true).put("url", url).put("label", "Fixture")),
    )
}
