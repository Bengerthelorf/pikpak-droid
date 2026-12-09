package com.snaix.pikpak

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.session.MediaController
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class PlaybackContinuityTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext

    @Test fun decisionsStayPerEpisodeWhileRulesFollowTheConfirmedWork() {
        WorkspaceFixtureApplication(target).use { fixture ->
            val first = CloudFile("first", "Harbor S01E01.mp4", false, parentId = "harbor")
            val work = checkNotNull(playbackWork(first, null))
            val following = checkNotNull(playbackWork(first.copy(id = "second", name = "Harbor S01E02.mp4"), null))
            val moved = checkNotNull(playbackWork(first.copy(name = "Unrelated file.mp4", parentId = "new"), work.binding))
            assertEquals(work.storageKey, following.storageKey)
            assertEquals(work.storageKey, moved.storageKey)
            assertNull(playbackWork(first.copy(name = "Unknown 03.mp4"), null))

            val intro = SkipInterval(2_000, 18_000)
            val outro = SkipInterval(135_000, 152_000)
            val rules = EpisodeSkipRules(intro, outro)
            val store = EpisodeSkips(fixture)
            store.save("fixture-a", work, rules)
            assertEquals(rules, EpisodeSkips(fixture).read("fixture-a", following))
            assertEquals(EpisodeSkipRules(), store.read("fixture-b", work))
            val state = EpisodeSkipState()
            assertNull(state.skip(2_000, 39_000, rules))
            assertEquals(intro, state.skip(2_100, 155_000, rules))
            assertNull(state.skip(2_300, 155_000, rules))
            assertNull(state.skip(136_000, 150_000, rules))
            assertEquals(outro, state.skip(137_000, 155_000, rules))
            state.reset()
            state.userSeek(30_000, 0, rules)
            assertNull(state.skip(2_000, 155_000, rules))
            state.cancel()
            assertNull(state.skip(140_000, 155_000, rules))
            state.reset()
            assertEquals(intro, state.skip(2_300, 155_000, rules))
            store.save("fixture-a", work, EpisodeSkipRules())
            assertEquals(EpisodeSkipRules(), store.read("fixture-a", work))
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun automaticSkipUsesThePlayerSeekAndUndoKeepsTheCurrentEpisodeUnskipped() {
        playing("seek_long") { screen ->
            screen.onActivity {
                it.applyEpisodeSkipRules(EpisodeSkipRules(intro = SkipInterval(0, 8_000)))
            }
            await(screen, "the original player seeks past the intro") { it.miniPlayer.currentPosition in 8_000..12_000 }
            val action = target.getString(R.string.skip_undo)
            fun undo() = WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.allViews }
                .filterIsInstance<TextView>().firstOrNull { it.isShown && it.isClickable && it.text.toString() == action }
            await(screen, "undo action is available") { undo() != null }
            screen.onActivity { assertTrue(checkNotNull(undo()).performClick()) }
            await(screen, "the same episode returns before the interval end") { it.miniPlayer.currentPosition < 4_000 }
            SystemClock.sleep(450)
            screen.onActivity {
                assertTrue(it.miniPlayer.currentPosition < 8_000)
                assertTrue(it.playbackNetworkSamples().count { sample -> sample.event == PlaybackMilestone.Seek } >= 1)
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun optedInAudioUsesTheExistingPlayerAndStopsFromTheMediaNotification() {
        playing("subtitle_dual_fixture") { screen ->
            val beforePlayer = screen.onActivity { it.miniPlayer }
            screen.onActivity { activity ->
                activity.miniPlayer.repeatMode = Player.REPEAT_MODE_ONE
                action(activity, R.string.audio_background)
            }
            choose(screen, R.string.audio_background_on)
            await(screen, "foreground media PlaybackAudioService registered") {
                val service = target.getSystemService(ActivityManager::class.java)
                @Suppress("DEPRECATION")
                service.getRunningServices(50).any { it.service.className == PlaybackAudioService::class.java.name && it.foreground }
            }
            val lease = screen.onActivity { checkNotNull(BackgroundAudio.current) }
            val controller = MediaController(target, lease.session.platformToken)
            var position = screen.onActivity { it.miniPlayer.currentPosition }
            launchFixtureActivity(MainActivity::class.java, Intent(target, MainActivity::class.java)).use {
                await(screen, "same player keeps audio after Activity loses visibility") { activity ->
                    activity.miniPlayer === beforePlayer && activity.miniPlayer.isPlaying &&
                        C.TRACK_TYPE_VIDEO in activity.miniPlayer.trackSelectionParameters.disabledTrackTypes &&
                        activity.miniPlayer.currentPosition != position
                }
                controller.transportControls.pause()
                await(screen, "media control pauses the same player") { !it.miniPlayer.playWhenReady }
                position = screen.onActivity { it.miniPlayer.currentPosition }
                controller.transportControls.play()
                await(screen, "media play resumes the same player") { it.miniPlayer.isPlaying && it.miniPlayer.currentPosition != position }
                val manager = target.getSystemService(NotificationManager::class.java)
                val action = manager.activeNotifications.firstOrNull {
                    it.notification.channelId == "background_audio"
                }?.notification?.actions?.firstOrNull { it.title.toString() == target.getString(R.string.audio_stop) }
                if (action != null) action.actionIntent.send()
                else target.startService(Intent(target, PlaybackAudioService::class.java).setAction("background_audio.stop")
                    .putExtra(PlaybackAudioService.LEASE, lease.id))
                await(screen, "background audio stopped and lease invalidated") { BackgroundAudio.current == null && it.isFinishing }
                Log.i("ContinuityFixture", "background_audio existing_player=true notification_stop=${action != null}")
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun reachingTheEndWhileHiddenReleasesBackgroundAudio() {
        playing("subtitle_dual_fixture") { screen ->
            screen.onActivity { activity -> action(activity, R.string.audio_background) }
            choose(screen, R.string.audio_background_on)
            await(screen, "audio service lease is active") { BackgroundAudio.current != null }
            launchFixtureActivity(MainActivity::class.java, Intent(target, MainActivity::class.java)).use {
                await(screen, "hidden playback is in audio-only mode") {
                    C.TRACK_TYPE_VIDEO in it.miniPlayer.trackSelectionParameters.disabledTrackTypes
                }
                screen.onActivity { activity ->
                    assertTrue(activity.miniPlayer.duration > 1_000)
                    activity.miniPlayer.seekTo(activity.miniPlayer.duration - 150)
                }
                await(screen, "hidden audio reaches its actual end") {
                    it.isFinishing || it.miniPlayer.playbackState == Player.STATE_ENDED
                }
                await(screen, "natural end releases the service and the player") { it.isFinishing && BackgroundAudio.current == null }
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun secondTextTrackYieldsToActualPositionedAssAndPgsWithoutChangingAudio() {
        val raw = fixtureUri("subtitle_dual_fixture")
        val owner = "dual-text-fixture"
        val options = SubtitleMemory(target)
        options.write(owner, raw.toString(), SubtitleOptions(delayMs = -150, secondDelayMs = 650))
        val intent = PlaybackActivity.localIntent(target, raw, "Text fixture").putExtra("playbackAccountScope", owner)
        try {
            launchFixtureActivity(PlaybackActivity::class.java, intent, ::readyMuted).use { screen ->
                await(screen, "initial text tracks ready") { it.miniPlayer.playbackState == Player.STATE_READY }
                val cue = "第二轨 · Secondary track"
                screen.onActivity {
                    it.miniPlayer.pause()
                    it.loadSecondSubtitle(fixtureUri("second_caption"), "second_caption.srt", remember = false)
                    it.miniPlayer.seekTo(900)
                }
                await(screen, "paused before the delayed subtitle start") {
                    it.miniPlayer.playbackState == Player.STATE_READY && it.miniPlayer.currentPosition in 850L..950L
                }
                assertFalse(screen.onActivity { visibleText(it, cue) })
                val originalAudio = screen.onActivity { audioSelection(it.miniPlayer) }
                assertTrue(originalAudio.isNotEmpty())
                screen.onActivity { it.miniPlayer.seekTo(1_700) }
                await(screen, "the delayed second text is visible alongside default text") {
                    visibleText(it, cue) && it.miniPlayer.currentCues.cues.any { c -> c.text != null }
                }
                screen.onActivity { activity ->
                    val rendered = checkNotNull(activity.fullVideoSurface).allViews.filterIsInstance<TextView>()
                        .single { it.text.toString() == cue }
                    assertTrue("Android font fallback can draw the fixture CJK characters", rendered.paint.hasGlyph("第"))
                }
                screen.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
                await(screen, "dual overlay remains readable after rotation") {
                    it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && visibleText(it, cue)
                }
                screen.onActivity {
                    selectLanguage(it.miniPlayer, "chi", "zh")
                    it.miniPlayer.seekTo(200)
                    it.miniPlayer.play()
                }
                await(screen, "positioned ASS retains its slot and suppresses the second text") {
                    val player = it.miniPlayer
                    val cues = player.currentCues.cues
                    val visible = player.currentPosition in 1_400L..2_300L &&
                        cues.any { c -> c.text?.contains("ASS 位置") == true } &&
                        hasPositionedPrimaryCaption(cues) && !visibleText(it, cue)
                    if (visible) player.pause()
                    else if (player.currentPosition in 1_450L..1_550L) {
                        Log.i("ContinuityFixture", "ASS observation cues=${cues.map { c -> c.text to c.line }} second=${visibleText(it, cue)}")
                    }
                    visible
                }
                screen.onActivity {
                    val cues = it.miniPlayer.currentCues.cues
                    Log.i("ContinuityFixture", "ASS cues=${cues.size} positioned=${cues.count { c -> c.line != Cue.DIMEN_UNSET }}")
                    selectLanguage(it.miniPlayer, "jpn", "ja")
                    it.miniPlayer.seekTo(0)
                    it.miniPlayer.play()
                }
                await(screen, "PGS bitmap takes precedence over second text") {
                    val player = it.miniPlayer
                    val rendered = player.currentPosition in 1_400L..2_300L &&
                        player.currentCues.cues.any { c -> c.bitmap != null } && !visibleText(it, cue)
                    if (rendered) player.pause()
                    rendered
                }
                screen.onActivity {
                    val media = it.miniPlayer
                    val bitmap = checkNotNull(media.currentCues.cues.firstNotNullOfOrNull(Cue::bitmap))
                    assertEquals(originalAudio, audioSelection(media))
                    Log.i("ContinuityFixture", "PGS bitmap=${bitmap.width}x${bitmap.height} audio=$originalAudio")
                }
            }
        } finally { options.forget(owner) }
    }

    @Test fun parsesBothSupportedSecondSubtitleFormatsAndKeepsOffsetsIndependent() {
        val prefs = SubtitleOptions(delayMs = -250, secondDelayMs = 750)
        val srt = "1\n00:00:00,500 --> 00:00:03,100\nTest\n"
        val vtt = "WEBVTT\n\n00:00:00.500 --> 00:00:03.100\nTest\n"
        for ((ext, data) in listOf("srt" to srt, "vtt" to vtt)) {
            assertTrue(supportsSecondSubtitle("fixture.$ext"))
            val track = readSecondSubtitle(data.byteInputStream(), "fixture.$ext", prefs)
            assertEquals("Test", track.getCues(600_000L).single().text.toString())
            assertTrue(track.getCues(200_000L).isEmpty())
        }
        assertFalse(supportsSecondSubtitle("fixture.ass"))
        assertFalse(supportsSecondSubtitle("fixture.sup"))
        assertEquals(prefs, SubtitleOptions.from(prefs.toJson()))
    }

    private fun fixtureUri(raw: String) = Uri.parse("android.resource://${instrumentation.context.packageName}/raw/$raw")

    private fun playing(raw: String, run: (FixtureActivity<PlaybackActivity>) -> Unit) {
        launchFixtureActivity(PlaybackActivity::class.java, PlaybackActivity.localIntent(target, fixtureUri(raw), "Audio fixture"),
            ::readyMuted).use {
            await(it, "sample begins") { activity -> activity.miniPlayer.isPlaying }
            run(it)
        }
    }

    private fun readyMuted(activity: PlaybackActivity): Boolean {
        activity.miniPlayer.volume = 0f
        return activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            activity.fullVideoSurface?.isShown == true
    }

    private fun action(activity: PlaybackActivity, resource: Int) {
        val menu = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first().menu
        val item = (0 until menu.size()).map(menu::getItem).single { it.title == target.getString(resource) }
        assertTrue((item as MenuItemImpl).invoke())
    }

    private fun choose(screen: FixtureActivity<PlaybackActivity>, resource: Int) {
        val text = target.getString(resource)
        fun list() = WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.allViews }
            .filterIsInstance<ListView>().firstOrNull { it.childCount > 0 && (0 until it.count).any { index ->
                it.getItemAtPosition(index).toString() == text
            } }
        await(screen, text) { list() != null }
        screen.onActivity {
            val options = checkNotNull(list())
            val index = (0 until options.count).first { options.getItemAtPosition(it).toString() == text }
            assertTrue(options.performItemClick(options.getChildAt(index - options.firstVisiblePosition), index, options.getItemIdAtPosition(index)))
        }
    }

    private fun visibleText(activity: PlaybackActivity, text: String) =
        activity.fullVideoSurface?.allViews?.filterIsInstance<TextView>()?.any { it.isShown && it.text.toString() == text } == true

    private fun selectLanguage(player: Player, vararg languages: String) {
        val picked = player.currentTracks.groups.asSequence().filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group -> (0 until group.length).map { group to it } }
            .single { (group, index) -> group.getTrackFormat(index).language in languages }
        assertTrue(picked.first.isTrackSupported(picked.second))
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(picked.first.mediaTrackGroup, picked.second)).build()
    }

    private fun audioSelection(player: Player): List<String?> =
        player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSelected).map { group.getTrackFormat(it).language }
        }

    private fun await(screen: FixtureActivity<PlaybackActivity>, label: String, ready: (PlaybackActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (screen.onActivity(ready)) return
            SystemClock.sleep(40)
        }
        assertTrue(label, screen.onActivity(ready))
    }
}
