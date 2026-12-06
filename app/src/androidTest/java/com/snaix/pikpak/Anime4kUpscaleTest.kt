package com.snaix.pikpak

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.opengl.GLES20
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import androidx.annotation.OptIn
import androidx.appcompat.widget.SwitchCompat
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

@OptIn(UnstableApi::class)
class Anime4kUpscaleTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()

    @Test fun sharpeningIncreasesLocalContrastAndKeepsFlatAreasAndFrameSize() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        try {
            val columns = intArrayOf(48, 48, 48, 72, 128, 184, 208, 208, 208)
            val width = columns.size
            val height = 4
            val bitmap = Bitmap.createBitmap(IntArray(width * height) { index ->
                val luma = columns[index % width]
                Color.rgb(luma, luma, luma)
            }, width, height, Bitmap.Config.ARGB_8888)
            val input = GlUtil.createTexture(bitmap)
            bitmap.recycle()
            val output = GlUtil.createTexture(width, height, false)
            val fbo = GlUtil.createFboForTexture(output)
            val shader = VideoSharpen.toGlShaderProgram(instrument.targetContext, false) as BaseGlShaderProgram
            try {
                assertEquals(Size(width, height), shader.configure(width, height))
                GlUtil.focusFramebufferUsingCurrentContext(fbo, width, height)
                shader.drawFrame(input, 0)
                val pixels = ByteBuffer.allocateDirect(width * 4)
                GLES20.glReadPixels(0, 1, width, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                GlUtil.checkGlError()
                fun luma(x: Int) = pixels[x * 4].toInt() and 255
                assertEquals(columns[0], luma(0))
                assertEquals(columns.last(), luma(columns.lastIndex))
                assertTrue(luma(3) < columns[3])
                assertTrue(luma(5) > columns[5])
            } finally {
                shader.release()
                GlUtil.deleteFbo(fbo)
                GlUtil.deleteTexture(output)
                GlUtil.deleteTexture(input)
            }
        } finally {
            GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }

    @Test fun playerTogglePersistsSharpeningWithoutSelectingUpscaling() {
        val context = instrument.targetContext
        val quality = VideoQualitySettings(context.appearancePreferences())
        val uri = Uri.parse("android.resource://${instrument.context.packageName}/raw/upscale_portrait")
        val type = PlaybackActivity::class.java
        launchFixtureActivity(type, PlaybackActivity.localIntent(context, uri, "Sharpening")).use { screen ->
            fun menu(activity: PlaybackActivity) = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first().menu
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (SystemClock.elapsedRealtime() < deadline && !screen.onActivity {
                it.miniPlayer.playbackState == Player.STATE_READY && menu(it).findItem(R.id.playback_quality).isEnabled
            }) SystemClock.sleep(40)
            awaitFixtureActivity(type) {
                screen.onActivity { activity ->
                    assertTrue(menu(activity).performIdentifierAction(R.id.playback_quality, 0))
                    val label = activity.getString(R.string.video_sharpen)
                    val toggle = WindowInspector.getGlobalWindowViews().last().allViews.filterIsInstance<SwitchCompat>()
                        .single { it.text == label }
                    assertFalse(toggle.isChecked)
                    toggle.performClick()
                    assertTrue(toggle.rootView.findViewById<View>(android.R.id.button1).performClick())
                }
            }.use { processed ->
                assertTrue(quality.sharpen)
                processed.onActivity { assertNull(it.renderedEnhancement()) }
            }
        }
    }

    @Test fun supportsSdrThrough4kIncludingPortrait() {
        val format = Format.Builder().setWidth(1280).setHeight(720).setColorInfo(ColorInfo.SDR_BT709_LIMITED).build()
        assertTrue(Anime4kUpscale.supports(format))
        assertTrue(Anime4kUpscale.supports(format.buildUpon().setWidth(720).setHeight(1280).build()))
        assertTrue(Anime4kUpscale.supports(format.buildUpon().setWidth(1920).setHeight(1080).build()))
        assertTrue(Anime4kUpscale.supports(format.buildUpon().setWidth(1281).build()))
        assertFalse(Anime4kUpscale.supports(null))
        for (transfer in listOf(C.COLOR_TRANSFER_ST2084, C.COLOR_TRANSFER_HLG)) {
            val hdr = ColorInfo.SDR_BT709_LIMITED.buildUpon().setColorTransfer(transfer).build()
            assertFalse(Anime4kUpscale.supports(format.buildUpon().setColorInfo(hdr).build()))
        }
        val drm = androidx.media3.common.DrmInitData(androidx.media3.common.DrmInitData.SchemeData(
            C.WIDEVINE_UUID, "video/mp4", byteArrayOf(1)))
        assertFalse(Anime4kUpscale.supports(format.buildUpon().setDrmInitData(drm).build()))
    }

    @Test fun fullMuLutMatchesThePublishedWeights() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        try {
            val effect = Anime4kUpscale(VideoPreset.Cinema, 32, 24)
            val shader = effect.toGlShaderProgram(instrument.targetContext, false) as BaseGlShaderProgram
            val width = 8
            val height = 6
            val pattern = IntArray(width * height) { index ->
                val x = index % width
                val y = height - 1 - index / width
                val luma = 45 + (x * 17 + y * 9 + x * y * 2) % 150
                Color.rgb(luma, luma, luma)
            }
            val bitmap = Bitmap.createBitmap(pattern, width, height, Bitmap.Config.ARGB_8888)
            val input = GlUtil.createTexture(bitmap)
            bitmap.recycle()
            val size = shader.configure(width, height)
            assertEquals(Size(32, 24), size)
            val output = GlUtil.createTexture(size.width, size.height, false)
            val fbo = GlUtil.createFboForTexture(output)
            try {
                GlUtil.focusFramebufferUsingCurrentContext(fbo, size.width, size.height)
                shader.drawFrame(input, 0L)
                val pixels = ByteBuffer.allocateDirect(size.width * size.height * 4)
                GLES20.glReadPixels(0, 0, size.width, size.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                GlUtil.checkGlError()
                // CPU reference using the published S/D/Y tables and four input rotations.
                val expected = listOf(Triple(0, 0, 43), Triple(4, 5, 62), Triple(7, 17, 117),
                    Triple(13, 6, 113), Triple(15, 12, 141), Triple(20, 9, 127),
                    Triple(24, 3, 136), Triple(19, 22, 31), Triple(31, 23, 138))
                for ((x, y, value) in expected) {
                    val address = ((size.height - 1 - y) * size.width + x) * 4
                    val actual = pixels[address].toInt() and 255
                    assertTrue("MuLUT pixel ($x,$y): expected $value, got $actual",
                        kotlin.math.abs(value - actual) <= 3)
                }
                assertEquals(EnhancedFrame(Size(width, height), size), effect.lastRenderedFrame)
            } finally {
                GlUtil.deleteFbo(fbo)
                GlUtil.deleteTexture(output)
                GlUtil.deleteTexture(input)
                shader.release()
            }
        } finally {
            GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, context)
        }
    }

    @Test fun selectablePresetsRenderTheRequestedFrameSizes() {
        val display = GlUtil.getDefaultEglDisplay()
        val context = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        try {
            val cases = listOf(
                Triple(VideoPreset.PowerSave, Size(640, 480), Size(960, 720)),
                Triple(VideoPreset.Balanced, Size(1280, 720), Size(1920, 1080)),
                Triple(VideoPreset.PowerSave, Size(1920, 1080), Size(3840, 2160)),
                Triple(VideoPreset.Cinema, Size(1920, 1080), Size(3840, 2160)),
                Triple(VideoPreset.Animation, Size(1920, 1080), Size(3840, 2160)),
                Triple(VideoPreset.Balanced, Size(2560, 1440), Size(3840, 2160)),
                Triple(VideoPreset.Cinema, Size(3840, 2160), Size(3840, 2160)),
            )
            for ((preset, source, target) in cases) {
                val bitmap = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.rgb(92, 150, 203))
                val input = GlUtil.createTexture(bitmap)
                bitmap.recycle()
                val output = GlUtil.createTexture(target.width, target.height, false)
                val fbo = GlUtil.createFboForTexture(output)
                val shader = Anime4kUpscale(preset, target.width, target.height).toGlShaderProgram(instrument.targetContext, false) as BaseGlShaderProgram
                try {
                    assertEquals(target, shader.configure(source.width, source.height))
                    GlUtil.focusFramebufferUsingCurrentContext(fbo, target.width, target.height)
                    val start = SystemClock.elapsedRealtimeNanos()
                    shader.drawFrame(input, 0)
                    GLES20.glFinish()
                    val millis = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
                    android.util.Log.i("VideoProcessingTest", "$preset $source -> $target: ${millis}ms")
                    val pixel = ByteBuffer.allocateDirect(4)
                    GLES20.glReadPixels(target.width / 2, target.height / 2, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel)
                    GlUtil.checkGlError()
                    val rgb = (0..2).map { pixel[it].toInt() and 255 }
                    assertTrue("$preset $rgb", rgb.zip(listOf(92, 150, 203)).all { (a, b) -> kotlin.math.abs(a - b) < 10 })
                } finally { shader.release(); GlUtil.deleteFbo(fbo); GlUtil.deleteTexture(output); GlUtil.deleteTexture(input) }
            }
        } finally { GlUtil.destroyEglSurface(display, surface); GlUtil.destroyEglContext(display, context) }
    }

    @Test fun togglingFromPlayerKeepsPausedPositionSpeedAndSubtitles() {
        // 192×108, 2:3 pixels and 90° rotation produce a 27:32 portrait window.
        val uri = Uri.parse("android.resource://${instrument.context.packageName}/raw/upscale_portrait")
        val activityType = PlaybackActivity::class.java
        var screen = launchFixtureActivity(activityType, PlaybackActivity.localIntent(instrument.targetContext, uri, "Anime4K"))
        fun menu(activity: PlaybackActivity) = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first().menu
        fun waitFor(label: String, condition: (PlaybackActivity) -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            do {
                if (screen.onActivity(condition)) return
                SystemClock.sleep(50)
            } while (SystemClock.elapsedRealtime() < deadline)
            val details = screen.onActivity { activity ->
                val player = activity.miniPlayer
                val tracks = player.currentTracks.groups.map { "${it.type}/${it.isSelected}/${it.isSupported}" }
                "lifecycle=${activity.lifecycle.currentState} destroyed=${activity.isDestroyed} " +
                    "enhanced=${activity.renderedEnhancement()} " +
                    "state=${player.playbackState} position=${player.currentPosition} play=${player.playWhenReady} " +
                    "error=${player.playerError?.errorCodeName} size=${player.videoSize.width}×${player.videoSize.height} " +
                    "frames=${player.videoDecoderCounters?.renderedOutputBufferCount} tracks=$tracks"
            }
            error("Timed out waiting for $label: $details")
        }
        try {
            waitFor("video format and available control") {
                it.miniPlayer.playbackState == Player.STATE_READY && menu(it).findItem(R.id.playback_quality).isEnabled
            }
            val selection = screen.onActivity {
                assertNull(it.renderedEnhancement())
                val player = it.miniPlayer
                loadTestDanmaku(it)
                player.pause()
                player.seekTo(3_200)
                player.setPlaybackSpeed(1.5f)
                val text = player.currentTracks.groups.first { group -> group.type == C.TRACK_TYPE_TEXT }
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(text.mediaTrackGroup, 0)).build()
                player.trackSelectionParameters
            }
            waitFor("paused subtitle selection") { it.miniPlayer.currentTracks.isTypeSelected(C.TRACK_TYPE_TEXT) }
            val comments = screen.onActivity { it.videoLayer?.snapshot() }
            for (enabled in listOf(true, false)) {
                screen = awaitFixtureActivity(activityType) {
                    screen.onActivity { it.selectVideoProcessing(if (enabled) VideoPreset.Balanced else VideoPreset.Native, VideoTarget.Window) }
                }
                waitFor("restored video and captions with upscale=$enabled") {
                    it.miniPlayer.playbackState == Player.STATE_READY && it.miniPlayer.currentTracks.isTypeSelected(C.TRACK_TYPE_TEXT) &&
                        (!enabled || it.renderedEnhancement() != null)
                }
                screen.onActivity {
                    val player = it.miniPlayer
                    assertEquals(enabled, it.renderedEnhancement() != null)
                    assertEquals(3_200L, player.currentPosition)
                    assertFalse(player.playWhenReady)
                    assertEquals(1.5f, player.playbackParameters.speed, 0f)
                    assertEquals(selection, player.trackSelectionParameters)
                    assertEquals(uri, player.currentMediaItem!!.localConfiguration!!.uri)
                    assertTrue("already loaded comments survive without reopening the source", it.videoLayer?.snapshot() == comments)
                    assertEquals(27f / 32f, checkNotNull(player.displayVideoAspect()), 0.0001f)
                    if (Build.VERSION.SDK_INT >= 33) {
                        val pip = playbackPipParams(player, it.fullVideoSurface!!, false)
                        assertEquals("PiP preserves rotated, non-square pixels", 27.0 / 32.0,
                            checkNotNull(pip.aspectRatio).toDouble(), 0.0001)
                    }
                }
            }
        } finally {
            screen.close()
        }
    }
}

internal fun chooseBalancedProcessing(activity: PlaybackActivity) {
    val menu = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first().menu
    check(menu.performIdentifierAction(R.id.playback_quality, 0))
    val dialog = android.view.inspector.WindowInspector.getGlobalWindowViews().last { root ->
        root.allViews.any { it is android.widget.RadioButton }
    }
    val windowLabel = activity.getString(R.string.video_window)
    check(dialog.allViews.filterIsInstance<android.widget.RadioButton>().first { it.text == windowLabel }.performClick())
    check(dialog.findViewById<android.view.View>(android.R.id.button1).performClick())
}
