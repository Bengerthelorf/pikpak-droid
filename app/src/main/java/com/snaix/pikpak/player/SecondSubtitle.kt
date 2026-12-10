package com.snaix.pikpak.player

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.Subtitle
import androidx.media3.extractor.text.subrip.SubripParser
import androidx.media3.extractor.text.webvtt.WebvttParser
import androidx.media3.ui.PlayerView
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.ui.showWhen
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

internal fun supportsSecondSubtitle(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("srt", "vtt")

@OptIn(UnstableApi::class)
internal fun readSecondSubtitle(input: InputStream, name: String, options: SubtitleOptions): Subtitle {
    val parser = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "srt" -> SubripParser()
        "vtt" -> WebvttParser()
        else -> error("Unsupported second subtitle")
    }
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= 4 * 1024 * 1024)
        output.write(buffer, 0, count)
    }
    val data = decodeSubtitle(output.toByteArray(), options.encoding, options.language)
    return parser.parseToLegacySubtitle(data, 0, data.size).also { require(it.eventTimeCount > 0) }
}

/** The primary renderer keeps ownership of embedded styles and bitmap captions. */
@OptIn(UnstableApi::class)
internal fun hasPositionedPrimaryCaption(cues: List<Cue>): Boolean = cues.any {
    it.bitmap != null || it.line != Cue.DIMEN_UNSET ||
        it.position != Cue.DIMEN_UNSET && kotlin.math.abs(it.position - .5f) > .04f
}

@OptIn(UnstableApi::class)
internal class SecondSubtitleOverlay(
    private val player: Player,
    private val options: () -> SubtitleOptions,
    private val reserve: (Int, Int) -> Unit,
) {
    private var view: TextView? = null
    private var surface: PlayerView? = null
    var track: Subtitle? = null
        set(value) {
            field = value
            refresh()
        }
    private val tick = Runnable { refresh() }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refresh() }

    fun attach(target: PlayerView?) {
        if (surface === target) return
        val old = view
        old?.removeCallbacks(tick)
        (old?.parent as? FrameLayout)?.removeView(old)
        surface?.removeOnLayoutChangeListener(layout)
        surface = target
        val frame = target?.findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        view = frame?.let {
            val context = it.context
            context.label(size = 15f).apply {
                setTextColor(android.graphics.Color.WHITE)
                setShadowLayer(context.dp(3).toFloat(), 0f, 0f, android.graphics.Color.BLACK)
                gravity = Gravity.CENTER
                setPaddingRelative(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
                val primary = it.indexOfChild(target.subtitleView).takeIf { index -> index >= 0 }
                it.addView(this, primary?.plus(1) ?: it.childCount, FrameLayout.LayoutParams(-1, -2))
            }
        }
        target?.addOnLayoutChangeListener(layout)
        refresh()
    }

    fun refresh() {
        val label = view ?: return
        label.removeCallbacks(tick)
        val caption = track
        if (caption == null || !label.isAttachedToWindow || player.playbackState == Player.STATE_IDLE) {
            label.showWhen(false)
            reserve(0, 0)
            return
        }
        val prefs = options()
        val primary = player.currentCues.cues
        val top = prefs.placement != SubtitlePlacement.Top
        val timed = (player.currentPosition - prefs.secondDelayMs) * 1_000L
        val text = if (timed >= 0 && !hasPositionedPrimaryCaption(primary)) {
            caption.getCues(timed).mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }.joinToString("\n")
        } else ""
        val position = if (top) Gravity.TOP else Gravity.BOTTOM
        val params = label.layoutParams as FrameLayout.LayoutParams
        if (params.gravity != position) {
            params.gravity = position
            label.layoutParams = params
        }
        val size = ((surface?.width ?: label.width).toFloat() / label.resources.displayMetrics.density / 23f).coerceIn(12f, 22f)
        if (kotlin.math.abs(label.textSize / label.resources.displayMetrics.scaledDensity - size) > .5f) label.textSize = size
        if (text != label.text.toString()) label.text = text
        label.showWhen(text.isNotEmpty())
        val fixed = hasPositionedPrimaryCaption(primary)
        val inset = label.context.dp(42)
        val secondary = if (text.isNotEmpty()) maxOf(inset, label.height) else 0
        val primaryReserve = if (primary.isEmpty()) 0 else if (fixed) label.context.dp(60) else inset
        reserve(if (top) maxOf(secondary, primaryReserve.takeIf { fixed } ?: 0) else primaryReserve,
            if (top) primaryReserve else maxOf(secondary, primaryReserve.takeIf { fixed } ?: 0))
        if (player.isPlaying) label.postDelayed(tick, 65L)
    }
}
