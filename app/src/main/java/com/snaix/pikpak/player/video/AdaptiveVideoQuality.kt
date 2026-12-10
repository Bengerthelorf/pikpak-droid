package com.snaix.pikpak.player.video

internal class AdaptiveVideoQuality {
    private var limited = false
    private var badWindows = 0
    private var goodWindows = 0

    fun reset() {
        limited = false
        interrupt()
    }

    fun interrupt() {
        badWindows = 0
        goodWindows = 0
    }

    fun observe(rendered: Int, dropped: Int, protectionActive: Boolean) {
        if (protectionActive) {
            limited = true
            interrupt()
            return
        }
        if (rendered < 0 || dropped < 0 || rendered + dropped < 12) {
            interrupt()
            return
        }
        val fraction = dropped.toDouble() / (rendered + dropped)
        if (!limited && dropped >= 3 && fraction >= .05) {
            goodWindows = 0
            if (++badWindows >= 2) {
                limited = true
                interrupt()
            }
        } else if (limited && fraction <= .01) {
            badWindows = 0
            if (++goodWindows >= 3) {
                limited = false
                interrupt()
            }
        } else {
            interrupt()
        }
    }

    fun decide(
        width: Int, height: Int, fps: Float, bitsPerSecond: Int, mime: String?,
        outputWidth: Int, outputHeight: Int, speed: Float, protectionActive: Boolean,
    ): Decision {
        val knownSource = width > 0 && height > 0 && fps.isFinite() && fps > 0f
        val inputRate = if (knownSource) width.toDouble() * height * fps else 0.0
        // Only compare average bitrates with a known codec and coded frame rate.
        // This detects a low bitrate for the format, not visual content or compression artifacts.
        val bitrateFloor = when (mime) {
            "video/avc" -> .045
            "video/hevc", "video/av01", "video/x-vnd.on2.vp9" -> .025
            else -> 0.0
        }
        val lowBitrate = knownSource && bitsPerSecond > 0 && bitsPerSecond / inputRate < bitrateFloor
        val intensive = knownSource && (fps * speed >= 48f || inputRate * speed > 62_208_000 ||
            outputWidth.toDouble() * outputHeight * fps * speed > 124_416_000)
        val restrained = protectionActive || limited
        return Decision(
            if (restrained || intensive || lowBitrate) VideoPreset.PowerSave else VideoPreset.Balanced,
            allowInterpolation = !restrained,
        )
    }

    data class Decision(val preset: VideoPreset, val allowInterpolation: Boolean)
}
