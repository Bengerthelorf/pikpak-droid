package com.snaix.pikpak.drive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatImageView
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.preview.CloudPreviews
import com.snaix.pikpak.drive.preview.FileThumbnailView
import com.snaix.pikpak.drive.preview.FolderCoverRequest
import com.snaix.pikpak.drive.preview.FolderCovers
import com.snaix.pikpak.drive.preview.isCoverMedia
import com.snaix.pikpak.library.MediaLabel
import com.snaix.pikpak.library.metadata.AdultPoster
import com.snaix.pikpak.library.tmdb.TmdbPoster
import com.snaix.pikpak.library.ui.PosterLayers
import com.snaix.pikpak.library.ui.libraryPosterBackground
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.WorkspaceRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class DriveTile(
    val folder: Boolean, val cover: FolderCoverRequest?, val revision: Int,
    val poster: Boolean = false, val label: MediaLabel? = null,
    val tmdbPoster: TmdbPoster? = null,
    val adultPoster: AdultPoster? = null,
)

internal class DriveTileHolder(
    context: Context,
    private val scope: CoroutineScope,
    private val previews: CloudPreviews,
    covers: FolderCovers,
) : RecyclerView.ViewHolder(context.column().apply {
    layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    setPaddingRelative(context.dp(6), context.dp(4), context.dp(6), context.dp(10))
    gravity = Gravity.CENTER_HORIZONTAL
    selectableBackground()
}) {
    private val container = itemView as LinearLayout
    private val background = context.themeColor(com.google.android.material.R.attr.colorSurfaceContainer, 0x0a888888)
    private val accent = context.themeColor(androidx.appcompat.R.attr.colorPrimary)
    private var isPoster = false
    private val art = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val height = if (isPoster) MeasureSpec.makeMeasureSpec(
                MeasureSpec.getSize(widthMeasureSpec) * 3 / 2, MeasureSpec.EXACTLY,
            ) else heightMeasureSpec
            super.onMeasure(widthMeasureSpec, height)
        }
    }.apply {
        background = GradientDrawable().apply {
            setColor(this@DriveTileHolder.background)
            cornerRadius = context.dp(16).toFloat()
        }
    }
    private val thumbnail = FileThumbnailView(context, previewSize = 72, symbolSize = 47)
    private val folderCover = FolderTileArtwork(context, scope, covers)
    private var posters: PosterLayers? = null
    private val labelDot = View(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val more = context.borderlessIconButton(Symbol.More)
    private val drag = context.borderlessIconButton(Symbol.Move)
    private val check = AppCompatCheckBox(context).apply { isClickable = false; isFocusable = false }
    private val name = FileNameLabel(context).apply {
        textSize = 14f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_HORIZONTAL
        setPaddingRelative(context.dp(2), context.dp(6), context.dp(2), 0)
    }
    private var description = ""
    private var compactDetail: String? = null
    private val detail = context.label(size = 12f, secondary = true).apply {
        maxLines = 2
        addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) updateDetail()
        }
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_HORIZONTAL
    }

    init {
        art.addView(thumbnail, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        art.addView(folderCover, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        art.addView(labelDot, FrameLayout.LayoutParams(context.dp(13), context.dp(13), Gravity.BOTTOM or Gravity.START).apply {
            marginStart = context.dp(9)
            bottomMargin = context.dp(9)
        })
        art.addView(more, FrameLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize, Gravity.TOP or Gravity.END))
        art.addView(drag, FrameLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize, Gravity.TOP or Gravity.START))
        art.addView(check, FrameLayout.LayoutParams(context.dp(44), context.dp(44), Gravity.TOP or Gravity.END))
        container.addView(art, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(100)))
        container.addFullWidth(name)
        container.addFullWidth(detail)
    }

    fun bind(row: WorkspaceRow) {
        val tile = checkNotNull(row.tile)
        val context = itemView.context
        itemView.isSelected = row.selected == true
        itemView.isPressed = row.revealed
        itemView.isFocusable = row.action != null
        itemView.setOnClickListener(row.action?.let { action -> View.OnClickListener { action() } })
        itemView.isClickable = row.action != null
        val longClick = row.onLongClick?.let { action -> View.OnLongClickListener { action(); true } }
        itemView.setOnLongClickListener(longClick)
        itemView.isLongClickable = longClick != null
        if (isPoster != tile.poster) {
            isPoster = tile.poster
            art.layoutParams = art.layoutParams.apply { height = if (isPoster) WRAP_CONTENT else context.dp(100) }
        }
        val fullBleed = isPoster || row.thumbnail?.file?.isCoverMedia() == true ||
            !tile.folder && row.thumbnailBitmap != null
        art.clipToOutline = fullBleed
        art.background = if (isPoster) context.libraryPosterBackground(row.title) else GradientDrawable().apply {
            setColor(this@DriveTileHolder.background)
            cornerRadius = context.dp(16).toFloat()
        }
        posters = PosterLayers.bind(posters, art, labelDot, scope, tile.tmdbPoster, tile.adultPoster)
        labelDot.showWhen(tile.label != null)
        labelDot.background = tile.label?.let { label ->
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(label.color)
                setStroke(context.dp(1), background)
            }
        }
        val metadata = row.driveMetadata?.invoke()
        name.bindName(row.title, metadata != null && !tile.folder, metadata?.starred == true)
        description = row.detail ?: metadata?.combined().orEmpty()
        compactDetail = metadata?.size?.takeIf { row.detail == null && it.isNotBlank() }
        updateDetail()
        detail.showWhen(description.isNotBlank())
        check.isChecked = row.selected == true
        check.showWhen(row.selected != null)
        more.setImageDrawable(context.icon(Symbol.More, if (fullBleed) android.graphics.Color.WHITE else null))
        more.foreground = null
        more.background = if (fullBleed) {
            val inset = ((context.controlTouchSize - context.dp(30)) / 2).coerceAtLeast(0)
            android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
                setColor(0x88000000.toInt())
                shape = GradientDrawable.OVAL
            }, inset)
        } else null
        if (!fullBleed) more.selectableBackground(borderless = true)
        more.contentDescription = context.getString(R.string.ui_item_actions, row.title)
        more.setOnClickListener(row.overflow?.let { action -> View.OnClickListener { action() } })
        more.showWhen(row.overflow != null)
        drag.bindDriveDrag(row, itemView)
        folderCover.showWhen(tile.folder)
        folderCover.bind(tile.cover, tile.revision, if (tile.folder) row.thumbnailBitmap else null)
        thumbnail.showWhen(!tile.folder)
        thumbnail.bind(row.thumbnail, previews, scope, row.icon?.let { context.icon(it, accent) }, readyBitmap = if (tile.folder) null else row.thumbnailBitmap, fillFrame = fullBleed)
        val preview = row.previewThumbnail
        thumbnail.contentDescription = preview?.let { context.getString(R.string.ui_preview_item, row.title) }
        thumbnail.setOnClickListener(preview?.let { action -> View.OnClickListener { action() } })
        val previewLongClick = if (preview != null) longClick else null
        thumbnail.setOnLongClickListener(previewLongClick)
        // Registering a null listener still enables long clicks and can swallow taps on poster art.
        thumbnail.isLongClickable = previewLongClick != null
        thumbnail.isClickable = preview != null
        thumbnail.isFocusable = preview != null
    }

    // Prefer one complete value to an ellipsis in the middle of a date on narrow tiles.
    private fun updateDetail() {
        val compact = compactDetail?.takeIf {
            detail.width > 0 && detail.paint.measureText(description) > detail.width - detail.compoundPaddingStart - detail.compoundPaddingEnd
        }
        val shown = compact ?: description
        if (detail.text != shown) detail.text = shown
        detail.contentDescription = description.takeIf { shown != it }
    }

    fun folderImage(): Bitmap? = folderCover.currentImage()

    fun recycle() {
        thumbnail.recycle()
        folderCover.bind(null, 0)
        posters?.clear()
    }
}

private class FolderTileArtwork(
    context: Context,
    private val scope: CoroutineScope,
    private val covers: FolderCovers,
) : FrameLayout(context) {
    private val accent = context.themeColor(androidx.appcompat.R.attr.colorPrimary)
    private val folder = AppCompatImageView(context).apply {
        setImageDrawable(context.icon(Symbol.FolderFilled, accent))
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val cover = AppCompatImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        tag = "drive-folder-cover"
    }
    private val flap = View(context).apply {
        background = GradientDrawable().apply {
            setColor(accent)
            cornerRadius = context.dp(8).toFloat()
        }
        visibility = GONE
    }
    private val loading = LoadingIndicator(context).apply {
        contentDescription = context.getString(R.string.ui_loading_folder_cover)
        visibility = GONE
    }
    private var request: FolderCoverRequest? = null
    private var revision = 0
    private var job: Job? = null
    private var resolved = false

    init {
        addView(folder, LayoutParams(context.dp(95), context.dp(90), Gravity.CENTER))
        addView(cover, LayoutParams(context.dp(118), context.dp(76), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = context.dp(5)
        })
        addView(flap, LayoutParams(context.dp(74), context.dp(22), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = context.dp(13)
        })
        addView(loading, LayoutParams(context.dp(20), context.dp(20), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = context.dp(7)
        })
    }

    fun currentImage(): Bitmap? = (cover.drawable as? BitmapDrawable)?.bitmap

    fun bind(value: FolderCoverRequest?, version: Int, preview: Bitmap? = null) {
        val different = value?.key != request?.key || value == null && currentImage() !== preview
        if (different || version != revision || value?.folder?.folderStats != request?.folder?.folderStats) {
            job?.cancel()
            job = null
            request = value
            revision = version
            resolved = false
            loading.showWhen(false)
            if (different || (value?.folder?.folderStats as? com.snaix.pikpak.cloud.FolderStats.Complete)?.isEmpty == true)
                showCover(preview)
        }
        loadIfVisible()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        loadIfVisible()
    }

    override fun onDetachedFromWindow() {
        job?.cancel()
        job = null
        // Revalidate retained pages against the latest listing on return. Keep the image
        // in place while its content key is checked, avoiding a placeholder flash.
        resolved = false
        loading.showWhen(false)
        super.onDetachedFromWindow()
    }

    private fun loadIfVisible() {
        val target = request ?: return
        if (!isAttachedToWindow || job?.isActive == true || resolved) return
        val version = revision
        loading.showWhen(cover.drawable == null)
        job = scope.launch {
            val image = covers.load(target)
            if (request == target && revision == version) {
                resolved = true
                loading.showWhen(false)
                showCover(image)
            }
        }
    }

    private fun showCover(image: android.graphics.Bitmap?) {
        if (image == null) cover.setImageDrawable(null) else cover.setImageBitmap(image)
        cover.showWhen(image != null)
        flap.showWhen(image != null)
        folder.alpha = if (image == null) 1f else 0.72f
    }
}
