package com.snaix.pikpak.player

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import androidx.annotation.OptIn
import androidx.appcompat.widget.AppCompatTextView
import androidx.media3.common.ColorInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.ui.showWhen
import java.text.NumberFormat
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
internal class PlaybackDiagnostics(
    context: Context,
    private val player: ExoPlayer,
    private val processingStatus: () -> String,
) : AppCompatTextView(context) {
    private val numbers = NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply {
        maximumFractionDigits = 2
    }
    private val submittedFrames = AtomicInteger()
    private val frameListener = VideoFrameMetadataListener { _, _, _, _ -> submittedFrames.incrementAndGet() }
    private var sourceInfo = false
    private var statistics = false
    private var windowStart = 0L
    private var surfaceFps: Double? = null
    private val update = Runnable { refresh() }

    init {
        id = R.id.playback_diagnostics
        visibility = View.GONE
        textSize = 12f
        setTextColor(Color.WHITE)
        setBackgroundResource(R.drawable.playback_transport_background)
        setPadding(context.dp(10), context.dp(7), context.dp(10), context.dp(7))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
    }

    fun showDiagnostics(sourceInfo: Boolean, statistics: Boolean) {
        if (this.sourceInfo == sourceInfo && this.statistics == statistics) return
        this.sourceInfo = sourceInfo
        if (this.statistics != statistics) {
            this.statistics = statistics
            if (statistics) player.setVideoFrameMetadataListener(frameListener)
            else player.clearVideoFrameMetadataListener(frameListener)
            resetMeasurement()
        }
        showWhen(sourceInfo || statistics)
        removeCallbacks(update)
        if (visibility == View.VISIBLE) refresh()
    }

    fun resetMeasurement() {
        if (!statistics) return
        submittedFrames.set(0)
        windowStart = SystemClock.elapsedRealtime()
        surfaceFps = null
    }

    private fun refresh() {
        val info = buildList {
            if (sourceInfo) addAll(sourceLines())
            if (statistics) addAll(playbackLines())
        }.joinToString("\n")
        if (text.toString() != info) text = info
        postDelayed(update, 1_000)
    }

    private fun sourceLines(): List<String> {
        val format = player.videoFormat
        val unknown = context.getString(R.string.developer_unknown)
        val dimensions = if (format != null && format.width > 0 && format.height > 0) {
            "${format.width}×${format.height}"
        } else unknown
        val fps = fps(format?.frameRate?.toDouble()?.takeIf { it > 0 })
        val codec = format?.codecs ?: format?.sampleMimeType ?: unknown
        val color = format?.colorInfo?.let {
            if (ColorInfo.isTransferHdr(it)) "HDR" else "SDR"
        }
        val bitrate = when {
            format == null -> unknown
            format.averageBitrate > 0 -> context.getString(R.string.developer_bitrate_average, bitrate(format.averageBitrate))
            format.peakBitrate > 0 -> context.getString(R.string.developer_bitrate_peak, bitrate(format.peakBitrate))
            else -> unknown
        }
        return listOf(
            context.getString(R.string.developer_source_video, dimensions, fps),
            listOfNotNull(codec, color, context.getString(R.string.developer_source_bitrate, bitrate)).joinToString(" · "),
        )
    }

    private fun playbackLines(): List<String> {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - windowStart
        if (!player.isPlaying) resetMeasurement()
        else if (elapsed >= 1_000) {
            surfaceFps = submittedFrames.getAndSet(0) * 1_000.0 / elapsed
            windowStart = now
        }
        val displayRate = display?.refreshRate?.takeIf { it > 0 }?.let {
            context.getString(R.string.developer_hertz, numbers.format(it.toDouble()))
        } ?: context.getString(R.string.developer_unknown)
        val drops = player.videoDecoderCounters?.let {
            it.ensureUpdated()
            numbers.format(it.droppedBufferCount.toLong())
        } ?: context.getString(R.string.developer_unknown)
        return listOf(
            context.getString(R.string.developer_surface_fps, fps(surfaceFps), displayRate),
            processingStatus(),
            context.getString(
                R.string.developer_playback_counters, drops, numbers.format(player.playbackParameters.speed.toDouble()),
                numbers.format(player.totalBufferedDuration / 1_000.0),
            ),
        )
    }

    private fun fps(value: Double?): String = if (value != null && value.isFinite()) {
        context.getString(R.string.developer_fps, numbers.format(value))
    } else context.getString(R.string.developer_unknown)

    private fun bitrate(bitsPerSecond: Int): String = if (bitsPerSecond >= 1_000_000) {
        context.getString(R.string.developer_megabits, numbers.format(bitsPerSecond / 1_000_000.0))
    } else context.getString(R.string.developer_kilobits, numbers.format(bitsPerSecond / 1_000.0))
}
