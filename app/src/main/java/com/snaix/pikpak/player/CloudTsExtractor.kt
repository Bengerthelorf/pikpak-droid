@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.snaix.pikpak.player

import android.net.Uri
import androidx.media3.extractor.*
import androidx.media3.extractor.BinarySearchSeeker.TimestampSearchResult
import androidx.media3.extractor.ts.TsExtractor

/** For progressive cloud transcodes only. Keep normal detection, codecs and subtitle parsing. */
internal class CloudVideoExtractors(
    private val durationHintMs: Long?,
    private val defaults: DefaultExtractorsFactory = DefaultExtractorsFactory(),
) : ExtractorsFactory by defaults {
    override fun createExtractors() = wrap(defaults.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>) =
        wrap(defaults.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>) = extractors.apply {
        for (i in indices) {
            val extractor = this[i]
            if (extractor is TsExtractor) this[i] = CloudTsExtractor(extractor, durationHintMs)
        }
    }
}

// Some VOD streams carry a program clock only on widely spaced key frames.
// The normal TS tail probe can miss every PCR, causing Media3 to discard the
// resume position. Inspect video PTS in the same windows without consuming data.
private class CloudTsExtractor(delegate: TsExtractor, private val hintMs: Long?) : ForwardingExtractor(delegate) {
    private val scratch by lazy(LazyThreadSafetyMode.NONE) { ByteArray(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES) }
    private var start: VideoStamp? = null
    private var endUs: Long? = null
    private var size = 0L
    private var mapped = false
    private var fallback: CloudTsSeeker? = null

    override fun init(output: ExtractorOutput) {
        super.init(object : ForwardingExtractorOutput(output) {
            override fun seekMap(seekMap: SeekMap) {
                mapped = true
                val first = start
                val duration = endUs
                fallback = if (!seekMap.isSeekable && first != null && duration != null) {
                    CloudTsSeeker(first, duration, size, scratch)
                } else null
                super.seekMap(fallback?.seekMap ?: seekMap)
            }
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        fallback?.takeIf { it.isSeeking }?.let { return it.handlePendingSeek(input, seekPosition) }
        if (!mapped && input.length > 2L * scratch.size && input.length % TS_PACKET == 0L) {
            if (size == 0L && input.position == 0L) {
                size = input.length
                start = input.stamps(scratch).firstOrNull { it.randomAccess }
            } else if (start != null && endUs == null && input.position == size - scratch.size) {
                endUs = start?.durationUs(input.stamps(scratch), hintMs)
            }
        }
        return super.read(input, seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) {
        super.seek(position, timeUs)
        fallback?.seek(timeUs)
    }
}

private fun ExtractorInput.stamps(buffer: ByteArray): List<VideoStamp> {
    val count = minOf(buffer.size.toLong(), length - position).toInt()
    if (count < TS_PACKET) return emptyList()
    val aligned = ((TS_PACKET - position % TS_PACKET) % TS_PACKET).toInt()
    resetPeekPosition()
    try {
        peekFully(buffer, 0, count)
        return videoStamps(buffer, count, aligned)
    } finally {
        resetPeekPosition()
    }
}

// Locate a point before the requested frame so the decoder can see a sync
// sample. Prefer a nearby random-access packet when the probe contains one.
// Allow for 500-frame GOPs at 23.976 fps (about 20.85 seconds).
private const val PREROLL_US = 25_000_000L

private class CloudTsSeeker(
    first: VideoStamp, durationUs: Long, length: Long, buffer: ByteArray,
) : BinarySearchSeeker(
    { (it - PREROLL_US).coerceAtLeast(0L) }, VideoSearch(first, durationUs, buffer), durationUs,
    0L, durationUs + 1, 0L, length, TS_PACKET.toLong(), 5 * TS_PACKET,
) {
    fun seek(timeUs: Long) {
        if (isSeeking) markSeekOperationFinished(false, 0L)
        (timestampSeeker as VideoSearch).targetUs = timeUs
        if (timeUs > 0L) setSeekTargetUs(timeUs)
    }

    private class VideoSearch(
        private val first: VideoStamp, private val durationUs: Long, private val buffer: ByteArray,
    ) : TimestampSeeker {
        var targetUs = 0L

        override fun searchForTimestamp(input: ExtractorInput, targetTimestamp: Long): TimestampSearchResult {
            val position = input.position
            if (position == 0L && targetTimestamp == 0L) return TimestampSearchResult.targetFoundResult(0L)
            val stamps = input.stamps(buffer).filter { it.pid == first.pid && it.since(first) <= durationUs }
            if (stamps.isEmpty()) return TimestampSearchResult.NO_TIMESTAMP_IN_RANGE_RESULT
            val sync = stamps.lastOrNull { it.randomAccess && it.since(first) in targetTimestamp..targetUs }
            if (sync != null) return TimestampSearchResult.targetFoundResult(position + sync.offset)
            val before = stamps.lastOrNull { it.since(first) <= targetTimestamp }
            if (before == null) return TimestampSearchResult.overestimatedResult(stamps.minOf { it.since(first) }, position)
            val end = stamps.maxOf { it.since(first) }
            if (end < targetTimestamp) return TimestampSearchResult.underestimatedResult(end, position + stamps.last().offset + TS_PACKET)
            return TimestampSearchResult.targetFoundResult(position + before.offset)
        }
    }
}
