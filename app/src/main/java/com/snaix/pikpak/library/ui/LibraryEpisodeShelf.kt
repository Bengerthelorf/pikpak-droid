package com.snaix.pikpak.library.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.os.Parcelable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.preview.CloudPreviews
import com.snaix.pikpak.drive.preview.FileThumbnailView
import com.snaix.pikpak.drive.preview.PreviewFile
import com.snaix.pikpak.library.metadata.AdultPoster
import com.snaix.pikpak.library.tmdb.TmdbPoster
import com.snaix.pikpak.ui.*
import kotlinx.coroutines.CoroutineScope

internal data class LibraryEpisodeCard(
    val id: String,
    val title: String,
    val detail: String,
    val still: TmdbPoster?,
    val preview: PreviewFile?,
    val progress: Int?,
    val progressLabel: String?,
    val accessibilityLabel: String? = null,
    val adultPoster: AdultPoster? = null,
    val genre: LibraryGenreCard? = null,
    val loading: Boolean = false,
)

internal data class LibraryEpisodeShelf(
    val key: String,
    val cards: List<LibraryEpisodeCard>,
    val open: (String) -> Unit,
    val options: ((String) -> Unit)? = null,
    val all: (() -> Unit)? = null,
    val title: String? = null,
    val layout: LibraryShelfLayout = LibraryShelfLayout.Landscape,
    val allLabel: Int = R.string.library_all_episodes,
    val expanded: Boolean = true,
    val toggle: (() -> Unit)? = null,
)

internal enum class LibraryShelfLayout(val width: Int, val height: Int) {
    Landscape(172, 97), Portrait(96, 144), Person(94, 80), BrowsePoster(112, 168), Genre(158, 95),
}

internal class LibraryEpisodeShelfHolder(
    private val context: Context,
    scope: CoroutineScope,
    previews: CloudPreviews,
    private val positions: LruCache<String, Parcelable>? = null,
) : RecyclerView.ViewHolder(context.column().apply {
    layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
}) {
    private var shown: LibraryEpisodeShelf? = null
    private val cards = object : ListAdapter<LibraryEpisodeCard, RecyclerView.ViewHolder>(object : DiffUtil.ItemCallback<LibraryEpisodeCard>() {
        override fun areItemsTheSame(old: LibraryEpisodeCard, new: LibraryEpisodeCard) = old.id == new.id
        override fun areContentsTheSame(old: LibraryEpisodeCard, new: LibraryEpisodeCard) = old == new
    }) {
        override fun getItemViewType(position: Int) = if (shown?.layout == LibraryShelfLayout.Genre) 1 else 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == 1) LibraryGenreHolder(parent.context, scope, rail = true) else Card(parent.context, scope, previews)
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = getItem(position)
            val open: () -> Unit = { shown?.open?.invoke(item.id) }
            when (holder) {
                is LibraryGenreHolder -> holder.bind(checkNotNull(item.genre), open)
                is Card -> holder.bind(item, shown?.layout ?: LibraryShelfLayout.Landscape, open,
                    shown?.options?.let { { shown?.options?.invoke(item.id) } })
            }
        }
        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            when (holder) {
                is LibraryGenreHolder -> holder.recycle()
                is Card -> holder.recycle()
            }
        }
    }
    private val rail = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false).apply { initialPrefetchItemCount = 2 }
        adapter = cards
        itemAnimator = null
        clipToPadding = false
        setPaddingRelative(context.dp(16), 0, context.dp(4), 0)
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    private val heading = context.label(size = 16f).apply {
        setTypeface(null, Typeface.BOLD)
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val disclosure = AppCompatImageView(context).apply {
        setImageDrawable(context.icon(Symbol.ChevronEnd, heading.currentTextColor)?.apply { isAutoMirrored = false })
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val titleArea = context.row().apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.controlTouchSize
        addView(heading, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(disclosure, LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply {
            marginStart = context.dp(4)
            marginEnd = context.dp(4)
        })
    }
    private val all = context.label(context.getString(R.string.library_all_episodes), 14f).apply {
        minimumHeight = context.controlTouchSize
        setTextColor(context.accentColor())
        setPaddingRelative(context.dp(10), 0, context.dp(10), 0)
        gravity = Gravity.CENTER
        isFocusable = true
        selectableBackground()
        setOnClickListener { shown?.all?.invoke() }
    }

    init {
        val root = itemView as LinearLayout
        root.addFullWidth(context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.controlTouchSize
            setPaddingRelative(context.dp(16), 0, context.dp(8), 0)
            addView(titleArea, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(all, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        root.addFullWidth(rail)
    }

    fun bind(value: LibraryEpisodeShelf) {
        val old = shown
        if (old?.key != value.key || !value.expanded) rememberPosition()
        shown = value
        bindHeader(value)
        rail.showWhen(value.expanded)
        rail.importantForAccessibility = if (value.expanded) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (!value.expanded) {
            if (rail.adapter != null) {
                rail.adapter = null
                rail.animate().cancel()
                rail.alpha = 1f
                cards.submitList(null)
            }
            return
        }
        if (rail.adapter == null) rail.adapter = cards
        val sameExpandedShelf = old?.takeIf { it.key == value.key && it.expanded }
        if (sameExpandedShelf != null && (sameExpandedShelf.options == null) != (value.options == null)) {
            // The cached home strip becomes interactive when the full library arrives.
            cards.notifyItemRangeChanged(0, cards.itemCount)
        }
        if (sameExpandedShelf?.cards == value.cards && sameExpandedShelf.layout == value.layout) return
        cards.submitList(value.cards) {
            if (shown?.key != value.key || shown?.expanded != true || sameExpandedShelf != null) return@submitList
            val saved = positions?.get(value.key)
            if (saved != null) rail.layoutManager?.onRestoreInstanceState(saved) else rail.scrollToPosition(0)
            if (old != null && ValueAnimator.areAnimatorsEnabled()) {
                rail.animate().cancel()
                rail.alpha = .72f
                rail.animate().alpha(1f).setDuration(190).setInterpolator(DecelerateInterpolator()).start()
            }
        }
    }

    private fun bindHeader(value: LibraryEpisodeShelf) {
        heading.text = value.title ?: context.getString(R.string.library_available_episodes)
        ViewCompat.setStateDescription(heading, context.getString(R.string.library_loading)
            .takeIf { value.cards.firstOrNull()?.loading == true })
        val collapsible = value.toggle != null
        val open = value.all.takeUnless { collapsible }
        heading.setOnClickListener(open?.let { View.OnClickListener { it() } })
        heading.isClickable = open != null
        heading.importantForAccessibility = if (collapsible) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        titleArea.setOnClickListener(value.toggle?.let { View.OnClickListener { it() } })
        titleArea.isClickable = collapsible
        titleArea.isFocusable = collapsible
        titleArea.contentDescription = heading.text.takeIf { collapsible }
        if (collapsible && titleArea.background == null) titleArea.selectableBackground()
        if (!collapsible) titleArea.background = null
        ViewCompat.setAccessibilityHeading(titleArea, collapsible)
        ViewCompat.setStateDescription(titleArea, if (collapsible) context.getString(
            if (value.expanded) R.string.drawer_stars_expanded else R.string.drawer_stars_collapsed,
        ) else null)
        disclosure.rotation = if (value.expanded) 270f else 90f
        disclosure.showWhen(collapsible)
        all.setText(value.allLabel)
        all.contentDescription = value.title?.let { context.getString(R.string.library_browse_section, it) }
        all.showWhen(value.all != null)
    }

    fun rememberPosition() {
        val key = shown?.takeIf { it.expanded && it.allLabel == R.string.library_browse_all }?.key ?: return
        if (cards.itemCount > 0) rail.layoutManager?.onSaveInstanceState()?.let { positions?.put(key, it) }
    }

    fun recycle() {
        rememberPosition()
        shown = null
        rail.animate().cancel()
        rail.alpha = 1f
        cards.submitList(null)
    }

    private class Card(context: Context, private val scope: CoroutineScope, private val previews: CloudPreviews) :
        RecyclerView.ViewHolder(context.column().apply {
            layoutParams = RecyclerView.LayoutParams(context.dp(172), WRAP_CONTENT).apply { marginEnd = context.dp(10) }
            setPaddingRelative(0, 0, 0, context.dp(8))
            selectableBackground()
        }) {
        private val local = FileThumbnailView(context, symbolSize = 28)
        private var posters: PosterLayers? = null
        private val artForeground = View(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        private val art = FrameLayout(context).apply {
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(local, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(artForeground, FrameLayout.LayoutParams(0, 0))
        }
        private val title = context.label(size = 14f).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val detail = context.label(size = 12f, secondary = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val overflow = context.borderlessIconButton(Symbol.More)
        private val progress = context.libraryProgressBar()

        init {
            val root = itemView as LinearLayout
            root.addView(art, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(97)))
            root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(4)).apply { topMargin = context.dp(3) })
            root.addFullWidth(context.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(context.column().apply {
                    setPaddingRelative(context.dp(2), context.dp(4), 0, 0)
                    addFullWidth(title)
                    addFullWidth(detail)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(overflow, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize).apply {
                    gravity = Gravity.TOP
                })
            })
        }

        fun bind(card: LibraryEpisodeCard, layout: LibraryShelfLayout, open: () -> Unit, options: (() -> Unit)?) {
            val context = itemView.context
            itemView.layoutParams = itemView.layoutParams.apply { width = context.dp(layout.width) }
            art.layoutParams = (art.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (layout == LibraryShelfLayout.Person) context.dp(layout.height) else MATCH_PARENT
                height = context.dp(layout.height)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            art.background = context.libraryPosterBackground(card.title).apply {
                if (layout == LibraryShelfLayout.Person) cornerRadius = context.dp(layout.height / 2).toFloat()
            }
            posters = PosterLayers.bind(posters, art, artForeground, scope, card.still, card.adultPoster)
            val icon = if (layout == LibraryShelfLayout.Landscape && card.still == null && card.adultPoster == null) Symbol.Play else Symbol.Image
            local.bind(card.preview, previews, scope, context.icon(icon, context.contentTextColors(true)?.defaultColor),
                fillFrame = true)
            local.showWhen(!card.loading)
            val captionGravity = if (layout == LibraryShelfLayout.Person) Gravity.CENTER_HORIZONTAL else Gravity.START
            title.text = card.title
            title.gravity = captionGravity
            title.showWhen(card.title.isNotBlank())
            detail.text = card.detail
            detail.gravity = captionGravity
            detail.showWhen(card.detail.isNotBlank())
            progress.visibility = when {
                card.progress != null -> View.VISIBLE
                options != null -> View.INVISIBLE
                else -> View.GONE
            }
            progress.progress = card.progress ?: 0
            progress.contentDescription = card.progressLabel
            overflow.contentDescription = context.getString(R.string.ui_item_actions, card.title)
            overflow.showWhen(options != null)
            itemView.setOnLongClickListener(options?.let { action -> View.OnLongClickListener { action(); true } })
            itemView.isLongClickable = options != null
            overflow.setOnClickListener(options?.let { action -> View.OnClickListener { action() } })
            itemView.contentDescription = card.accessibilityLabel
            itemView.importantForAccessibility = if (card.loading) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            itemView.setOnClickListener(if (card.loading) null else View.OnClickListener { open() })
        }

        fun recycle() {
            posters?.clear()
            local.recycle()
        }
    }
}
