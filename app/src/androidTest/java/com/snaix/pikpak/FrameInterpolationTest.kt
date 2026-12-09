package com.snaix.pikpak

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.RadioButton
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.C
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.Player
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultGlObjectsProvider
import androidx.media3.effect.GlShaderProgram
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.sin

@OptIn(UnstableApi::class)
class FrameInterpolationTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun measureOldAndNewGlCompletionForTwoInsertedFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pictureGpu") == "true")
        val context = instrumentation.targetContext
        val fixture = File(context.cacheDir, "qa-picture18")
        val display = GlUtil.getDefaultEglDisplay()
        val gl = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(gl, display)
        val width = 1280
        val height = 720
        try {
            fun texture(name: String): Int = GlUtil.createTexture(width, height, false).also { id ->
                val bytes = File(fixture, name).readBytes()
                check(bytes.size == width * height * 4)
                val rgba = ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { rewind() }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba)
                GlUtil.checkGlError()
            }
            val vertex = context.resources.openRawResource(R.raw.anime4k_vertex).bufferedReader().use { it.readText() }
            val old = listOf("frame_motion.glsl", "frame_interpolate.glsl")
                .map { GlProgram(vertex, File(fixture, it).readText()) }
            val new = listOf(R.raw.frame_motion, R.raw.frame_interpolate)
                .map { GlProgram(context, R.raw.anime4k_vertex, it) }
            val a = texture("gpu-a.rgba")
            val b = texture("gpu-b.rgba")
            val provider = DefaultGlObjectsProvider()
            val forward = createProcessingTexture(provider, 64, 36)
            val backward = createProcessingTexture(provider, 64, 36)
            val first = createProcessingTexture(provider, width, height)
            val second = createProcessingTexture(provider, width, height)
            try {
                for (program in old + new) {
                    program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
                    program.setFloatsUniform("uTexel", floatArrayOf(1f / width, 1f / height))
                }
                fun draw(program: GlProgram, target: GlTextureInfo) {
                    GlUtil.focusFramebufferUsingCurrentContext(target.fboId, target.width, target.height)
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                }
                fun pair(programs: List<GlProgram>) {
                    val (motion, render) = programs
                    motion.use()
                    motion.setFloatUniform("uSearchStep", 4f)
                    motion.setSamplerTexIdUniform("uFrom", a, 0)
                    motion.setSamplerTexIdUniform("uTo", b, 1)
                    draw(motion, forward)
                    motion.setSamplerTexIdUniform("uFrom", b, 0)
                    motion.setSamplerTexIdUniform("uTo", a, 1)
                    draw(motion, backward)
                    render.use()
                    render.setSamplerTexIdUniform("uA", a, 0)
                    render.setSamplerTexIdUniform("uB", b, 1)
                    render.setSamplerTexIdUniform("uForward", forward.texId, 2)
                    render.setSamplerTexIdUniform("uBackward", backward.texId, 3)
                    render.setFloatUniform("uPhase", 1f / 3)
                    draw(render, first)
                    render.setFloatUniform("uPhase", 2f / 3)
                    draw(render, second)
                    GLES20.glFinish()
                    GlUtil.checkGlError()
                }
                repeat(12) { pair(old); pair(new) }
                val samples = List(2) { mutableListOf<Long>() }
                repeat(80) { iteration ->
                    val order = if (iteration % 2 == 0) listOf(0, 1) else listOf(1, 0)
                    for (version in order) {
                        val start = System.nanoTime()
                        pair(if (version == 0) old else new)
                        samples[version] += System.nanoTime() - start
                    }
                }
                Log.i("PictureGpu", "renderer=${GLES20.glGetString(GLES20.GL_RENDERER)} width=$width height=$height")
                for ((index, times) in samples.withIndex()) {
                    val ordered = times.sorted()
                    Log.i("PictureGpu", "version=${if (index == 0) "old" else "new"} n=${times.size} " +
                        "medianMs=${ordered[39] / 1e6} p95Ms=${ordered[75] / 1e6}")
                }
            } finally {
                for (program in old + new) program.delete()
                for (target in listOf(forward, backward, first, second)) target.release()
                GlUtil.deleteTexture(a)
                GlUtil.deleteTexture(b)
            }
        } finally {
            GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, gl)
        }
    }

    @Test fun generatesAMotionCompensatedFrameAndKeepsMediaTimestamps() {
        val display = GlUtil.getDefaultEglDisplay()
        val gl = GlUtil.createEglContext(display)
        val surface = GlUtil.createFocusedPlaceholderEglSurface(gl, display)
        val width = 160
        val height = 100

        fun value(x: Int, y: Int): Int {
            val xx = x.coerceIn(0, width - 1)
            return (128 + 45 * sin(xx * 0.54 + y * 0.13) + 30 * sin(xx * 0.29 + y * 0.31)).toInt()
        }
        fun texture(shift: Int): GlTextureInfo {
            val pixels = IntArray(width * height) { index ->
                val v = value(index % width - shift, index / width)
                Color.rgb(v, v, v)
            }
            val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            return try {
                GlTextureInfo(GlUtil.createTexture(bitmap), C.INDEX_UNSET, C.INDEX_UNSET, width, height)
            } finally { bitmap.recycle() }
        }

        try {
            val effect = FrameInterpolation(2, 120f)
            val shader = effect.toGlShaderProgram(instrumentation.targetContext, false)
            val provider = DefaultGlObjectsProvider()
            val positions = mutableListOf<Long>()
            var rendered = ByteArray(0)
            shader.setErrorListener(Runnable::run) { throw it }
            shader.setOutputListener(object : GlShaderProgram.OutputListener {
                override fun onOutputFrameAvailable(frame: GlTextureInfo, presentationTimeUs: Long) {
                    positions.add(presentationTimeUs)
                    if (presentationTimeUs == 1_020_000L) {
                        GlUtil.focusFramebufferUsingCurrentContext(frame.fboId, width, height)
                        val pixels = ByteBuffer.allocateDirect(width * height * 4)
                        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                        GlUtil.checkGlError()
                        rendered = ByteArray(width * height * 4).also { pixels.get(it) }
                    }
                    shader.releaseOutputFrame(frame)
                }
            })
            val old = texture(0)
            val next = texture(6)
            try {
                shader.queueInputFrame(provider, old, 1_000_000L)
                shader.queueInputFrame(provider, next, 1_040_000L)
                assertEquals(listOf(1_000_000L, 1_020_000L, 1_040_000L), positions)
                assertEquals(InterpolatedCadence(25, 50), effect.cadence)
                var motionError = 0
                var blendError = 0
                for (y in 12 until height - 12) for (x in 16 until width - 16) {
                    val expected = value(x - 3, y)
                    val actual = rendered[(y * width + x) * 4].toInt() and 255
                    motionError += abs(expected - actual)
                    blendError += abs(expected - (value(x, y) + value(x - 6, y)) / 2)
                }
                assertTrue("Motion error $motionError should be smaller than frame blend error $blendError",
                    motionError < blendError * 0.7)
                shader.flush()
                shader.queueInputFrame(provider, old, 7_000_000L)
                assertEquals(listOf(1_000_000L, 1_020_000L, 1_040_000L, 7_000_000L), positions)
            } finally {
                shader.release()
                old.release()
                next.release()
            }
        } finally {
            GlUtil.destroyEglSurface(display, surface)
            GlUtil.destroyEglContext(display, gl)
        }
    }

    @Test fun installedPlayerHandsInterpolatedFramesToTheVideoSurface() {
        val context = instrumentation.targetContext
        val destination = Uri.parse("android.resource://${instrumentation.context.packageName}/raw/upscale_portrait")
        val type = PlaybackActivity::class.java
        launchFixtureActivity(type, PlaybackActivity.localIntent(context, destination, "Frame interpolation test")).use { screen ->
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < deadline &&
                !screen.onActivity { it.miniPlayer.playbackState == Player.STATE_READY }
            ) SystemClock.sleep(40)
            val processed = awaitFixtureActivity(type) {
                screen.onActivity { activity ->
                    val player = activity.miniPlayer
                    assertEquals(Player.STATE_READY, player.playbackState)
                    player.pause()
                    player.seekTo(0)
                    val menu = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first().menu
                    assertTrue(menu.performIdentifierAction(R.id.playback_quality, 0))
                    val radio = WindowInspector.getGlobalWindowViews().last().allViews.filterIsInstance<RadioButton>()
                        .single { it.contentDescription == activity.frameInterpolationLabel(2) }
                    val dialog = radio.rootView
                    radio.performClick()
                    assertTrue(radio.isChecked)
                    assertTrue(dialog.findViewById<View>(android.R.id.button1).performClick())
                }
            }
            processed.use {
                val presented = CopyOnWriteArrayList<Long>()
                it.onActivity { activity ->
                    activity.miniPlayer.setVideoFrameMetadataListener { pts, _, _, _ -> presented.add(pts) }
                    activity.miniPlayer.play()
                }
                val deadline = SystemClock.elapsedRealtime() + 8_000
                while (SystemClock.elapsedRealtime() < deadline && presented.size < 36) SystemClock.sleep(40)
                val gaps = presented.zipWithNext { first, second -> second - first }
                val inserted = gaps.count { it in 17_500L..23_500L }
                assertTrue("24 fps source should present 48 fps timestamps through Media3: $gaps", inserted >= 12)
                it.onActivity { activity -> assertEquals(Player.STATE_READY, activity.miniPlayer.playbackState) }
            }
        }
    }
}
