package com.snaix.pikpak

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlaybackInteractionTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun pinchAndVerticalGesturesOwnInputAndBackUnlocksThePlayer() = playing { screen ->
        var pressedAt = SystemClock.uptimeMillis()
        screen.onActivity { activity ->
            val surface = activity.fullVideoSurface!!
            val overlay = surface.findViewById<PlaybackGestures>(R.id.playback_gestures)
            val video = surface.videoSurfaceView!!
            fun point(x: Float, y: Float) = x * overlay.width to y * overlay.height
            fun positions(x1: Float, x2: Float) = listOf(point(x1, .38f), point(x2, .38f))
            val first = point(.34f, .38f)
            send(overlay, pressedAt, MotionEvent.ACTION_DOWN, listOf(first))
            send(overlay, pressedAt, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                positions(.34f, .66f))
            send(overlay, pressedAt, MotionEvent.ACTION_MOVE, positions(.19f, .81f))
            assertTrue("the actual video surface zooms", video.scaleX >= 1.8f)
            send(overlay, pressedAt, MotionEvent.ACTION_CANCEL, positions(.19f, .81f))
            assertEquals("cancel restores the zoom before the gesture", 1f, video.scaleX, .01f)

            pressedAt = SystemClock.uptimeMillis()
            send(overlay, pressedAt, MotionEvent.ACTION_DOWN, listOf(first))
            send(overlay, pressedAt, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                positions(.34f, .66f))
            send(overlay, pressedAt, MotionEvent.ACTION_MOVE, positions(.19f, .81f))
            send(overlay, pressedAt, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                positions(.19f, .81f))
            send(overlay, pressedAt, MotionEvent.ACTION_UP, listOf(point(.19f, .38f)))
            assertTrue(video.scaleX >= 1.8f)
            val menu = activity.toolbar().menu
            assertTrue(menu.performIdentifierAction(R.id.playback_reset_zoom, 0))
            assertEquals(1f, video.scaleX, .01f)

            activity.window.attributes = activity.window.attributes.apply { screenBrightness = .5f }
            activity.miniPlayer.volume = .7f
            pressedAt = SystemClock.uptimeMillis()
            send(overlay, pressedAt, MotionEvent.ACTION_DOWN, listOf(point(.16f, .42f)))
            send(overlay, pressedAt, MotionEvent.ACTION_MOVE, listOf(point(.16f, .25f)))
            assertTrue(activity.window.attributes.screenBrightness > .65f)
            assertEquals(.7f, activity.miniPlayer.volume, .01f)
            send(overlay, pressedAt, MotionEvent.ACTION_CANCEL, listOf(point(.16f, .25f)))
            assertEquals(.5f, activity.window.attributes.screenBrightness, .01f)

            pressedAt = SystemClock.uptimeMillis()
            send(overlay, pressedAt, MotionEvent.ACTION_DOWN, listOf(point(.85f, .42f)))
            send(overlay, pressedAt, MotionEvent.ACTION_MOVE, listOf(point(.85f, .63f)))
            send(overlay, pressedAt, MotionEvent.ACTION_UP, listOf(point(.85f, .63f)))
            assertTrue(activity.miniPlayer.volume < .45f)
            assertEquals(.5f, activity.window.attributes.screenBrightness, .01f)
            assertFalse("edge adjustment does not enter mini-player", InAppPlayback.mini.value != null)

            assertTrue(menu.performIdentifierAction(R.id.playback_lock_controls, 0))
            assertTrue(activity.findViewById<View>(R.id.playback_unlock_controls).isShown)
            assertFalse(surface.useController)
            assertFalse(overlay.isShown)
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse(activity.findViewById<View>(R.id.playback_unlock_controls).isShown)
            assertFalse(activity.isFinishing)
            assertTrue(surface.useController)
        }
    }

    @Test fun longPressRestoresThePriorSpeedWhenASecondPointerCancelsIt() = playing { screen ->
        val start = SystemClock.uptimeMillis()
        fun overlay(activity: PlaybackActivity) = activity.findViewById<View>(R.id.playback_gestures)
        screen.onActivity { activity ->
            activity.miniPlayer.setPlaybackSpeed(1.25f)
            activity.miniPlayer.play()
        }
        await(screen, "playing before hold") { it.miniPlayer.isPlaying }
        screen.onActivity { activity ->
            val view = overlay(activity)
            send(view, start, MotionEvent.ACTION_DOWN, listOf(view.width * .37f to view.height * .24f))
        }
        await(screen, "temporary double speed") { it.miniPlayer.playbackParameters.speed == 2f }
        screen.onActivity { activity ->
            val view = overlay(activity)
            val points = listOf(view.width * .37f to view.height * .24f, view.width * .65f to view.height * .24f)
            send(view, start, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), points)
            assertEquals(1.25f, activity.miniPlayer.playbackParameters.speed, .001f)
            send(view, start, MotionEvent.ACTION_CANCEL, points)
            assertEquals(1.25f, activity.miniPlayer.playbackParameters.speed, .001f)
        }
    }

    @Test fun twelveMinuteSampleCommitsOneFineSeekAndCoalescesAccessibilitySteps() = playing { screen ->
        val targets = mutableListOf<Long>()
        var before = 0L
        var expected = 0L
        var measuredAt = 0
        fun bar(activity: PlaybackActivity) =
            activity.findViewById<PlaybackSeekBar>(androidx.media3.ui.R.id.exo_progress)
        screen.onActivity { activity ->
            val media = activity.miniPlayer
            assertEquals(720_000L, media.duration)
            media.pause()
            before = media.currentPosition
            measuredAt = activity.playbackNetworkSamples().count { it.event == PlaybackMilestone.Seek }
            val seek = bar(activity)
            seek.addListener(object : TimeBar.OnScrubListener {
                override fun onScrubStart(timeBar: TimeBar, position: Long) = Unit
                override fun onScrubMove(timeBar: TimeBar, position: Long) = Unit
                override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                    if (!canceled) targets += position
                }
            })
            val start = SystemClock.uptimeMillis()
            val innerWidth = seek.width - seek.paddingLeft - seek.paddingRight
            val x = seek.paddingLeft + .62f * innerWidth
            val y = seek.height / 2f
            val fineY = y - seek.context.dp(88)
            val horizontal = innerWidth * .18f
            expected = (720_000 * (.62 + .18 / 16)).toLong()
            send(seek, start, MotionEvent.ACTION_DOWN, listOf(x to y))
            send(seek, start, MotionEvent.ACTION_MOVE, listOf(x to fineY))
            for (part in 1..9) send(seek, start, MotionEvent.ACTION_MOVE, listOf(x + horizontal * part / 9 to fineY))
            assertTrue(targets.isEmpty())
            assertEquals(before, media.currentPosition)
            assertTrue(activity.findViewById<TextView>(R.id.playback_scrub_preview).text.contains("1/16"))
            send(seek, start, MotionEvent.ACTION_UP, listOf(x + horizontal to fineY))
            assertEquals(1, targets.size)
            assertTrue(abs(targets.single() - expected) <= 2L)
        }
        await(screen, "seek to first real decoded frame") { activity ->
            activity.playbackNetworkSamples().count { it.event == PlaybackMilestone.Seek } > measuredAt
        }
        screen.onActivity { activity ->
            val landed = activity.miniPlayer.currentPosition
            assertTrue(abs(landed - expected) <= 125L)
            val sample = activity.playbackNetworkSamples().last { it.event == PlaybackMilestone.Seek }
            Log.i("InteractionFixture", "fine seek duration=720000 target=$expected actual=$landed release_to_frame_ms=${sample.milliseconds}")
            val seek = bar(activity)
            val start = SystemClock.uptimeMillis()
            send(seek, start, MotionEvent.ACTION_DOWN, listOf(seek.width * .33f to seek.height / 2f))
            send(seek, start, MotionEvent.ACTION_CANCEL, listOf(seek.width * .33f to seek.height / 2f))
            assertEquals(1, targets.size)
            assertEquals(landed, activity.miniPlayer.currentPosition)

            val description = activity.getString(R.string.gesture_seek_forward_five)
            val node = seek.createAccessibilityNodeInfo()
            val action = node.actionList.single { it.label == description }.id
            repeat(3) { assertTrue(seek.performAccessibilityAction(action, null)) }
            assertEquals(1, targets.size)
        }
        await(screen, "coalesced accessibility adjustment") { targets.size == 2 }
        screen.onActivity {
            assertTrue(abs(targets.last() - expected - 15_000L) <= 125L)
            assertEquals(2, targets.size)
        }
    }

    private fun playing(test: (FixtureActivity<PlaybackActivity>) -> Unit) {
        val raw = Uri.parse("android.resource://${instrumentation.context.packageName}/raw/seek_long")
        val intent = PlaybackActivity.localIntent(instrumentation.targetContext, raw, "Long playback fixture")
        launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
            await(screen, "long video ready and transport measured") { activity ->
                val surface = activity.fullVideoSurface ?: return@await false
                surface.showController()
                activity.miniPlayer.playbackState == Player.STATE_READY &&
                    activity.findViewById<View>(androidx.media3.ui.R.id.exo_progress).width > 0
            }
            test(screen)
        }
    }

    private fun PlaybackActivity.toolbar() = window.decorView.allViews.filterIsInstance<Toolbar>().first()

    private fun await(screen: FixtureActivity<PlaybackActivity>, label: String, check: (PlaybackActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (screen.onActivity(check)) return
            SystemClock.sleep(30)
        }
        error("Expected $label")
    }

    private fun send(view: View, start: Long, action: Int, points: List<Pair<Float, Float>>) {
        val properties = points.indices.map { i ->
            MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }.toTypedArray()
        val coordinates = points.map { (left, top) ->
            MotionEvent.PointerCoords().apply { x = left; y = top; pressure = 1f; size = 1f }
        }.toTypedArray()
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, points.size,
            properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { view.dispatchTouchEvent(event) }
        finally { event.recycle() }
    }
}
