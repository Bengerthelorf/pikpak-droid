package com.snaix.pikpak

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.media3.common.C
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.player.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackRenditionTest {
    private fun option(label: String, width: Int? = null, height: Int? = null, original: Boolean? = false) =
        PlaybackSource(label, Uri.parse("https://media.invalid/$label"), isOriginal = original, width = width, height = height)

    @Test fun explicitTierChoosesTheTranscodeEvenIfOriginalHasTheSameResolution() {
        val original = option("Original · 1080p", 1920, 1080, original = true)
        val fullHd = option("1080P", 1920, 804)
        val hd = option("720p", 1280, 536)
        val sources = listOf(hd, original, fullHd)
        assertSame(original, sources.preferredSource(PlaybackQuality.Original))
        assertSame(fullHd, sources.preferredSource(PlaybackQuality.P1080))
        assertSame(hd, sources.preferredSource(PlaybackQuality.P720))
        assertEquals(PlaybackQuality.P1080, fullHd.qualityChoice())
        assertEquals(PlaybackQuality.Original, original.qualityChoice())
        assertEquals(PlaybackQuality.P720, option("HD", 720, 1280).qualityChoice())
        assertEquals(PlaybackQuality.P2160, option("4K").qualityChoice())
        assertEquals(PlaybackQuality.P480, option("854 × 480").qualityChoice())
        assertEquals(PlaybackQuality.Original, option("Original · 720p", original = null).qualityChoice())
        assertNull(option("Unknown").qualityChoice())
        PlaybackQuality.entries.forEach { assertEquals(it, PlaybackQuality.read(it.value)) }
        assertEquals(PlaybackQuality.Original, PlaybackQuality.read("bad"))
    }

    @Test fun missingQualityTriesLowerThenHigherAndKeepsStableOrder() {
        val low = option("480p")
        val high = option("1080p")
        val other = option("Unknown")
        val source = option("Original", original = true)
        val options = listOf(other, high, source, low, option("480p"))
        assertSame(low, options.preferredSource(PlaybackQuality.P720))
        assertSame(low, options.preferredSource(PlaybackQuality.P360))
        assertSame(high, options.preferredSource(PlaybackQuality.P1440))
        assertSame(high, options.minus(source).preferredSource(PlaybackQuality.Original))
        assertSame(source, listOf(other, source).preferredSource(PlaybackQuality.P720))
        assertSame(other, listOf(other).preferredSource(PlaybackQuality.P720))
    }

    @Test fun durationsMatchByIdAcrossReorderingAndNeverEnableARestrictedStream() {
        val info = JSONObject("""{"medias":[
            {"media_id":"b","media_name":"HD","video":{"duration":9422.21}},
            {"is_origin":true,"media_id":"o","video":{"duration":"9423.126"}},
            {"media_id":"a","media_name":"HD","video":{"duration":9422.7}}
        ]}""")
        val links = JSONObject("""{"play":[
            {"available":true,"label":"HD","media_id":"a","height":720,"url":"https://media.invalid/a"},
            {"available":true,"label":"HD","media_id":"b","height":480,"url":"https://media.invalid/b"},
            {"available":false,"label":"Original","media_id":"o","is_original":true,"url":"https://media.invalid/o"},
            {"available":true,"label":"1080p","url":"http://media.invalid/blocked"}
        ]}""")
        assertEquals(9_423_126L, links.attachPlaybackDurations(info))
        val playable = PlaybackSource.from(links)
        assertEquals(2, playable.size)
        assertEquals(9_422_700L, playable.first().durationMs)
        assertEquals(9_422_210L, playable.last().durationMs)
        assertSame(playable.first(), playable.preferredSource(PlaybackQuality.Original))
        assertSame(playable.last(), playable.matchingQuality("b", false, null))
    }

    @Test fun missingAndMalformedDurationsDoNotManufactureTime() {
        val links = JSONObject("""{"play":[{"label":"720p","available":true,"url":"https://media.invalid/hd"}]}""")
        val broken = JSONObject("""{"medias":[
            {"is_origin":true,"video":{"duration":-1}},{"video":{"duration":"NaN"}},
            {"video":{"duration":0}},{"video":{"duration":"Infinity"}},{"video":{}}
        ]}""")
        assertNull(links.attachPlaybackDurations(broken))
        assertNull(PlaybackSource.from(links).single().durationMs)
        val legacy = JSONObject("""{"medias":[{"media_name":"720p","video":{"duration":12.125}}]}""")
        assertEquals(12_125L, links.attachPlaybackDurations(legacy))
        assertEquals(12_125L, PlaybackSource.from(links).single().durationMs)
    }

    @Test fun timelineSurvivesRepeatedUnknownReportsAndResetsForAnotherEpisode() {
        val device = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        device.runOnMainSync {
            result = runCatching {
                val context = ContextThemeWrapper(device.targetContext, R.style.AppTheme)
                val view = LayoutInflater.from(context).inflate(R.layout.playback_transport, FrameLayout(context), false)
                val timeline = view.findViewById<PlaybackTimeline>(R.id.playback_timeline)
                val fallback = view.findViewById<TextView>(R.id.playback_unknown_duration)
                val clock = view.findViewById<TextView>(androidx.media3.ui.R.id.exo_duration)
                val bar = view.findViewById<PlaybackSeekBar>(androidx.media3.ui.R.id.exo_progress)
                assertEquals(elapsedPlaybackTime(51_000L), elapsedPlaybackTime(50_600L))
                assertEquals(elapsedPlaybackTime(50_000L), elapsedPlaybackTime(50_400L))
                bar.isEnabled = false
                bar.setPosition(60_000L)
                bar.setBufferedPosition(90_000L)
                timeline.showDuration(null, 120_000L)
                for (missing in listOf(0L, C.TIME_UNSET, 0L)) {
                    bar.setDuration(missing)
                    assertEquals(5_000, bar.progress)
                    assertEquals(7_500, bar.secondaryProgress)
                    assertFalse(bar.isEnabled)
                    assertEquals(View.VISIBLE, fallback.visibility)
                    assertNull(fallback.contentDescription)
                    assertEquals(elapsedPlaybackTime(120_000L), fallback.text.toString())
                    assertEquals(View.GONE, clock.visibility)
                }
                bar.setDuration(150_000L)
                timeline.showDuration(150_000L, 150_000L)
                assertEquals(4_000, bar.progress)
                assertEquals(View.VISIBLE, clock.visibility)
                assertEquals(View.GONE, fallback.visibility)
                bar.setDuration(0L)
                timeline.showDuration(null, 150_000L)
                assertEquals(4_000, bar.progress)
                timeline.showDuration(null, null)
                assertEquals(0, bar.progress)
                assertEquals(context.getString(R.string.playback_unknown_duration), fallback.text.toString())
                assertEquals(context.getString(R.string.playback_unknown_duration_description), fallback.contentDescription)
            }
        }
        checkNotNull(result).getOrThrow()
    }
}
