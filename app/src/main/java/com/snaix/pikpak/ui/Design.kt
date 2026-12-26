package com.snaix.pikpak.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.InputType
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.appcompat.R as SeslResources
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.player.subtitleMime
import dev.oneuiproject.oneui.R as OneUiIcons
import dev.oneuiproject.oneui.layout.ToolbarLayout

internal enum class Symbol(@DrawableRes val drawable: Int) {
    Home(OneUiIcons.drawable.ic_oui_home),
    Folder(OneUiIcons.drawable.ic_oui_folder_outline),
    Download(OneUiIcons.drawable.ic_oui_download),
    OfflineLibrary(OneUiIcons.drawable.ic_oui_folder_down),
    Share(OneUiIcons.drawable.ic_oui_share),
    Person(OneUiIcons.drawable.ic_oui_contact_outline),
    Star(OneUiIcons.drawable.ic_oui_star_outline),
    Trash(OneUiIcons.drawable.ic_oui_delete),
    Clock(OneUiIcons.drawable.ic_oui_recent),
    Back(OneUiIcons.drawable.ic_oui_back),
    More(OneUiIcons.drawable.ic_oui_more),
    Plus(OneUiIcons.drawable.ic_oui_add),
    Search(OneUiIcons.drawable.ic_oui_search),
    Refresh(OneUiIcons.drawable.ic_oui_refresh),
    Sort(OneUiIcons.drawable.ic_oui_list_sort),
    ViewOptions(OneUiIcons.drawable.ic_oui_list_view_by),
    ListView(OneUiIcons.drawable.ic_oui_list),
    GridView(OneUiIcons.drawable.ic_oui_list_grid),
    GroupBy(OneUiIcons.drawable.ic_oui_list_extended),
    FileName(OneUiIcons.drawable.ic_oui_text),
    FileKind(OneUiIcons.drawable.ic_oui_list_filter),
    FileSize(OneUiIcons.drawable.ic_oui_analyze_storage),
    DateCreated(OneUiIcons.drawable.ic_oui_calendar),
    DateModified(OneUiIcons.drawable.ic_oui_calendar_period_time),
    CalendarYear(OneUiIcons.drawable.ic_oui_calendar_year),
    Tag(OneUiIcons.drawable.ic_oui_tag),
    SortUp(OneUiIcons.drawable.ic_oui_arrow_up),
    SortDown(OneUiIcons.drawable.ic_oui_arrow_down),
    ChevronEnd(OneUiIcons.drawable.ic_oui_keyboard_arrow_right),
    FolderFilled(OneUiIcons.drawable.ic_oui_folder),
    @SuppressLint("PrivateResource") // Use the SESL selection indicator.
    Check(SeslResources.drawable.sesl_spinner_icon_check),
    Video(OneUiIcons.drawable.ic_oui_video_outline),
    Movie(OneUiIcons.drawable.ic_oui_movie),
    Image(OneUiIcons.drawable.ic_oui_image),
    Audio(OneUiIcons.drawable.ic_oui_audio_outline),
    Text(OneUiIcons.drawable.ic_oui_text),
    Document(OneUiIcons.drawable.ic_oui_document_outline),
    Archive(OneUiIcons.drawable.ic_oui_compressed_outline),
    Subtitles(OneUiIcons.drawable.ic_oui_live_caption),
    External(OneUiIcons.drawable.ic_oui_open),
    Upload(OneUiIcons.drawable.ic_oui_upload),
    Move(OneUiIcons.drawable.ic_oui_move),
    Copy(OneUiIcons.drawable.ic_oui_copy),
    Rename(OneUiIcons.drawable.ic_oui_edit),
    Info(OneUiIcons.drawable.ic_oui_info_outline),
    Link(OneUiIcons.drawable.ic_oui_internet_website),
    Play(OneUiIcons.drawable.ic_oui_control_play),
    Pause(OneUiIcons.drawable.ic_oui_control_pause),
    Sun(OneUiIcons.drawable.ic_oui_brightness_outline),
    Settings(OneUiIcons.drawable.ic_oui_settings_outline),
    Lock(OneUiIcons.drawable.ic_oui_lock_outline),
    Exit(OneUiIcons.drawable.ic_oui_close),
    Hash(R.drawable.ic_file_hash),
    Empty(OneUiIcons.drawable.ic_oui_folder_outline),
}

internal val FileCategory.symbol: Symbol get() = when (this) {
    FileCategory.Folder -> Symbol.Folder
    FileCategory.Video -> Symbol.Video
    FileCategory.Image -> Symbol.Image
    FileCategory.Audio -> Symbol.Audio
    FileCategory.Text -> Symbol.Text
    FileCategory.Document -> Symbol.Document
}

internal val CloudFile.typeSymbol: Symbol get() = when (val kind = category) {
    FileCategory.Text, FileCategory.Document -> when {
        subtitleMime(name) != null -> Symbol.Subtitles
        extension in archiveExtensions -> Symbol.Archive
        kind == FileCategory.Text -> Symbol.Text
        // Also describe video containers that are not offered by the in-app player.
        extension in additionalVideoExtensions -> Symbol.Video
        else -> when (MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.substringBefore('/')) {
            "audio" -> Symbol.Audio
            "image" -> Symbol.Image
            "text" -> Symbol.Text
            "video" -> Symbol.Video
            else -> Symbol.Document
        }
    }
    else -> kind.symbol
}

private val archiveExtensions = setOf(
    "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "zst", "tzst",
)
private val additionalVideoExtensions = setOf("mpeg", "mpg", "m2ts")

internal fun Context.dp(value: Int): Int = (resources.displayMetrics.density * value + 0.5f).toInt()

internal val Context.controlTouchSize: Int get() = resources.getDimensionPixelSize(R.dimen.control_touch_size)

internal fun View.confirmHapticFeedback() {
    val feedback = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
    performHapticFeedback(feedback)
}

internal fun Context.icon(symbol: Symbol, color: Int? = null): Drawable? =
    AppCompatResources.getDrawable(this, symbol.drawable)?.mutate()?.apply { if (color != null) setTint(color) }

/** Match SESL's navigation and overflow icons, including Samsung's day/night overlays. */
internal fun Context.toolbarIcon(symbol: Symbol): Drawable? = icon(symbol)?.apply {
    val colors = obtainStyledAttributes(R.styleable.WorkspaceText)
    try {
        colors.getColorStateList(R.styleable.WorkspaceText_actionMenuTextColor)?.let(::setTintList)
    } finally {
        colors.recycle()
    }
}

internal fun Context.borderlessIconButton(symbol: Symbol) = AppCompatImageButton(this).apply {
    setImageDrawable(icon(symbol))
    selectableBackground(borderless = true)
}

internal fun Context.label(value: CharSequence = "", size: Float = 16f, secondary: Boolean = false): AppCompatTextView =
    AppCompatTextView(this).apply {
        text = value
        textSize = size
        contentTextColors(secondary)?.let(::setTextColor)
    }

/** setSingleLine installs its own transformation. Applying the input type last
 * keeps password masking intact on Android and SESL edit controls. */
internal fun EditText.configureSingleLineInput(type: Int) {
    setSingleLine()
    inputType = type
    if (type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
        type and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        isSaveEnabled = false
    }
}

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

internal fun Context.dialogForm(views: List<View>) = column().apply {
    setPadding(dp(22), dp(12), dp(22), dp(8))
    views.forEach { child ->
        addView(child, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })
    }
}

/** One UI provides the shape, ripple and text sizes. Tie the ink to the actual fill. */
internal fun ViewGroup.primaryAction(): AppCompatButton =
    (LayoutInflater.from(context).inflate(R.layout.oneui_primary_action, this, false) as AppCompatButton).apply {
        val fill = context.themeColor(SeslResources.attr.colorPrimary, context.accentColor())
        setTextColor(if (ColorUtils.calculateContrast(Color.WHITE, fill) >= 4.5) Color.WHITE else Color.BLACK)
    }

internal fun Context.button(title: String, action: () -> Unit): AppCompatButton =
    AppCompatButton(this).apply {
        text = title
        isAllCaps = false
        setOnClickListener { action() }
    }

internal fun View.selectableBackground(borderless: Boolean = false) {
    val value = TypedValue()
    val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground
    if (context.theme.resolveAttribute(attr, value, true) && value.resourceId != 0) setBackgroundResource(value.resourceId)
}

internal fun View.centerActionColumn(width: Int) {
    val inset = maxOf(context.dp(24), (width - context.dp(512)) / 2)
    setPaddingRelative(inset, paddingTop, inset, paddingBottom)
}

internal fun ViewGroup.addFullWidth(child: View) = addView(
    child, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
)

internal fun View.showWhen(show: Boolean) { visibility = if (show) View.VISIBLE else View.GONE }

/** Keep the slot stable if the next string uses a taller script fallback. */
internal fun android.widget.TextView.reserveTextLines(lines: Int) {
    setLines(lines)
    ellipsize = android.text.TextUtils.TruncateAt.END
    val font = paint.fontMetricsInt
    val height = maxOf(lineHeight, font.bottom - font.top) * lines + paddingTop + paddingBottom + context.dp(3)
    layoutParams = layoutParams.apply { this.height = height }
}

internal fun ToolbarLayout.showBackButton(onBack: () -> Unit) {
    showNavigationButtonAsBack = true
    showNavigationButton = true
    setNavigationButtonTooltip(context.getString(R.string.workspace_settings_back))
    setNavigationButtonOnClickListener { onBack() }
}

internal fun String.displayTime(): String = take(16).replace('T', ' ')
