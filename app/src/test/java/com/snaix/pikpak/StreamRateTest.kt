package com.snaix.pikpak

import com.snaix.pikpak.player.StreamRate
import com.snaix.pikpak.player.streamRateLabel
import org.junit.Assert.*
import org.junit.Test

class StreamRateTest {
    @Test fun concurrentReadsExpireAndAnotherSourceStartsAtZero() {
        val meter = StreamRate(1_000)
        meter.received(1_005, 512 * 1024)
        meter.received(1_300, 512 * 1024)
        assertEquals("1.0 MB/s", streamRateLabel(meter.bytesPerSecond(2_000)))
        assertEquals("512.0 KB/s", streamRateLabel(meter.bytesPerSecond(2_250)))
        assertEquals("0 KB/s", streamRateLabel(meter.bytesPerSecond(2_500)))
        meter.received(2_810, 65536)
        assertEquals(0L, StreamRate(2_810).bytesPerSecond(2_810))
        assertEquals("64.0 KB/s", streamRateLabel(meter.bytesPerSecond(3_000)))
    }

    @Test fun initialSampleHasBoundedRateAndReadsCanBeSmall() {
        val meter = StreamRate(120)
        meter.received(120, 100)
        assertEquals("400 B/s", streamRateLabel(meter.bytesPerSecond(120)))
        assertEquals("384.4 KB/s", streamRateLabel(393626))
    }
}
