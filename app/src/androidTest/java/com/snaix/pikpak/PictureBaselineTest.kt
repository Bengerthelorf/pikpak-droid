package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PictureBaselineTest {
    @get:Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext

    private enum class Run(val preset: VideoPreset, val frames: Int = 1, val sharpen: Boolean = false) {
        Native(VideoPreset.Native),
        MuLut(VideoPreset.Cinema),
        Cnn(VideoPreset.Animation),
        Sharpen(VideoPreset.Native, sharpen = true),
        Twice(VideoPreset.Native, frames = 2),
        Thrice(VideoPreset.Native, frames = 3),
        FourTimes(VideoPreset.Native, frames = 4),
    }

    private data class Frame(val callbackNs: Long, val releaseNs: Long, val ptsUs: Long)

    @Test fun shortPlaybackBaseline() {
        val args = InstrumentationRegistry.getArguments()
        val run = Run.entries.firstOrNull { it.name == args.getString("pictureRun") }
        val displayId = args.getString("displayId")?.toIntOrNull() ?: 0
        assumeTrue(run != null && displayId > 0)
        checkNotNull(run)
        val initial = telemetry(context)
        requireThermalHeadroom(initial)
        val target = if (run.preset == VideoPreset.Native) VideoTarget.None else VideoTarget(720)
        val quality = VideoQualitySettings(context.appearancePreferences())
        quality.saveProcessing(run.preset, run.frames, mapOf("360" to target), run.sharpen)
        val video = Uri.parse("android.resource://${instrument.context.packageName}/raw/quality_motion")
        val intent = PlaybackActivity.localIntent(context, video, "QA picture baseline").putExtra(
            InAppPlayback.EXTRA_RECOVER,
            Bundle().apply {
                putBoolean("playing", false)
                putString("videoPreset", run.preset.name)
                putString("videoTarget", target.name)
                putInt("frameMultiplier", run.frames)
                putBoolean("sharpen", run.sharpen)
            },
        ).putExtra("playbackAccountScope", "")
        launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
            screen.onActivity { activity ->
                val surface = checkNotNull(activity.fullVideoSurface)
                check(activity.display?.displayId == displayId)
                activity.window.attributes = activity.window.attributes.apply { screenBrightness = .45f }
                surface.layoutParams = FrameLayout.LayoutParams(1280, 720, Gravity.CENTER)
                surface.hideController()
                if (run.preset != VideoPreset.Native) activity.miniPlayer.play()
            }
            await(screen, "first frame or enhancement") { activity ->
                activity.miniPlayer.playbackState == Player.STATE_READY &&
                    checkNotNull(activity.fullVideoSurface).width == 1280 &&
                    (run.preset == VideoPreset.Native ||
                        activity.renderedEnhancement()?.output?.let { it.width == 1280 && it.height == 720 } == true)
            }
            val conditions = screen.onActivity { activity ->
                val surface = checkNotNull(activity.fullVideoSurface)
                val player = activity.miniPlayer
                val format = checkNotNull(player.videoFormat)
                check(format.width == 640 && format.height == 360 && abs(format.frameRate - 14f) < .05f)
                val display = checkNotNull(surface.display)
                check(abs(display.refreshRate - 60f) < 1f)
                val applied = activity.renderedEnhancement()
                if (run.preset == VideoPreset.Native) check(applied == null)
                else check(applied?.output?.width == 1280 && applied.output.height == 720)
                JSONObject().put("requestedPreset", run.preset.name)
                    .put("requestedMultiplier", run.frames).put("requestedSharpen", run.sharpen)
                    .put("target", target.name).put("source", "${format.width}x${format.height}")
                    .put("sourceFps", format.frameRate.toDouble()).put("codec", format.codecs)
                    .put("viewport", "${surface.width}x${surface.height}")
                    .put("surfaceView", surface.videoSurfaceView?.let { "${it.width}x${it.height}" })
                    .put("glOutput", applied?.output?.let { "${it.width}x${it.height}" })
                    .put("modelInput", applied?.modelInput?.let { "${it.width}x${it.height}" })
                    .put("modelOutput", applied?.modelOutput?.let { "${it.width}x${it.height}" })
                    .put("displayId", displayId).put("refreshHz", display.refreshRate.toDouble())
                    .put("brightnessOverride", activity.window.attributes.screenBrightness.toDouble())
                    .put("speed", player.playbackParameters.speed.toDouble())
            }
            screen.onActivity { activity ->
                activity.findViewById<PlaybackDiagnostics>(R.id.playback_diagnostics)?.showDiagnostics(true, true)
                activity.miniPlayer.play()
            }
            SystemClock.sleep(1_450)
            val realCadence = screen.onActivity { activity ->
                val panel = activity.findViewById<PlaybackDiagnostics>(R.id.playback_diagnostics)
                val label = if (run.frames > 1) {
                    activity.getString(R.string.video_frame_active, 14, 14 * run.frames).also {
                        check(panel.text.contains(it)) { "Expected $it, diagnostics were ${panel.text}" }
                    }
                } else activity.getString(R.string.developer_interpolation_off)
                panel.showDiagnostics(false, false)
                label
            }

            val frames = ConcurrentLinkedQueue<Frame>()
            val metadata = VideoFrameMetadataListener { pts, release, _, _ -> frames += Frame(System.nanoTime(), release, pts) }
            val buffering = mutableListOf<Pair<Long, Boolean>>()
            val state = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    buffering += System.nanoTime() to (playbackState == Player.STATE_BUFFERING)
                }
            }
            val layers = shell("dumpsys SurfaceFlinger --list").lineSequence().map(String::trim).filter {
                it.startsWith("SurfaceView[") && context.packageName in it && "PlaybackActivity" in it && "BLAST" in it
            }.distinct().toList()
            val presentations = layers.associateWith { mutableSetOf<Long>() }
            val fenceRows = layers.associateWith { mutableSetOf<String>() }
            val before = telemetry(context)
            requireThermalHeadroom(before)
            val (begin, countersBefore) = screen.onActivity { activity ->
                val player = activity.miniPlayer
                check(player.isPlaying)
                player.setVideoFrameMetadataListener(metadata)
                player.addListener(state)
                System.nanoTime() to readCounters(player)
            }
            var stoppedForThermals = false
            repeat(4) {
                if (stoppedForThermals) return@repeat
                SystemClock.sleep(870)
                layers.forEach { layer ->
                    val escaped = "'" + layer.replace("'", "'\\''") + "'"
                    shell("dumpsys SurfaceFlinger --latency $escaped").lineSequence().drop(1).forEach { row ->
                        val values = row.trim().split(Regex("\\s+")).mapNotNull(String::toLongOrNull)
                        if (values.size == 3) {
                            if (values[0] > 0L) fenceRows.getValue(layer).add(row)
                            val present = values[1]
                            if (present > 0L && present != Long.MAX_VALUE) presentations.getValue(layer).add(present)
                        }
                    }
                }
                val sample = telemetry(context)
                if (sample.optInt("thermal") >= 2 || sample.optInt("batteryTenthsC", 0) > 435) stoppedForThermals = true
            }
            val (finish, countersAfter) = screen.onActivity { activity ->
                val player = activity.miniPlayer
                val ended = System.nanoTime()
                val counters = readCounters(player)
                player.clearVideoFrameMetadataListener(metadata)
                player.removeListener(state)
                player.pause()
                ended to counters
            }

            val elapsed = (finish - begin) / 1e9
            val submitted = frames.filter { it.callbackNs in begin..finish }
            val releaseGaps = submitted.zipWithNext().mapNotNull { (a, b) ->
                (b.releaseNs - a.releaseNs).takeIf { a.releaseNs > 0 && it in 1..500_000_000 }
            }.sorted()
            val releaseMedianMs = releaseGaps.getOrNull(releaseGaps.size / 2)?.div(1e6)
            val presented = presentations.mapValues { (_, timestamps) -> timestamps.count { it in begin..finish } }
            val validLayer = presented.entries.singleOrNull { it.value > 0 }
            var rebufferNs = 0L
            var start = 0L
            var stalls = 0
            for ((time, entering) in buffering) {
                if (entering && start == 0L) {
                    start = time
                    stalls++
                } else if (!entering && start != 0L) {
                    rebufferNs += time - start
                    start = 0L
                }
            }
            if (start != 0L) rebufferNs += finish - start
            val totals = countersAfter.indices.map { countersAfter[it] - countersBefore[it] }
            val result = conditions
                .put("mode", run.name).put("diagnosticCadence", realCadence)
                .put("seconds", elapsed).put("submitted", submitted.size).put("submittedFps", submitted.size / elapsed)
                .put("orderedMediaPts", submitted.zipWithNext().all { (a, b) -> a.ptsUs < b.ptsUs })
                .put("scheduledReleaseMedianMs", releaseMedianMs ?: JSONObject.NULL)
                .put("inputQueued", totals[0]).put("codecRendered", totals[1]).put("codecDropped", totals[2])
                .put("codecDroppedInput", totals[3]).put("codecSkippedInput", totals[4]).put("codecSkippedOutput", totals[5])
                .put("rebufferCount", stalls).put("rebufferMs", rebufferNs / 1_000_000)
                .put("layerPresentCounts", JSONObject(presented))
                .put("layerFrameRows", JSONObject(fenceRows.mapValues { it.value.size }))
                .put("layerPresentFps", validLayer?.value?.div(elapsed) ?: JSONObject.NULL)
                .put("start", before).put("end", telemetry(context)).put("thermallyInterrupted", stoppedForThermals)
            Log.i("PictureBaseline", result.toString())
            check(!stoppedForThermals) { "Thermal limit reached during short run" }
            check(submitted.isNotEmpty()) { "No submitted frames in the measurement window" }
        }
    }

    private fun requireThermalHeadroom(info: JSONObject) {
        check(info.optInt("thermal") <= 1 && info.optInt("batteryTenthsC", 999) <= 430) {
            "Device is outside the short-run start band: $info"
        }
    }

    private fun telemetry(context: Context): JSONObject {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val gauge = context.getSystemService(BatteryManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        fun read(property: Int): Any = gauge.getLongProperty(property).takeUnless { it == Long.MIN_VALUE } ?: JSONObject.NULL
        return JSONObject().put("batteryTenthsC", battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1))
            .put("level", battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1))
            .put("plug", battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1))
            .put("voltageMv", battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1))
            .put("thermal", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1)
            .put("powerSaver", power.isPowerSaveMode)
            .put("chargeUah", read(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
            .put("currentUa", read(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
            .put("averageUa", read(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE))
            .put("energyNwh", read(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER))
    }

    private fun readCounters(exo: androidx.media3.exoplayer.ExoPlayer): List<Int> =
        checkNotNull(exo.videoDecoderCounters).let {
            it.ensureUpdated()
            listOf(it.queuedInputBufferCount, it.renderedOutputBufferCount, it.droppedBufferCount,
                it.droppedInputBufferCount, it.skippedInputBufferCount, it.skippedOutputBufferCount)
        }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrument.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun await(screen: FixtureActivity<PlaybackActivity>, what: String, predicate: (PlaybackActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 7_000
        while (SystemClock.elapsedRealtime() < end) {
            if (screen.onActivity(predicate)) return
            SystemClock.sleep(35)
        }
        error("Expected $what")
    }
}
