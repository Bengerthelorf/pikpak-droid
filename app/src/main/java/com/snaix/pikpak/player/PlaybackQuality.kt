package com.snaix.pikpak.player

import android.content.Context
import com.snaix.pikpak.R

/** Cloud stream preference. VideoTarget controls local processing after this choice. */
internal enum class PlaybackQuality(val height: Int?) {
    Original(null), P2160(2160), P1440(1440), P1080(1080), P720(720), P480(480), P360(360);

    val value = height?.let { "${it}p" } ?: "original"

    fun label(context: Context) = when (this) {
        Original -> context.getString(R.string.ui_original_quality)
        P2160 -> "4K (2160p)"
        else -> value
    }

    companion object {
        fun read(value: String?) = entries.find { it.value == value } ?: Original
    }
}

internal val sourceResolutionPattern = Regex("""\d+p\b|\b[248]k\b|\d+\s*[×x]\s*\d+""", RegexOption.IGNORE_CASE)

internal val PlaybackSource.original: Boolean
    get() = isOriginal ?: sourceLabel.substringBefore('·').trim().equals("Original", ignoreCase = true)

// A cropped movie can be served as 1920×804 under a 1080p option. Match the
// named tier shown to the viewer before falling back to actual dimensions.
private val PlaybackSource.qualityHeight: Int?
    get() {
        val name = sourceResolutionPattern.find(sourceLabel)?.value?.lowercase()
        return when {
            name == "4k" -> 2160
            name == "2k" -> 1440
            name == "8k" -> 4320
            name != null && name.endsWith('p') -> name.dropLast(1).toIntOrNull()?.takeIf { it > 0 }
            height != null -> minOf(width ?: height, height)
            name != null -> name.split('x', '×').mapNotNull { it.trim().toIntOrNull() }.minOrNull()
            else -> null
        }
    }

internal fun PlaybackSource.qualityChoice(): PlaybackQuality? {
    if (original) return PlaybackQuality.Original
    val edge = qualityHeight ?: return null
    return PlaybackQuality.entries.find { it.height == edge }
}

/** Same fallback order as the desktop player. Input contains playable sources only. */
internal fun List<PlaybackSource>.preferredSource(preference: PlaybackQuality): PlaybackSource {
    val original = firstOrNull { it.original }
    val target = preference.height
    if (target == null && original != null) return original
    val transcodes = mapNotNull { source ->
        if (source.original) null else source.qualityHeight?.let { source to it }
    }
    return transcodes.filter { target == null || it.second <= target }.maxByOrNull { it.second }?.first
        ?: transcodes.minByOrNull { it.second }?.first ?: original ?: first()
}
