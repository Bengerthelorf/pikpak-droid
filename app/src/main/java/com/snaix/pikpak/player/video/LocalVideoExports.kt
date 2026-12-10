package com.snaix.pikpak.player.video

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.snaix.pikpak.transfer.TransferSpaceExhausted
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class VideoExportUnsupported : IOException()
internal class VideoExportInterval : IOException()

internal enum class ExportFolder(val directory: String) {
    Pictures(Environment.DIRECTORY_PICTURES), Movies(Environment.DIRECTORY_MOVIES), Camera(Environment.DIRECTORY_DCIM);

    val path get() = "$directory/PikPak-Droid/"
}

internal data class LocalClipPlan(
    val startUs: Long,
    val endUs: Long,
    val payload: Long,
    val sampleCount: Int,
) {
    val budget: Long get() = payload + sampleCount * 48L + 1024 * 1024
}

@RequiresApi(29)
internal class LocalVideoExports(
    private val context: Context,
    private val available: () -> Long? = {
        runCatching {
            @Suppress("DEPRECATION")
            StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
        }.getOrNull()
    },
    private val namePrefix: String = "PikPak",
) {
    private val resolver get() = context.contentResolver

    suspend fun plan(input: Uri, startMs: Long, endMs: Long): LocalClipPlan = withContext(Dispatchers.IO) {
        val scope = this
        plan(input, startMs, endMs) { scope.ensureActive() }
    }

    internal fun freeBytes(): Long? = available()

    suspend fun screenshot(input: Uri, positionMs: Long, folder: ExportFolder, current: () -> Boolean): Uri =
        withContext(Dispatchers.IO) {
            val scope = this
            require(folder != ExportFolder.Movies)
            requireSpace(PHOTO_BUDGET)
            extractor(input) { source ->
                val video = video(source)
                source.selectTrack(video)
                source.seekTo(positionMs * 1_000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                checkReadable(source)
            }
            val bitmap = retrieve(input) { frames ->
                val width = frames.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = frames.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (minOf(width, height) <= 0) throw VideoExportUnsupported()
                val scale = minOf(1.0, 1920.0 / maxOf(width, height))
                frames.getScaledFrameAtTime(positionMs * 1_000, MediaMetadataRetriever.OPTION_CLOSEST,
                    (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
                    ?: throw VideoExportUnsupported()
            }
            try {
                scope.ensureActive()
                publish(folder, photo = true, current) { output ->
                    resolver.openOutputStream(output, "wt")?.use {
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) throw IOException()
                    } ?: throw IOException()
                }
            } finally {
                bitmap.recycle()
            }
        }

    suspend fun clip(
        input: Uri, startMs: Long, endMs: Long, approved: LocalClipPlan,
        folder: ExportFolder, current: () -> Boolean,
    ): Uri = withContext(Dispatchers.IO) {
        require(folder != ExportFolder.Pictures)
        val scope = this
        val verified = plan(input, startMs, endMs) { scope.ensureActive() }
        if (verified != approved) throw VideoExportUnsupported()
        requireSpace(verified.budget)
        publish(folder, photo = false, current) { output ->
            resolver.openFileDescriptor(output, "rwt")?.use { descriptor ->
                extractor(input) { source ->
                    val tracks = clipTracks(source)
                    val muxer = MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    var finished = false
                    try {
                        val rotation = source.getTrackFormat(tracks.first()).integer(MediaFormat.KEY_ROTATION)
                        if (rotation in setOf(90, 180, 270)) muxer.setOrientationHint(rotation)
                        val outputs = tracks.associateWith { muxer.addTrack(source.getTrackFormat(it)) }
                        val time = MediaCodec.BufferInfo()
                        var buffer = ByteBuffer.allocateDirect(256 * 1024)
                        muxer.start()
                        val actual = scan(source, tracks, verified.startUs, verified.endUs, { scope.ensureActive() }) { track, size ->
                            if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size)
                            buffer.clear()
                            if (source.readSampleData(buffer, 0) != size) throw IOException()
                            val flags = if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            time.set(0, size, source.sampleTime - verified.startUs, flags)
                            muxer.writeSampleData(checkNotNull(outputs[track]), buffer, time)
                        }
                        if (actual != verified) throw VideoExportUnsupported()
                        muxer.stop()
                        finished = true
                    } finally {
                        if (finished) muxer.release() else runCatching { muxer.release() }
                    }
                }
            } ?: throw IOException()
        }
    }

    private fun plan(input: Uri, startMs: Long, endMs: Long, checkpoint: () -> Unit): LocalClipPlan {
        if (startMs < 0 || endMs <= startMs || endMs - startMs > 60_000) throw VideoExportInterval()
        val duration = retrieve(input) {
            if (it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) != "video/mp4") throw VideoExportUnsupported()
            it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { ms -> ms in 1..Long.MAX_VALUE / 1_000 } ?: throw VideoExportUnsupported()
        }
        if (endMs > duration) throw VideoExportInterval()
        return extractor(input) { source ->
            val tracks = clipTracks(source)
            val video = tracks.first()
            source.selectTrack(video)
            source.seekTo(startMs * 1_000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val start = source.sampleTime
            if (start < 0 || start > startMs * 1_000) throw VideoExportUnsupported()
            checkReadable(source)
            source.seekTo(endMs * 1_000, MediaExtractor.SEEK_TO_NEXT_SYNC)
            val end = source.sampleTime.takeIf { it >= endMs * 1_000 } ?: duration * 1_000
            source.unselectTrack(video)
            if (end <= start || end - start > 60_000_000) throw VideoExportInterval()
            scan(source, tracks, start, end, checkpoint)
        }
    }

    private fun scan(
        source: MediaExtractor, tracks: List<Int>, start: Long, end: Long, checkpoint: () -> Unit,
        write: (Int, Int) -> Unit = { _, _ -> },
    ): LocalClipPlan {
        var payload = 0L
        var samples = 0
        val included = HashSet<Int>()
        val finished = HashSet<Int>()
        tracks.forEach(source::selectTrack)
        source.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        while (source.sampleTrackIndex >= 0 && finished.size < tracks.size) {
            checkpoint()
            val track = source.sampleTrackIndex
            val position = source.sampleTime
            if (track == tracks.first()) {
                // Preserve decode order for AVC. Only the next video sync sample closes this GOP.
                if (position >= end && source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) finished.add(track)
            } else if (position >= end) finished.add(track)
            if (track !in finished && position in start until end) {
                checkReadable(source)
                val size = source.sampleSize
                if (size !in 1..8L * 1024 * 1024) throw VideoExportUnsupported()
                if (track == tracks.first() && track !in included &&
                    (position != start || source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC == 0)) throw VideoExportUnsupported()
                payload += size
                samples++
                if (payload > 256L * 1024 * 1024 || samples > 100_000) throw VideoExportInterval()
                included.add(track)
                write(track, size.toInt())
            }
            source.advance()
        }
        if (!included.containsAll(tracks)) throw VideoExportUnsupported()
        return LocalClipPlan(start, end, payload, samples)
    }

    private fun video(source: MediaExtractor): Int {
        if (source.drmInitData != null) throw VideoExportUnsupported()
        return (0 until source.trackCount).firstOrNull { source.getTrackFormat(it).mime().startsWith("video/") }
            ?: throw VideoExportUnsupported()
    }

    private fun clipTracks(source: MediaExtractor): List<Int> {
        val video = video(source)
        val audio = (0 until source.trackCount).firstOrNull { source.getTrackFormat(it).mime().startsWith("audio/") }
        if (source.getTrackFormat(video).mime() != MediaFormat.MIMETYPE_VIDEO_AVC ||
            audio?.let { source.getTrackFormat(it).mime() != MediaFormat.MIMETYPE_AUDIO_AAC } == true) throw VideoExportUnsupported()
        return listOfNotNull(video, audio)
    }

    private fun checkReadable(source: MediaExtractor) {
        if (source.sampleTrackIndex < 0 || source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) throw VideoExportUnsupported()
    }

    private fun MediaFormat.mime() = getString(MediaFormat.KEY_MIME).orEmpty()
    private fun MediaFormat.integer(key: String) = if (containsKey(key)) getInteger(key) else 0

    private fun <T> extractor(uri: Uri, read: (MediaExtractor) -> T): T {
        val extractor = MediaExtractor()
        try {
            open(uri) { fd, offset, length ->
                if (length >= 0) extractor.setDataSource(fd, offset, length) else extractor.setDataSource(fd)
            }
            return read(extractor)
        } finally { extractor.release() }
    }

    private fun <T> retrieve(uri: Uri, read: (MediaMetadataRetriever) -> T): T {
        val retriever = MediaMetadataRetriever()
        try {
            open(uri) { fd, offset, length ->
                if (length >= 0) retriever.setDataSource(fd, offset, length) else retriever.setDataSource(fd)
            }
            return read(retriever)
        } finally { retriever.release() }
    }

    private fun open(uri: Uri, read: (java.io.FileDescriptor, Long, Long) -> Unit) {
        if (!accepts(uri)) throw VideoExportUnsupported()
        resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            read(descriptor.fileDescriptor, descriptor.startOffset, descriptor.declaredLength)
        } ?: throw VideoExportUnsupported()
    }

    private fun requireSpace(budget: Long) {
        if (available()?.let { it < budget } == true) throw TransferSpaceExhausted()
    }

    private suspend fun publish(folder: ExportFolder, photo: Boolean, current: () -> Boolean, write: (Uri) -> Unit): Uri {
        val media = if (photo) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val token = UUID.randomUUID().toString()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$namePrefix-${if (photo) "frame" else "clip"}-$token.${if (photo) "jpg" else "mp4"}")
            put(MediaStore.MediaColumns.MIME_TYPE, if (photo) "image/jpeg" else "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder.path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        withContext(Dispatchers.Main.immediate) {
            if (!current()) throw VideoExportUnsupported()
            ensureActive()
        }
        val output = resolver.insert(media, values) ?: throw IOException()
        var visible = false
        try {
            write(output)
            val size = resolver.openFileDescriptor(output, "r")?.use { it.statSize } ?: -1
            if (size <= 0) throw IOException()
            withContext(Dispatchers.Main.immediate) {
                if (!current()) throw VideoExportUnsupported()
                ensureActive()
                val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                if (resolver.update(output, ready, null, null) != 1) throw IOException()
                visible = true
            }
            return output
        } finally {
            if (!visible) runCatching { resolver.delete(output, null, null) }
        }
    }

    companion object {
        private const val PHOTO_BUDGET = 10L * 1024 * 1024
        private val localProviders = setOf("media", "com.android.externalstorage.documents",
            "com.android.providers.media.documents", "com.android.providers.downloads.documents")

        fun accepts(uri: Uri) = Build.VERSION.SDK_INT >= 29 &&
            (uri.scheme == "android.resource" || uri.scheme == "content" && uri.authority in localProviders)
    }
}
