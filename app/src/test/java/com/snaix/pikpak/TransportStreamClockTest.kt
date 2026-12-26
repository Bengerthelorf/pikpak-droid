package com.snaix.pikpak

import com.snaix.pikpak.player.TS_PACKET
import com.snaix.pikpak.player.VideoStamp
import com.snaix.pikpak.player.durationUs
import com.snaix.pikpak.player.videoStamps
import org.junit.Assert.*
import org.junit.Test

class TransportStreamClockTest {
    // Headers only. No media bytes, network calls or player are needed here.
    private fun header(pts: Long, access: Boolean = true) = ByteArray(TS_PACKET).apply {
        this[0] = 0x47
        this[1] = 0x41
        this[3] = 0x30
        this[4] = 1
        this[5] = if (access) 0x40 else 0
        this[8] = 1
        this[9] = 0xe0.toByte()
        this[12] = 0x80.toByte()
        this[13] = 0x80.toByte()
        this[14] = 5
        this[15] = (0x21 or ((pts shr 29).toInt() and 14)).toByte()
        this[16] = (pts shr 22).toByte()
        this[17] = ((pts shr 14).toInt() or 1).toByte()
        this[18] = (pts shr 7).toByte()
        this[19] = ((pts shl 1).toInt() or 1).toByte()
    }

    @Test fun sparseVideoTimestampsAndArbitraryRangeAlignment() {
        val bytes = ByteArray(71) + header(133_508) + header(2_010_383, false) + header(4_500)
        val stamps = videoStamps(bytes, bytes.size - 1, 71)
        assertEquals(2, stamps.size)
        assertEquals(256, stamps.first().pid)
        assertEquals(71, stamps.first().offset)
        assertTrue(stamps.first().randomAccess)
        assertFalse(stamps.last().randomAccess)
        assertEquals(20_854_166L, stamps.last().since(stamps.first()))
    }

    @Test fun clockWrapsOnceAt33Bits() {
        val bytes = header((1L shl 33) - 45_000) + header(45_000)
        val stamps = videoStamps(bytes, bytes.size, 0)
        assertEquals(1_000_000L, stamps.last().since(stamps.first()))
    }

    @Test fun durationUsesPresentationOrderAndRejectsAnUnrelatedTrackOrDiscontinuity() {
        val first = VideoStamp(256, 100_000, 0, true)
        val tail = listOf(90_000L, 82_800L, 86_400L).map { first.copy(pts = first.pts + it) }
        assertEquals(1_040_000L, first.durationUs(tail, null))
        assertEquals(1_040_000L, first.durationUs(tail + first.copy(pid = 257, pts = 99_000_000), 1040))
        assertNull(first.durationUs(tail.map { it.copy(pid = 259) }, 1040))
        assertNull(first.durationUs(tail, 900_000L))
        assertNull(first.durationUs(tail.map { it.copy(pts = it.pts - 100_000) }, null))
        assertNull(first.durationUs(listOf(tail.first(), tail.first()), 1040))
    }

    @Test fun invalidHeadersAndNonVideoPacketsAreNotSeekPoints() {
        val invalid = listOf(0 to 0, 1 to 0xc1, 1 to 1, 3 to 0xb0, 4 to 255, 8 to 0, 9 to 0xc0,
            12 to 0, 13 to 0, 14 to 4, 15 to 0, 17 to 0, 19 to 0)
        for ((index, value) in invalid) {
            val bytes = header(1_000).apply { this[index] = value.toByte() }
            assertTrue("byte $index", videoStamps(bytes, bytes.size, 0).isEmpty())
        }
        assertTrue(videoStamps(ByteArray(0), 0, 0).isEmpty())
    }
}
