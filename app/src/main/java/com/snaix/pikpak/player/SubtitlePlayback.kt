package com.snaix.pikpak.player

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.view.accessibility.CaptioningManager
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.ui.positiveIntegerDialog
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Locale
import org.json.JSONObject

internal enum class SubtitleLanguage(val title: Int, val tag: String?, val aliases: Set<String>) {
    Device(R.string.subtitle_language_device, null, emptySet()),
    Simplified(R.string.subtitle_language_zh_hans, "zh-Hans", setOf("zh-hans", "zh-cn", "chs", "sc", "gb", "gbk", "简体", "簡體")),
    Traditional(R.string.subtitle_language_zh_hant, "zh-Hant", setOf("zh-hant", "zh-tw", "zh-hk", "cht", "tc", "big5", "繁体", "繁體")),
    English(R.string.subtitle_language_en, "en", setOf("en", "eng", "english")),
    Japanese(R.string.subtitle_language_ja, "ja", setOf("ja", "jpn", "jp", "japanese")),
    Korean(R.string.subtitle_language_ko, "ko", setOf("ko", "kor", "kr", "korean"));

    fun resolved(context: Context): SubtitleLanguage {
        if (this != Device) return this
        val locale = context.resources.configuration.locales[0]
        if (locale.language == "zh") {
            return if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) Traditional else Simplified
        }
        return entries.firstOrNull { it.tag == locale.language } ?: this
    }

    fun tags(context: Context): List<String> {
        val language = resolved(context)
        val primary = language.tag ?: context.resources.configuration.locales[0].language.takeIf { it.isNotBlank() }
        return listOfNotNull(primary, "zh".takeIf { primary?.startsWith("zh-") == true })
    }
}

internal enum class SubtitleEncoding(val title: Int, val charset: String?) {
    Auto(R.string.subtitle_encoding_auto, null),
    Utf8(R.string.subtitle_encoding_utf8, "UTF-8"),
    Utf16(R.string.subtitle_encoding_utf16, "UTF-16"),
    Gb18030(R.string.subtitle_encoding_gb18030, "GB18030"),
    Big5(R.string.subtitle_encoding_big5, "Big5"),
    Sjis(R.string.subtitle_encoding_sjis, "Shift_JIS"),
    Windows1252(R.string.subtitle_encoding_windows, "windows-1252"),
}

@OptIn(UnstableApi::class)
internal enum class SubtitlePlacement(val title: Int, val bottomPadding: Float) {
    Bottom(R.string.subtitle_placement_bottom, SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION),
    Raised(R.string.subtitle_placement_raised, .22f),
    Top(R.string.subtitle_placement_top, .73f),
}

internal enum class SubtitleStyle(val title: Int) {
    Original(R.string.subtitle_style_original), Outline(R.string.subtitle_style_outline), Box(R.string.subtitle_style_box),
}

internal enum class SubtitleChoice { Automatic, Off, Embedded, Cloud, Local }

internal data class SubtitleOptions(
    val language: SubtitleLanguage = SubtitleLanguage.Device,
    val encoding: SubtitleEncoding = SubtitleEncoding.Auto,
    val delayMs: Int = 0,
    val size: Int = 100,
    val placement: SubtitlePlacement = SubtitlePlacement.Bottom,
    val style: SubtitleStyle = SubtitleStyle.Original,
    val choice: SubtitleChoice = SubtitleChoice.Automatic,
    val item: String? = null,
    val label: String? = null,
    val secondUri: String? = null,
    val secondName: String? = null,
    val secondDelayMs: Int = 0,
) {
    fun selecting(next: SubtitleChoice, item: String? = null, label: String? = null) = copy(choice = next, item = item, label = label)

    fun toJson() = JSONObject().put("language", language.name).put("encoding", encoding.name)
        .put("delay", delayMs).put("size", size).put("placement", placement.name).put("style", style.name)
        .put("choice", choice.name).put("item", item).put("label", label)
        .put("secondUri", secondUri).put("secondName", secondName).put("secondDelay", secondDelayMs)

    companion object {
        fun from(json: JSONObject): SubtitleOptions {
            fun <T : Enum<T>> read(key: String, allowed: List<T>) =
                allowed.firstOrNull { it.name == json.optString(key) } ?: allowed.first()
            return SubtitleOptions(read("language", SubtitleLanguage.entries), read("encoding", SubtitleEncoding.entries),
                json.optInt("delay").coerceIn(-10_000, 10_000), json.optInt("size", 100).coerceIn(50, 200),
                read("placement", SubtitlePlacement.entries), read("style", SubtitleStyle.entries),
                read("choice", SubtitleChoice.entries), json.stringOrNull("item"), json.stringOrNull("label"),
                json.stringOrNull("secondUri"), json.stringOrNull("secondName"),
                json.optInt("secondDelay").coerceIn(-10_000, 10_000))
        }
    }
}

internal class SubtitleMemory(private val context: Context) {
    private fun name(owner: String) = "playback-subtitles-${digestKey(owner)}"
    private fun prefs(owner: String) = context.getSharedPreferences(name(owner), Context.MODE_PRIVATE)
    fun defaults(): SubtitleOptions = readOrNull("device-defaults", "style") ?: SubtitleOptions()
    fun saveDefaults(options: SubtitleOptions) = write("device-defaults", "style", options)
    fun read(owner: String, media: String): SubtitleOptions = readOrNull(owner, media) ?: defaults()
    fun readOrNull(owner: String, media: String): SubtitleOptions? = prefs(owner).getString(digestKey(media), null)
        ?.let { runCatching { SubtitleOptions.from(JSONObject(it)) }.getOrNull() }

    fun write(owner: String, media: String, options: SubtitleOptions) {
        prefs(owner).edit().putString(digestKey(media), options.toJson().toString()).apply()
    }

    fun forget(owner: String) = context.deleteSharedPreferences(name(owner))
}

private val captionToken = Regex("[. _-]+")
private val combinedCaptionLanguage = Regex("(?<=^|[._ ])(?:zh-(?:hans|hant|cn|tw|hk))(?=$|[._ ])")

/** Never guess when two candidates match equally, even when both use the same file name. */
internal fun preferredSubtitleIndex(mediaName: String, names: List<String>, language: SubtitleLanguage): Int? {
    if (language == SubtitleLanguage.Device) return null
    val stem = mediaName.substringBeforeLast('.')
    return names.indices.filter { index ->
        val name = names[index]
        if (!name.startsWith("$stem.", ignoreCase = true)) return@filter false
        val suffix = name.substring(stem.length + 1).substringBeforeLast('.').lowercase(Locale.ROOT)
        val compound = combinedCaptionLanguage.findAll(suffix).map { it.value }.toSet()
        if (compound.isNotEmpty()) compound.any(language.aliases::contains)
        else suffix in language.aliases || captionToken.split(suffix).any(language.aliases::contains)
    }.singleOrNull()
}

internal fun subtitleCandidateLabels(context: Context, names: List<String>): Array<String> {
    val counts = names.groupingBy { it }.eachCount()
    val seen = mutableMapOf<String, Int>()
    return names.map { name ->
        if (counts.getValue(name) == 1) name else {
            val ordinal = (seen[name] ?: 0) + 1
            seen[name] = ordinal
            context.getString(R.string.subtitle_duplicate_candidate, name, ordinal)
        }
    }.toTypedArray()
}

@OptIn(UnstableApi::class)
internal data class EmbeddedSubtitle(val group: Tracks.Group, val index: Int) {
    val format: Format get() = group.getTrackFormat(index)
    val signature: String get() = format.let {
        digestKey(it.language.orEmpty(), it.label.orEmpty(), it.sampleMimeType.orEmpty(),
            it.roleFlags.toString(), it.accessibilityChannel.toString())
    }
}

@OptIn(UnstableApi::class)
internal fun applySubtitleStyle(player: PlayerView, options: SubtitleOptions) {
    val view = player.subtitleView ?: return
    val original = options.style == SubtitleStyle.Original
    view.setUserDefaultStyle()
    view.setUserDefaultTextSize()
    if (options.size != 100) {
        val caption = view.context.getSystemService(CaptioningManager::class.java)
        val systemScale = caption?.fontScale?.takeIf { caption.isEnabled } ?: 1f
        view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * systemScale * options.size / 100f)
    }
    view.setApplyEmbeddedStyles(original)
    view.setApplyEmbeddedFontSizes(original && options.size == 100)
    view.setBottomPaddingFraction(options.placement.bottomPadding)
    when (options.style) {
        SubtitleStyle.Original -> Unit
        SubtitleStyle.Outline -> view.setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
        SubtitleStyle.Box -> view.setStyle(CaptionStyleCompat(Color.WHITE, 0xCC000000.toInt(), Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, null))
    }
}

/** Shift the text stream's timestamps only. Audio, video and the user's playback position keep their original clocks. */
@OptIn(UnstableApi::class)
internal class SubtitleRenderers(context: Context, private val delay: () -> Int) : DefaultRenderersFactory(context) {
    override fun buildTextRenderers(context: Context, output: TextOutput, outputLooper: Looper,
        extensionRendererMode: Int, out: ArrayList<Renderer>) {
        out.add(object : ForwardingRenderer(TextRenderer(output, outputLooper)) {
            override fun enable(
                configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream,
                positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long,
                offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId,
            ) = super.enable(configuration, formats, stream, positionUs, joining, mayRenderStartOfStream,
                startPositionUs, offsetUs + delay() * 1_000L, mediaPeriodId)

            override fun replaceStream(
                formats: Array<out Format>, stream: SampleStream, startPositionUs: Long, offsetUs: Long,
                mediaPeriodId: MediaSource.MediaPeriodId,
            ) = super.replaceStream(formats, stream, startPositionUs, offsetUs + delay() * 1_000L, mediaPeriodId)
        })
    }
}

internal fun decodeSubtitle(bytes: ByteArray, encoding: SubtitleEncoding, language: SubtitleLanguage): ByteArray {
    if (encoding == SubtitleEncoding.Auto) {
        if (bytes.size >= 2 && ((bytes[0].toInt() and 0xFF == 0xFF && bytes[1].toInt() and 0xFF == 0xFE) ||
                (bytes[0].toInt() and 0xFF == 0xFE && bytes[1].toInt() and 0xFF == 0xFF))) {
            return bytes.toString(Charsets.UTF_16).toByteArray()
        }
        try {
            return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").toByteArray()
        } catch (_: CharacterCodingException) { }
    }
    val charset = encoding.charset ?: when (language) {
        SubtitleLanguage.Traditional -> "Big5"
        SubtitleLanguage.Simplified -> "GB18030"
        SubtitleLanguage.Japanese -> "Shift_JIS"
        SubtitleLanguage.Korean -> "EUC-KR"
        else -> "windows-1252"
    }
    return bytes.toString(Charset.forName(charset)).removePrefix("\uFEFF").toByteArray()
}

@OptIn(UnstableApi::class)
internal fun transcodedSubtitleFactory(
    source: DataSource.Factory, caption: Uri, encoding: SubtitleEncoding, language: SubtitleLanguage,
): DataSource.Factory = DataSource.Factory {
    object : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var opened: DataSource? = null

        override fun addTransferListener(listener: TransferListener) { listeners.add(listener) }
        override fun getUri() = opened?.uri
        override fun getResponseHeaders() = opened?.responseHeaders.orEmpty()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(opened).read(buffer, offset, length)

        override fun open(dataSpec: DataSpec): Long {
            val upstream = source.createDataSource().also { target -> listeners.forEach(target::addTransferListener) }
            val target = if (dataSpec.uri != caption) upstream else {
                val output = ByteArrayOutputStream()
                try {
                    val length = upstream.open(DataSpec.Builder().setUri(caption).build())
                    if (length > MAX_SUBTITLE_BYTES) throw IOException("Subtitle exceeds the supported size")
                    val block = ByteArray(16_384)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                        val count = upstream.read(block, 0, block.size)
                        if (count < 0) break
                        if (output.size() + count > MAX_SUBTITLE_BYTES) throw IOException("Subtitle exceeds the supported size")
                        output.write(block, 0, count)
                    }
                } finally { upstream.close() }
                ByteArrayDataSource(decodeSubtitle(output.toByteArray(), encoding, language))
            }
            opened = target
            return target.open(dataSpec)
        }

        override fun close() {
            try { opened?.close() }
            finally { opened = null }
        }
    }
}

private const val MAX_SUBTITLE_BYTES = 4 * 1024 * 1024

internal fun showSubtitleOptions(
    context: Context, options: SubtitleOptions, current: () -> Boolean, save: (SubtitleOptions) -> Unit,
) {
    fun update(next: SubtitleOptions) { if (current()) save(next) }
    fun <T> pick(title: Int, values: List<T>, selected: T, label: (T) -> CharSequence, changed: (T) -> Unit) {
        AlertDialog.Builder(context).setTitle(title)
            .setSingleChoiceItems(values.map(label).toTypedArray(), values.indexOf(selected)) { dialog, index ->
                dialog.dismiss()
                if (current()) changed(values[index])
            }.setNegativeButton(R.string.ui_cancel, null).show()
    }
    val percentage = { value: Int -> context.getString(R.string.subtitle_size_percent, value) }
    val items = listOf(
        context.getString(R.string.subtitle_pref_value, context.getString(R.string.subtitle_language),
            context.getString(options.language.title)),
        context.getString(R.string.subtitle_pref_value, context.getString(R.string.subtitle_encoding),
            context.getString(options.encoding.title)),
        context.getString(R.string.subtitle_delay_value, options.delayMs),
        context.getString(R.string.subtitle_pref_value, context.getString(R.string.subtitle_size), percentage(options.size)),
        context.getString(R.string.subtitle_pref_value, context.getString(R.string.subtitle_placement),
            context.getString(options.placement.title)),
        context.getString(R.string.subtitle_pref_value, context.getString(R.string.subtitle_style),
            context.getString(options.style.title)),
    )
    AlertDialog.Builder(context).setTitle(R.string.subtitle_settings)
        .setItems(items.toTypedArray()) { _, index ->
            if (!current()) return@setItems
            when (index) {
                0 -> pick(R.string.subtitle_language, SubtitleLanguage.entries, options.language,
                    { context.getString(it.title) }) { update(options.copy(language = it, choice = SubtitleChoice.Automatic, item = null, label = null)) }
                1 -> pick(R.string.subtitle_encoding, SubtitleEncoding.entries, options.encoding,
                    { context.getString(it.title) }) { update(options.copy(encoding = it)) }
                2 -> AlertDialog.Builder(context).setTitle(R.string.subtitle_delay)
                    .setMessage(R.string.subtitle_delay_help)
                    .positiveIntegerDialog(R.string.subtitle_delay, R.string.subtitle_delay_invalid, R.string.ui_done,
                        initial = options.delayMs, validRange = -10_000..10_000) { update(options.copy(delayMs = it)) }
                    .show()
                3 -> pick(R.string.subtitle_size, listOf(75, 100, 125, 150, 175, 200), options.size,
                    percentage) { update(options.copy(size = it)) }
                4 -> pick(R.string.subtitle_placement, SubtitlePlacement.entries, options.placement,
                    { context.getString(it.title) }) { update(options.copy(placement = it)) }
                5 -> pick(R.string.subtitle_style, SubtitleStyle.entries, options.style,
                    { context.getString(it.title) }) { update(options.copy(style = it)) }
            }
        }
        .setNegativeButton(R.string.ui_close, null).show()
}
