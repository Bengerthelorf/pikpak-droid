package com.snaix.pikpak

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveVideoQualityTest {
    @Test fun knownLowBitrateOrHighFrameWorkloadStartsWithPowerSave() {
        val quality = AdaptiveVideoQuality()
        fun preset(fps: Float, bitrate: Int, mime: String? = "video/avc", output: Int = 720) =
            quality.decide(1280, 720, fps, bitrate, mime, output * 16 / 9, output, 1f, false).preset
        assertEquals(VideoPreset.PowerSave, preset(24f, 850_000))
        assertEquals(VideoPreset.Balanced, preset(24f, 850_000, "video/hevc"))
        assertEquals(VideoPreset.Balanced, preset(24f, 0))
        assertEquals(VideoPreset.Balanced, preset(0f, 1))
        assertEquals(VideoPreset.PowerSave, preset(60f, 36_000_000))
        assertEquals(VideoPreset.PowerSave, preset(30f, 12_000_000, output = 2160))
    }

    @Test fun dropsAndRecoveryNeedConsecutiveHealthyPlaybackWindows() {
        val quality = AdaptiveVideoQuality()
        fun decide(protect: Boolean = false) =
            quality.decide(1280, 720, 24f, 6_000_000, "video/avc", 1280, 720, 1f, protect)
        quality.observe(90, 10, false)
        assertEquals(VideoPreset.Balanced, decide().preset)
        quality.interrupt()
        quality.observe(90, 10, false)
        assertTrue(decide().allowInterpolation)
        quality.observe(90, 10, false)
        assertEquals(VideoPreset.PowerSave, decide().preset)
        assertFalse(decide().allowInterpolation)
        repeat(2) { quality.observe(100, 0, false) }
        quality.observe(5, 0, false)
        repeat(2) { quality.observe(100, 0, false) }
        assertFalse(decide().allowInterpolation)
        quality.observe(100, 0, false)
        assertTrue(decide().allowInterpolation)
        assertFalse(decide(protect = true).allowInterpolation)
        quality.observe(100, 0, true)
        assertFalse(decide().allowInterpolation)
        quality.reset()
        assertEquals(VideoPreset.Balanced, decide().preset)
    }
}
