package com.snaix.pikpak.library

import android.content.Context
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.player.elapsedPlaybackTime
import com.snaix.pikpak.workspace.WorkspaceLocation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal fun playbackFileVersion(info: JSONObject): String =
    listOf("hash", "modified_time", "size").joinToString("|") { info.stringOrNull(it).orEmpty() }

internal data class OriginalMediaKey(val owner: String, val fileId: String, val version: String) {
    companion object {
        fun of(owner: String, fileId: String, version: String): OriginalMediaKey? {
            // A sizes-only match is insufficient for a file that may have been replaced.
            val parts = version.split('|', limit = 3)
            return OriginalMediaKey(owner, fileId, version).takeIf {
                owner.isNotBlank() && fileId.isNotBlank() && parts.size == 3 && parts.take(2).any(String::isNotBlank)
            }
        }
    }
}

internal enum class OriginalColor(val label: String) { DolbyVision("Dolby Vision"), Pq("HDR · PQ"), Hlg("HDR · HLG") }

@OptIn(UnstableApi::class)
internal data class OriginalTracks(
    val duration: Long?, val color: OriginalColor?, val atmos: Boolean, val channels: Int?,
    val audioDescription: Boolean, val subtitles: Boolean, val cc: Boolean, val sdh: Boolean,
) {
    companion object {
        fun read(tracks: Tracks, duration: Long, includeText: Boolean): OriginalTracks? {
            val videos = tracks.formats(C.TRACK_TYPE_VIDEO, selected = true)
            if (videos.isEmpty()) return null
            val audio = tracks.formats(C.TRACK_TYPE_AUDIO, selected = true)
            val text = if (includeText) tracks.formats(C.TRACK_TYPE_TEXT) else emptyList()
            return OriginalTracks(duration.takeIf { it > 0L }, videos.mapNotNull(::color).distinct().singleOrNull(),
                audio.isNotEmpty() && audio.all { it.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC },
                audio.mapNotNull { it.channelCount.takeIf { count -> count in 1..32 } }.distinct().singleOrNull(),
                tracks.formats(C.TRACK_TYPE_AUDIO).any { it.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO != 0 },
                text.any { !isCaption(it) && !isSdh(it) }, text.any(::isCaption), text.any(::isSdh))
        }

        private fun Tracks.formats(type: Int, selected: Boolean = false) = groups.filter { it.type == type }.flatMap { group ->
            (0 until group.length).filter { !selected || group.isTrackSelected(it) }.map(group::getTrackFormat)
        }

        private fun color(format: Format) = when {
            format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION -> OriginalColor.DolbyVision
            format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> OriginalColor.Pq
            format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> OriginalColor.Hlg
            else -> null
        }

        private fun isCaption(format: Format) = format.roleFlags and C.ROLE_FLAG_CAPTION != 0 && !isSdh(format) ||
            format.sampleMimeType in setOf(MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_MP4CEA608, MimeTypes.APPLICATION_CEA708)

        private fun isSdh(format: Format) = format.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND != 0
    }
}

internal object LibraryOriginalFormats {
    private val cache = LruCache<OriginalMediaKey, OriginalTracks>(64)
    private val revision = MutableStateFlow(0)
    val changes = revision.asStateFlow()

    operator fun get(key: OriginalMediaKey?) = key?.let(cache::get)

    fun remember(key: OriginalMediaKey, latest: OriginalTracks, includesText: Boolean) {
        val prior = cache[key]
        val value = latest.copy(duration = latest.duration ?: prior?.duration,
            subtitles = latest.subtitles || !includesText && prior?.subtitles == true,
            cc = latest.cc || !includesText && prior?.cc == true, sdh = latest.sdh || !includesText && prior?.sdh == true)
        if (prior != value) {
            cache.put(key, value)
            revision.value++
        }
    }
}

internal data class LibraryFileFormat(val fileId: String, val info: ScreenFileDetails?, val key: OriginalMediaKey?) {
    fun labels(context: Context): List<String> = buildList {
        info?.let { original ->
            original.resolution()?.let(::add)
            when (original.codec?.trim()?.lowercase()) {
                "h264", "avc", "avc1" -> add("H.264")
                "h265", "hevc", "hvc1", "hev1" -> add("HEVC")
                "av1", "av01" -> add("AV1")
                "vp8" -> add("VP8")
                "vp9", "vp09" -> add("VP9")
                "mpeg2video", "mpeg2" -> add("MPEG-2")
                "mpeg4" -> add("MPEG-4")
            }
        }
        val tracks = LibraryOriginalFormats[key]
        tracks?.color?.label?.let(::add)
        if (tracks?.atmos == true) add("Dolby Atmos")
        else when (info?.audioCodec?.trim()?.lowercase()) {
            "aac" -> add("AAC")
            "ac3", "ac-3" -> add("Dolby Digital")
            "eac3", "e-ac-3", "ec3" -> add("Dolby Digital Plus")
            "dts" -> add("DTS")
            "flac" -> add("FLAC")
            "opus" -> add("Opus")
            "mp3" -> add("MP3")
        }
        tracks?.channels?.let { add(context.getString(R.string.library_format_channels, it)) }
        if (tracks?.audioDescription == true) add(context.getString(R.string.library_format_ad))
        if (tracks?.subtitles == true) add(context.getString(R.string.ui_subtitles))
        if (tracks?.cc == true) add("CC")
        if (tracks?.sdh == true) add("SDH")
        tracks?.duration?.let { add(context.getString(R.string.library_format_duration, elapsedPlaybackTime(it))) }
    }

    private fun ScreenFileDetails.resolution(): String? {
        val height = height ?: return null
        val width = width ?: return null
        return when {
            width >= 7680 && height >= 4320 -> "8K"
            width >= 3840 && height >= 2160 -> "4K"
            width == 1920 && height == 1080 -> "1080p"
            width == 1280 && height == 720 -> "720p"
            else -> "$width × $height"
        }
    }
}

internal data class LibraryFormatTarget(val access: PlaybackAccess, val route: WorkspaceLocation,
                                        val fileId: String, val modified: String, val size: ULong?)

internal data class LibraryFormatResult(val target: LibraryFormatTarget, val file: LibraryFileFormat)
