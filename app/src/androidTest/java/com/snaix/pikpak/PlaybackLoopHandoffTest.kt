package com.snaix.pikpak

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.RadioButton
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
@SdkSuppress(minSdkVersion = 29)
class PlaybackLoopHandoffTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val target = instrument.targetContext

    @Test fun activeLoopSurvivesSourceSwitchAndStopsOnNextEpisode() {
        val app = target.applicationContext as DroidApplication
        assertFalse("QA application lock must be open", app.appPrivacy.state.value.locked)
        WorkspaceFixtureApplication(target).use { fixture ->
            val owner = TransferHistory(fixture).apply { authenticate("loop-handoff@example.invalid") {} }
                .verifiedAccountScope() ?: error("Missing fixture account")
            val first = QueueVideo("qa-loop-1", "QA Loop 1.mp4", "qa-loop-show")
            val second = QueueVideo("qa-loop-2", "QA Loop 2.mp4", "qa-loop-show")
            val store = PlaybackMarkStore(fixture)
            val firstKey = PlaybackMarkKey(owner, "cloud:${first.id}")
            val secondKey = PlaybackMarkKey(owner, "cloud:${second.id}")
            val marks = PlaybackMarks(bookmarks = listOf(1_500L), a = 2_000L, b = 3_300L)
            store.save(firstKey, marks)
            val queues = PlaybackQueues(fixture)
            val queue = queues.replace(owner, VideoQueue(listOf(first, second), first.id))
            val access = PlaybackAccess(owner, null, 1)
            withNetworkVideo(instrument.context, "subtitle_video") { primary, primaryRequests ->
                withNetworkVideo(instrument.context, "subtitle_video") { alternate, alternateRequests ->
                    val firstLinks = links("QA primary" to primary, "QA alternate" to alternate)
                    val secondLinks = links("QA next episode" to primary)
                    val session = PlaybackQueueSession(access, queues, { access }) { _, episode ->
                        assertEquals(second, episode)
                        EpisodeMedia(episode, secondLinks, WatchStart(0, false), emptyList(), emptyList())
                    }
                    instrument.runOnMainSync { PlaybackQueueHandoffs.offer(queue, session) }
                    val intent = PlaybackActivity.intent(fixture, first.file(), firstLinks, emptyList(), queueId = queue.id)
                    val gateway = object : Gateway {
                        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? =
                            error("Unexpected lookup for isolated playback: $operation")
                    }
                    val callback = fixtureCallback(queue.id, PlaybackActivity.Fixture(fixture, gateway))
                    instrument.runOnMainSync { app.registerActivityLifecycleCallbacks(callback) }
                    try {
                        launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                            val repeats = mutableListOf<Pair<String, Uri?>>()
                            screen.onActivity { activity ->
                                activity.miniPlayer.apply {
                                    pause()
                                    volume = 0f
                                    setAudioAttributes(AudioAttributes.DEFAULT, false)
                                    addListener(object : Player.Listener {
                                        override fun onPositionDiscontinuity(
                                            old: Player.PositionInfo, new: Player.PositionInfo, reason: Int,
                                        ) {
                                            if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                                                old.positionMs >= 3_300L && new.positionMs == 2_000L) {
                                                repeats += currentMediaItem?.mediaId.orEmpty() to currentMediaItem?.localConfiguration?.uri
                                            }
                                        }
                                    })
                                }
                            }
                            await(screen, "primary video ready and paused") {
                                it.playbackState == Player.STATE_READY && !it.playWhenReady && it.currentMediaItem?.mediaId == first.id
                            }
                            action(screen, R.id.playback_marks_action)
                            screen.onActivity { activity ->
                                val list = marksList(activity)
                                val index = markRow(activity, list, R.string.playback_loop_on)
                                assertTrue(index >= 0)
                                assertTrue(list.performItemClick(null, index, list.adapter.getItemId(index)))
                                activity.miniPlayer.play()
                            }
                            await(screen, "primary loop returns from B to A") { first.id to primary in repeats }
                            assertTrue(primaryRequests.get() > 0)
                            screen.onActivity { activity ->
                                activity.miniPlayer.pause()
                                activity.miniPlayer.seekTo(2_550L)
                            }
                            await(screen, "paused position within the loop") {
                                it.playbackState == Player.STATE_READY && !it.playWhenReady && it.currentPosition in 2_520L..2_580L
                            }

                            switchTo(screen, "QA alternate")
                            await(screen, "alternate retains the paused episode and position") {
                                it.playbackState == Player.STATE_READY && !it.playWhenReady &&
                                    it.currentMediaItem?.mediaId == first.id && it.currentMediaItem?.localConfiguration?.uri == alternate &&
                                    it.currentPosition in 2_520L..2_580L
                            }
                            assertTrue(alternateRequests.get() > 0)
                            assertEquals(marks, store.read(firstKey))
                            screen.onActivity { it.miniPlayer.play() }
                            await(screen, "alternate still returns from B to A") { first.id to alternate in repeats }
                            val before = repeatsCount(screen, repeats, first.id to primary)
                            switchTo(screen, "QA primary")
                            await(screen, "running source switch keeps playing and repeats on the primary") {
                                it.isPlaying && it.currentMediaItem?.localConfiguration?.uri == primary &&
                                    repeats.count { mark -> mark == first.id to primary } > before
                            }

                            action(screen, R.id.playback_queue_next)
                            await(screen, "next episode plays beyond the old endpoint") {
                                it.currentMediaItem?.mediaId == second.id && it.isPlaying && it.currentPosition >= 3_850L
                            }
                            assertEquals(second.id, queues.read(owner)?.current)
                            assertEquals(marks, store.read(firstKey))
                            assertEquals(PlaybackMarks(), store.read(secondKey))
                            assertEquals(0, screen.onActivity { repeats.count { it.first == second.id } })
                            action(screen, R.id.playback_marks_action)
                            screen.onActivity { activity ->
                                val list = marksList(activity)
                                assertEquals(-1, markRow(activity, list, R.string.playback_loop_on))
                                assertEquals(-1, markRow(activity, list, R.string.playback_loop_off))
                                activity.closePlayback()
                            }
                            instrument.sendStatus(2, Bundle().apply {
                                putString("loopHandoff", "A=2000 ms; B=3300 ms; paused switch preserved 2550 ms; " +
                                    "both sources returned to A; active switch resumed; next played beyond 3850 ms")
                            })
                        }
                    } finally {
                        instrument.runOnMainSync { app.unregisterActivityLifecycleCallbacks(callback) }
                    }
                }
            }
        }
    }

    private fun fixtureCallback(queueId: String, fixture: PlaybackActivity.Fixture) =
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, state: Bundle?) {
                if (activity is PlaybackActivity && activity.intent.getStringExtra("videoQueue") == queueId) {
                    activity.fixturePlayback = fixture
                }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }

    private fun links(vararg sources: Pair<String, Uri>) = JSONObject().put("play", JSONArray(sources.map { (label, uri) ->
        JSONObject().put("available", true).put("label", label).put("url", uri.toString())
    }))

    private fun marksList(activity: PlaybackActivity) = windows(activity).flatMap { it.allViews }
        .filterIsInstance<ListView>().last { it.isShown }

    private fun markRow(activity: PlaybackActivity, list: ListView, resource: Int): Int {
        val prefix = activity.getString(resource).substringBefore('%').trim()
        return (0 until list.count).firstOrNull { list.adapter.getItem(it).toString().startsWith(prefix) } ?: -1
    }

    private fun windows(activity: PlaybackActivity) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.display == activity.window.decorView.display }

    private fun switchTo(screen: FixtureActivity<PlaybackActivity>, label: String) {
        action(screen, R.id.playback_quality)
        screen.onActivity { activity ->
            val dialog = windows(activity).last { root ->
                root.allViews.filterIsInstance<RadioButton>().any { it.isShown && it.text.toString() == label }
            }
            val source = dialog.allViews.filterIsInstance<RadioButton>().single { it.text.toString() == label }
            assertTrue(source.performClick())
            assertTrue(dialog.findViewById<android.view.View>(android.R.id.button1).performClick())
        }
    }

    private fun action(screen: FixtureActivity<PlaybackActivity>, id: Int) {
        screen.onActivity { activity ->
            val toolbar = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first()
            assertTrue(toolbar.menu.performIdentifierAction(id, 0))
        }
    }

    private fun repeatsCount(screen: FixtureActivity<PlaybackActivity>, repeats: List<Pair<String, Uri?>>, source: Pair<String, Uri>) =
        screen.onActivity { repeats.count { it == source } }

    private fun await(screen: FixtureActivity<PlaybackActivity>, step: String, condition: (Player) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            if (screen.onActivity { condition(it.miniPlayer) }) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        val state = screen.onActivity {
            val player = it.miniPlayer
            "state=${player.playbackState} playing=${player.isPlaying} media=${player.currentMediaItem?.mediaId}" +
                " position=${player.currentPosition} error=${player.playerError?.errorCodeName}"
        }
        error("$step ($state)")
    }
}
