package com.snaix.pikpak.player

import java.util.Locale

/** Each prepared media source owns one meter, including all its concurrent segment readers.
 * Keep a short sliding window so reopening controls shows the current rate without an idle timer. */
internal class StreamRate(private val startMs: Long) {
    private val bytes = LongArray(5)
    private val stamps = LongArray(bytes.size) { -1 }

    @Synchronized fun received(nowMs: Long, count: Int) {
        if (count <= 0 || nowMs < startMs) return
        val bucket = nowMs / STEP
        val i = (bucket % bytes.size).toInt()
        if (stamps[i] > bucket) return
        if (stamps[i] != bucket) {
            stamps[i] = bucket
            bytes[i] = 0
        }
        bytes[i] += count.toLong()
    }

    @Synchronized fun bytesPerSecond(nowMs: Long): Long {
        val bucket = nowMs / STEP
        val first = (bucket - bytes.lastIndex).coerceAtLeast(0)
        var sum = 0L
        for (i in stamps.indices) if (stamps[i] in first..bucket) sum += bytes[i]
        val elapsed = (nowMs - maxOf(startMs, first * STEP)).coerceAtLeast(STEP)
        return sum * 1_000 / elapsed
    }

    private companion object { const val STEP = 250L }
}

internal fun streamRateLabel(rate: Long): String = when {
    rate <= 0 -> "0 KB/s"
    rate < 1024 -> "$rate B/s"
    rate < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB/s", rate / 1024.0)
    else -> String.format(Locale.ROOT, "%.1f MB/s", rate / 1048576.0)
}
