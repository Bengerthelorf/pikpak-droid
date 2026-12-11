package com.snaix.pikpak.workspace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Parcelable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.*
import com.snaix.pikpak.drive.preview.CloudPreviews
import com.snaix.pikpak.drive.preview.FileThumbnailView
import com.snaix.pikpak.drive.preview.FolderCovers
import com.snaix.pikpak.drive.preview.PreviewFile
import com.snaix.pikpak.library.ui.*
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.ui.*
import kotlinx.coroutines.CoroutineScope

internal data class WorkspaceRow(
    val title: String,
    val detail: String? = null,
    val icon: Symbol? = null,
    val section: Boolean = false,
    val selected: Boolean? = null,
    val onLongClick: (() -> Unit)? = null,
    val overflow: (() -> Unit)? = null,
    val thumbnail: PreviewFile? = null,
    val previewThumbnail: (() -> Unit)? = null,
    val tile: DriveTile? = null,
    val thumbnailBitmap: Bitmap? = null,
    val fileId: String? = null,
    val revealed: Boolean = false,
    val hasSelectedDescendants: Boolean = false,
    val toggleSelection: (() -> Boolean)? = null,
    val driveMetadata: (() -> DriveRowMetadata)? = null,
    val drag: ((View) -> Boolean)? = null,
    val libraryHero: LibraryHero? = null,
    val libraryPlaceholder: Boolean = false,
    val libraryShelf: LibraryEpisodeShelf? = null,
    val facets: Map<String, () -> Unit>? = null,
    val libraryGenre: LibraryGenreCard? = null,
    val groupKey: String? = null,
    val action: (() -> Unit)? = null,
) {
    val isRecoveryContent: Boolean get() = fileId != null || tile != null || libraryHero != null ||
        libraryGenre?.loading == false || libraryShelf?.cards?.any { !it.loading } == true

    fun displayDetail(): String? = detail ?: driveMetadata?.invoke()?.combined()
}

internal class WorkspaceAdapter(
    private val scope: CoroutineScope,
    private val previews: CloudPreviews,
    private val covers: FolderCovers? = null,
    private val libraryShelfPositions: LruCache<String, Parcelable>? = null,
    private val onLibraryColors: ((LibraryHeroArtworkKey, LibraryDetailColors?) -> Unit)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var rows: List<WorkspaceRow> = emptyList()

    fun submit(value: List<WorkspaceRow>, incremental: Boolean = false) {
        val old = rows
        rows = value
        if (!incremental || old.isEmpty()) {
            notifyDataSetChanged()
            return
        }
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = value.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val before = old[oldItemPosition]
                val after = value[newItemPosition]
                if (before.groupKey != after.groupKey) return false
                return when {
                    before.libraryHero != null || after.libraryHero != null -> before.libraryHero != null && after.libraryHero != null
                    before.libraryShelf != null || after.libraryShelf != null ->
                        before.libraryShelf?.key == after.libraryShelf?.key
                    before.libraryGenre != null || after.libraryGenre != null ->
                        before.libraryGenre?.name == after.libraryGenre?.name
                    before.fileId != null || after.fileId != null -> before.fileId == after.fileId
                    else -> before.title == after.title && before.libraryPlaceholder == after.libraryPlaceholder &&
                        before.section == after.section
                }
            }
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                old[oldItemPosition] == value[newItemPosition] &&
                    hasDivider(old, oldItemPosition) == hasDivider(value, newItemPosition)
        }, false).dispatchUpdatesTo(this)
    }

    private fun hasDivider(items: List<WorkspaceRow>, position: Int) = !items[position].section &&
        position < items.lastIndex && !items[position + 1].section && items[position + 1].tile == null

    fun previewRows(start: Int): List<WorkspaceRow> {
        val first = start.coerceIn(0, rows.size)
        return rows.subList(first, (first + 40).coerceAtMost(rows.size)).map {
            // Previews are inert and use the existing icons without requesting any new images.
            val shelf = it.libraryShelf?.let { shelf ->
                shelf.copy(cards = shelf.cards.take(8).map { card ->
                    card.copy(still = null, preview = null, adultPoster = null,
                        genre = card.genre?.copy(posters = emptyList()))
                }, open = {}, options = null, all = null, toggle = null)
            }
            it.copy(onLongClick = null, overflow = null, thumbnail = null, previewThumbnail = null,
                thumbnailBitmap = null, tile = it.tile?.copy(cover = null, tmdbPoster = null, adultPoster = null),
                libraryHero = null, libraryShelf = shelf, libraryGenre = it.libraryGenre?.copy(posters = emptyList()),
                toggleSelection = null, drag = null, action = null)
        }
    }

    override fun getItemCount() = rows.size

    fun hasWorkspaceContent() = rows.any { it.isRecoveryContent }

    fun isTile(position: Int) = rows.getOrNull(position)?.let { it.tile != null || it.libraryGenre != null } == true

    fun groupKey(position: Int) = rows.getOrNull(position)?.groupKey

    fun shelfKey(position: Int) = rows.getOrNull(position)?.libraryShelf?.key

    override fun getItemViewType(position: Int) = when {
        rows[position].facets != null -> 6
        rows[position].libraryGenre != null -> 5
        isTile(position) -> 1
        rows[position].libraryHero != null -> 2
        rows[position].libraryShelf != null -> 3
        rows[position].libraryPlaceholder -> 4
        else -> 0
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        when (viewType) {
            1 -> DriveTileHolder(parent.context, scope, previews, checkNotNull(covers))
            2 -> LibraryWorkHeroHolder(parent.context, scope, onLibraryColors)
            3 -> LibraryEpisodeShelfHolder(parent.context, scope, previews, libraryShelfPositions)
            4 -> LibraryMetadataPlaceholderHolder(parent.context)
            6 -> FacetHolder(parent.context)
            5 -> LibraryGenreHolder(parent.context, scope)
            else -> Holder(parent.context)
        }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        holder.itemView.setTag(R.id.workspace_list, row.fileId)
        when (holder) {
            is FacetHolder -> holder.bind(checkNotNull(row.facets))
            is DriveTileHolder -> holder.bind(row)
            is LibraryWorkHeroHolder -> holder.bind(checkNotNull(row.libraryHero))
            is LibraryEpisodeShelfHolder -> holder.bind(checkNotNull(row.libraryShelf))
            is LibraryMetadataPlaceholderHolder -> holder.bind(row.title)
            is LibraryGenreHolder -> holder.bind(checkNotNull(row.libraryGenre), row.action ?: {})
            is Holder -> {
                holder.bind(row, hasDivider(rows, position), scope, previews)
            }
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is LibraryEpisodeShelfHolder) holder.rememberPosition()
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is DriveTileHolder -> holder.recycle()
            is LibraryWorkHeroHolder -> holder.recycle()
            is LibraryEpisodeShelfHolder -> holder.recycle()
            is LibraryGenreHolder -> holder.recycle()
            is Holder -> holder.recycle()
        }
    }

    class Holder(context: Context) : RecyclerView.ViewHolder(context.column().apply {
        layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }) {
        private val container = itemView as LinearLayout
        private val item = context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(62)
            setPaddingRelative(context.dp(19), context.dp(10), context.dp(9), context.dp(10))
        }
        private val iconFrame = FileThumbnailView(context)
        private val title = context.label()
        private val detail = context.label(size = 13f, secondary = true)
        private val sizeLabel = context.label(size = 13f, secondary = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
            maxWidth = context.dp(144)
        }
        private val check = AppCompatCheckBox(context).apply { isClickable = false; isFocusable = false }
        private val checkDrawable = check.buttonDrawable
        private val partialCheckDrawable by lazy { AppCompatResources.getDrawable(context, R.drawable.workspace_check_partial) }
        private val more = context.borderlessIconButton(Symbol.More)
        private val drag = context.borderlessIconButton(Symbol.Move)
        private val divider = View(context).apply {
            setBackgroundColor(context.themeColor(com.google.android.material.R.attr.colorOutlineVariant, 0x14555555))
        }
        init {
            val text = context.column()
            text.addFullWidth(title)
            text.addFullWidth(context.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(detail, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(sizeLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) })
            })
            item.addView(iconFrame, LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                marginEnd = context.dp(11)
            })
            item.addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            item.addView(check, 0, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            item.addView(drag, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            item.addView(more, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            container.addFullWidth(item)
            container.addView(divider, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(1)).apply {
                marginStart = context.dp(18)
                marginEnd = context.dp(18)
            })
        }

        fun recycle() = iconFrame.recycle()

        private fun showSelection(checked: Boolean, hasSelectedDescendants: Boolean) {
            val partial = hasSelectedDescendants && !checked
            val indicator = if (partial) partialCheckDrawable else checkDrawable
            if (check.buttonDrawable !== indicator) check.setButtonDrawable(indicator)
            check.isChecked = checked
            ViewCompat.setStateDescription(check, if (partial) check.context.getString(R.string.ui_cover_selected_descendants) else null)
        }

        fun bind(row: WorkspaceRow, hasDivider: Boolean, scope: CoroutineScope, previews: CloudPreviews) {
            val context = item.context
            val emphasis = context.themeColor(androidx.appcompat.R.attr.colorPrimary, title.currentTextColor)
            title.text = row.title
            title.textSize = if (row.section) 14f else 17f
            title.maxLines = if (row.section) 1 else 2
            title.ellipsize = TextUtils.TruncateAt.END
            title.setTypeface(null, if (row.section) Typeface.BOLD else Typeface.NORMAL)
            val metadata = row.driveMetadata?.invoke()
            val description = metadata?.date ?: row.detail
            sizeLabel.text = metadata?.size
            sizeLabel.showWhen(metadata != null)
            detail.text = description.orEmpty()
            detail.showWhen(metadata != null || !description.isNullOrBlank())
            detail.maxLines = if (row.section) 1 else 2
            detail.ellipsize = TextUtils.TruncateAt.END
            val drawable = row.icon?.let { context.icon(it, emphasis) }
            iconFrame.bind(row.thumbnail, previews, scope, drawable, readyBitmap = row.thumbnailBitmap)
            iconFrame.showWhen(drawable != null || row.thumbnail != null || row.thumbnailBitmap != null)
            val preview = row.previewThumbnail
            iconFrame.contentDescription = preview?.let { appString(R.string.ui_preview_item, row.title) }
            iconFrame.setOnClickListener(preview?.let { View.OnClickListener { preview() } })
            iconFrame.setOnLongClickListener(if (preview != null && row.onLongClick != null) {
                View.OnLongClickListener { row.onLongClick.invoke(); true }
            } else null)
            iconFrame.isClickable = preview != null
            iconFrame.isFocusable = preview != null
            if (preview != null) iconFrame.selectableBackground(true) else iconFrame.background = null
            showSelection(row.selected == true, row.hasSelectedDescendants)
            check.showWhen(row.selected != null)
            item.setPaddingRelative(context.dp(if (row.selected != null) 4 else 19), item.paddingTop, context.dp(9), item.paddingBottom)
            val inset = context.dp(if (row.selected != null) 4 else 19) +
                (if (row.selected != null) context.controlTouchSize else 0) + context.dp(59)
            val params = divider.layoutParams as LinearLayout.LayoutParams
            if (params.marginStart != inset) {
                params.marginStart = inset
                divider.layoutParams = params
            }
            val toggle = row.toggleSelection
            check.contentDescription = toggle?.let { context.getString(R.string.ui_select_named_item, row.title) }
            check.setOnClickListener(toggle?.let { View.OnClickListener { showSelection(toggle(), row.hasSelectedDescendants) } })
            check.isClickable = toggle != null
            check.isFocusable = toggle != null
            more.contentDescription = appString(R.string.ui_item_actions, row.title)
            more.showWhen(row.overflow != null)
            more.setOnClickListener(if (row.overflow != null) View.OnClickListener { row.overflow.invoke() } else null)
            drag.bindDriveDrag(row, item)
            divider.showWhen(hasDivider)
            item.minimumHeight = context.dp(if (row.section) 43 else 62)
            item.isSelected = row.selected == true
            item.isClickable = row.action != null
            item.setOnClickListener(if (row.action != null) View.OnClickListener { row.action.invoke() } else null)
            item.isFocusable = row.action != null
            item.setOnLongClickListener(if (row.onLongClick != null) View.OnLongClickListener { row.onLongClick.invoke(); true } else null)
            if (row.action != null) item.selectableBackground() else item.background = null
            item.isPressed = row.revealed
        }
    }
}
