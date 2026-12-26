package com.snaix.pikpak.player

import android.net.Uri
import androidx.media3.common.MimeTypes
import com.snaix.pikpak.*
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.settings.appString
import org.json.JSONObject
import kotlin.math.roundToLong

internal data class PlaybackSource(
    val label: String, val uri: Uri, val sourceLabel: String = label, val mediaId: String? = null,
    val isOriginal: Boolean? = null, val width: Int? = null, val height: Int? = null,
    val durationMs: Long? = null,
) {
    fun uniqueLabelIn(options: List<PlaybackSource>) = sourceLabel.takeIf { name -> options.count { it.sourceLabel == name } == 1 }

    companion object {
        fun from(data: JSONObject): List<PlaybackSource> = data.optJSONArray("play").objects().mapNotNull { source ->
            val uri = httpsUri(source.stringOrNull("url"))
            if (!source.optBoolean("available") || uri == null) null
            else {
                val sourceLabel = source.optString("label")
                val label = sourceLabel.replace("Original", appString(R.string.ui_original_quality))
                    .replace("Unknown", appString(R.string.ui_other_quality))
                PlaybackSource(label, uri, sourceLabel, source.stringOrNull("media_id")?.takeIf(String::isNotBlank),
                    source.opt("is_original") as? Boolean, source.optInt("width").takeIf { it > 0 },
                    source.optInt("height").takeIf { it > 0 }, source.optLong("duration_ms").takeIf { it > 0 })
            }
        }.distinctBy(PlaybackSource::uri)
    }
}

// File info and playable links are fetched separately. Carry only the duration
// across the handoff, never another copy of a signed URL or the full response.
internal fun JSONObject.attachPlaybackDurations(info: JSONObject): Long? {
    val media = info.optJSONArray("medias").objects()
    fun JSONObject.durationMs(): Long? {
        val seconds = optJSONObject("video")?.optDouble("duration") ?: return null
        if (!seconds.isFinite() || seconds <= 0 || seconds >= Long.MAX_VALUE / 1_000.0) return null
        return (seconds * 1_000).roundToLong().takeIf { it > 0 }
    }
    val original = media.singleOrNull { it.optBoolean("is_origin") }
    for (link in optJSONArray("play").objects()) {
        val id = link.stringOrNull("media_id")?.takeIf(String::isNotBlank)
        val match = when {
            id != null -> media.singleOrNull { it.stringOrNull("media_id") == id }
            link.optBoolean("is_original") -> original
            else -> media.singleOrNull { !it.optBoolean("is_origin") &&
                it.stringOrNull("media_name") == link.optString("label") }
        }
        match?.durationMs()?.let { link.put("duration_ms", it) }
    }
    return original?.durationMs() ?: media.firstNotNullOfOrNull { it.durationMs() }
}

internal fun List<PlaybackSource>.matchingQuality(
    mediaId: String?, isOriginal: Boolean?, uniqueLabel: String?, uri: Uri? = null,
): PlaybackSource? {
    if (mediaId != null) singleOrNull { it.mediaId == mediaId }?.let { return it }
    val compatible = filter { (mediaId == null || it.mediaId == null) &&
        (isOriginal == null || it.isOriginal == null || it.isOriginal == isOriginal) }
    if (uri != null) compatible.singleOrNull { it.uri == uri }?.let { return it }
    if (isOriginal == true) compatible.singleOrNull { it.isOriginal == true }?.let { return it }
    return uniqueLabel?.let { name -> compatible.singleOrNull { it.sourceLabel == name || it.label == name } }
}

internal fun mediaMime(audio: Boolean, data: JSONObject) = data.stringOrNull("mime")
    ?.takeIf { it.startsWith(if (audio) "audio/" else "video/") }
    ?: if (audio) "audio/*" else "video/*"

internal fun subtitleMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "srt" -> MimeTypes.APPLICATION_SUBRIP
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    "vtt" -> MimeTypes.TEXT_VTT
    "ttml", "dfxp" -> MimeTypes.APPLICATION_TTML
    else -> null
}
