package com.snaix.pikpak.player

import kotlin.math.abs

/** Video presentation timestamps on the MPEG-TS 90 kHz clock. No payload is retained. */
internal data class VideoStamp(val pid: Int, val pts: Long, val offset: Int, val randomAccess: Boolean) {
    fun since(first: VideoStamp): Long = ((pts - first.pts) and 0x1ffffffffL) * 1_000L / 90L
}

// Compare only timestamps from the original video PID. Without a trusted
// duration, distances longer than half a clock cycle are ambiguous after a reset.
internal fun VideoStamp.durationUs(tail: List<VideoStamp>, hintMs: Long?): Long? {
    val times = tail.filter { it.pid == pid }.map { it.since(this) }.distinct().sorted()
    if (times.size < 2) return null
    val last = times.last()
    if (hintMs != null && hintMs > 0) {
        if (abs(last / 1_000 - hintMs) > 5_000L) return null
    } else if (last >= (1L shl 32) * 1_000L / 90L) return null
    // PTS marks the start of the last frame. Only extend it when the last
    // two frame intervals agree to within the precision of the 90 kHz clock.
    if (times.size < 3) return last
    val previous = times[times.lastIndex - 1]
    val interval = last - previous
    return if (interval in 1_000L..250_000L && abs(interval - (previous - times[times.lastIndex - 2])) <= 24L)
        last + interval else last
}

internal const val TS_PACKET = 188

// Parse only complete, unencrypted PES headers on aligned TS packets. Check the
// marker bits so audio, adaptation fields and start codes inside video are ignored.
internal fun videoStamps(data: ByteArray, length: Int, start: Int): List<VideoStamp> {
    if (length !in TS_PACKET..data.size || start !in 0 until TS_PACKET) return emptyList()
    fun u(i: Int) = data[i].toInt() and 255
    val result = mutableListOf<VideoStamp>()
    for (offset in start..length - TS_PACKET step TS_PACKET) {
        if (u(offset) != 0x47 || u(offset + 1) and 0xc0 != 0x40) continue
        val flags = u(offset + 3)
        if (flags and 0xd0 != 0x10) continue
        val adaptation = if (flags and 0x20 != 0) 1 + u(offset + 4) else 0
        val pes = offset + 4 + adaptation
        if (pes + 14 > offset + TS_PACKET || u(pes) != 0 || u(pes + 1) != 0 ||
            u(pes + 2) != 1 || u(pes + 3) !in 0xe0..0xef || u(pes + 6) and 0xf0 != 0x80 ||
            u(pes + 7) and 0x80 == 0 || u(pes + 8) < 5) continue
        val p = pes + 9
        val prefix = if (u(pes + 7) and 0x40 == 0) 0x21 else 0x31
        if (u(p) and 0xf1 != prefix || u(p + 2) and 1 == 0 || u(p + 4) and 1 == 0) continue
        val pts = ((u(p) and 14).toLong() shl 29) or (u(p + 1).toLong() shl 22) or
            ((u(p + 2) and 254).toLong() shl 14) or (u(p + 3).toLong() shl 7) or (u(p + 4).toLong() shr 1)
        val pid = ((u(offset + 1) and 31) shl 8) or u(offset + 2)
        result += VideoStamp(pid, pts, offset, adaptation > 1 && u(offset + 5) and 0x40 != 0)
    }
    return result
}
