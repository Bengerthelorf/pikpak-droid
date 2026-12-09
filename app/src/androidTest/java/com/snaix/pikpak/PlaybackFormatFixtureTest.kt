package com.snaix.pikpak

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(UnstableApi::class)
class PlaybackFormatFixtureTest {
    @get:Rule val qualityPreferences = IsolatedQualitySettings()

    @Test fun playLocalFormatOnBackgroundDisplay() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val displayId = args.getString("displayId")?.toIntOrNull()?.takeIf { it > 0 }
        val name = args.getString("pictureFormat")
        assumeNotNull(displayId, name)
        val fileName = checkNotNull(name)
        check(fileName in setOf("hdr10.mp4", "high-rate.mp4", "legacy-mp4.mp4", "legacy-wmv.wmv"))
        val context = instrument.targetContext
        val file = File(context.cacheDir, "droid-updates/qa-picture18/$fileName")
        check(file.isFile)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.droid-updates", file)
        val intent = PlaybackActivity.localIntent(context, uri, "QA format fixture")
            .putExtra("playbackAccountScope", "")
        launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
            val deadline = SystemClock.elapsedRealtime() + 8_000
            do {
                val complete = screen.onActivity { activity ->
                    val player = activity.miniPlayer
                    player.videoDecoderCounters?.ensureUpdated()
                    player.playerError != null ||
                        (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) >= 6
                }
                if (complete) break
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            screen.onActivity { activity ->
                val display = checkNotNull(activity.display)
                check(display.displayId == displayId)
                val player = activity.miniPlayer
                val format = player.videoFormat
                val error = player.playerError
                val counters = player.videoDecoderCounters
                counters?.ensureUpdated()
                val rendered = counters?.renderedOutputBufferCount ?: 0
                val color = format?.colorInfo
                @Suppress("DEPRECATION")
                val hdrTypes = display.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
                Log.i("PictureFormat", JSONObject()
                    .put("file", fileName).put("displayHz", display.refreshRate.toDouble())
                    .put("displayHdrTypes", hdrTypes.joinToString(","))
                    .put("track", format?.sampleMimeType).put("transfer", color?.colorTransfer)
                    .put("sourceFps", format?.frameRate?.toDouble()).put("averageBitsPerSecond", format?.averageBitrate)
                    .put("decodedFrames", rendered).put("droppedFrames", counters?.droppedBufferCount)
                    .put("errorCode", error?.errorCodeName).put("errorClass", error?.cause?.javaClass?.simpleName)
                    .put("enhancementAllowed", Anime4kUpscale.supports(format))
                    .put("enhancementRendered", activity.renderedEnhancement() != null).toString())
                if (fileName == "legacy-wmv.wmv") {
                    check(error?.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
                    check(format == null && rendered == 0)
                } else {
                    check(error == null && rendered >= 6)
                    checkNotNull(format)
                    when (fileName) {
                        "hdr10.mp4" -> {
                            check(color?.colorTransfer == C.COLOR_TRANSFER_ST2084)
                            check(!Anime4kUpscale.supports(format) && activity.renderedEnhancement() == null)
                        }
                        "high-rate.mp4" -> check(format.width == 1920 && format.height == 1080 && format.frameRate >= 59f)
                        "legacy-mp4.mp4" -> check(format.sampleMimeType == "video/mp4v-es")
                    }
                }
            }
        }
    }
}
