package com.snaix.pikpak.library.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.appcompat.widget.AppCompatButton
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import com.snaix.pikpak.R
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.drive.Choice
import com.snaix.pikpak.library.tmdb.TmdbArt
import com.snaix.pikpak.library.tmdb.TmdbPoster
import com.snaix.pikpak.library.tmdb.TmdbPosterView
import com.snaix.pikpak.player.WatchRecord
import com.snaix.pikpak.player.elapsedPlaybackTime
import com.snaix.pikpak.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LibraryHero(
    val backdrop: TmdbPoster?,
    val poster: TmdbPoster?,
    val title: String,
    val subtitle: String,
    val playLabel: String,
    val resume: WatchRecord?,
    val play: () -> Unit,
    val seasons: List<Choice>,
    val formats: List<String> = emptyList(),
    val selectedHero: TmdbPoster? = null,
    val adultCover: Bitmap? = null,
    val expectsPoster: Boolean = false,
    val fileId: String? = null,
) {
    val artworkKey = LibraryHeroArtworkKey(fileId, poster, backdrop, selectedHero, adultCover)

    fun primaryArtwork(landscape: Boolean) =
        selectedHero ?: if (landscape) backdrop ?: poster else poster ?: backdrop
}

internal data class LibraryHeroArtworkKey(
    val fileId: String?,
    val poster: TmdbPoster?,
    val backdrop: TmdbPoster?,
    val selected: TmdbPoster?,
    val adultCover: Bitmap?,
)

internal class LibraryWorkHeroHolder(
    private val context: Context,
    private val scope: CoroutineScope,
    private val publishColors: ((LibraryHeroArtworkKey, LibraryDetailColors?) -> Unit)? = null,
) : RecyclerView.ViewHolder(context.column().apply {
    layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
}) {
    private val container = itemView as LinearLayout
    private var topInset = 0
    private var headerArtworkType: TmdbArt? = null
    private val shadeColor = 0xff08090a.toInt()
    private var artworkKey: LibraryHeroArtworkKey? = null
    private var sampledPoster: TmdbPoster? = null
    private var sampledBitmap: Bitmap? = null
    private var colorJob: Job? = null
    private var palette: LibraryArtworkColors? = null
    private val artwork = TmdbPosterView(context, scope, topAlignedPortrait = true) { poster, bitmap ->
        if (artworkKey?.adultCover == null) sampleArtwork(poster, bitmap)
    }
    private val alternateArtwork = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val artworkShade = LibraryArtworkFade(context)
    private val neutralFade = View(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT,
            context.themeColor(android.R.attr.colorBackground)))
    }
    private val headline = context.label(size = 29f).apply {
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.WHITE)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val subtitle = context.label(size = 14f).apply {
        setTextColor(0xffe5e5e7.toInt())
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setPaddingRelative(0, context.dp(4), 0, 0)
    }
    private val caption = context.column().apply {
        setPadding(context.dp(20), 0, context.dp(20), context.dp(24))
        addFullWidth(headline)
        addFullWidth(subtitle)
    }
    private val frame = object : FrameLayout(context) {
        private val heightMotion = HeroHeightMotion(this)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            caption.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val configuration = context.resources.configuration
            val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val preferred = when {
                landscape -> (width * 9 / 16).coerceIn(context.dp(140), context.dp(188))
                headerArtworkType == TmdbArt.Poster -> (width * 4 / 3).coerceIn(context.dp(360), context.dp(520))
                else -> (width * 5 / 6).coerceIn(context.dp(300), context.dp(340))
            }
            val minimum = caption.measuredHeight + topInset + context.controlTouchSize + context.dp(14)
            val height = heightMotion.resolve(width, maxOf(preferred, minimum))
            // Leave room for the caption below the widescreen image instead of zooming a
            // landscape backdrop all the way to the bottom of a tall portrait hero.
            val artworkHeight = if (headerArtworkType == TmdbArt.Backdrop) minOf(height, width * 7 / 10) else height
            artwork.layoutParams.height = artworkHeight
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            artworkShade.position(artwork.height, caption.top)
        }
    }.apply {
        id = R.id.library_detail_artwork
        addView(artwork, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(alternateArtwork, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(artworkShade, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(neutralFade, FrameLayout.LayoutParams(MATCH_PARENT, context.dp(19), Gravity.BOTTOM))
        addView(caption, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }
    private val playShape = GradientDrawable().apply { cornerRadius = context.dp(16).toFloat() }
    private val play = AppCompatButton(context).apply {
        isAllCaps = false
        background = RippleDrawable(ColorStateList.valueOf(Color.TRANSPARENT), playShape, null)
        setPaddingRelative(context.dp(15), context.dp(6), context.dp(15), context.dp(6))
        minimumHeight = context.controlTouchSize
        maxLines = 2
    }
    private val progress = context.libraryProgressBar()
    private val resumeTime = context.label(size = 13f, secondary = true)
    private val resume = context.column().apply {
        addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(4)))
        addView(resumeTime, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(5)
        })
    }
    private val formats = ChipGroup(context).apply {
        chipSpacingHorizontal = context.dp(6)
        chipSpacingVertical = context.dp(5)
    }
    private val formatArea = object : FrameLayout(context) {
        private val heightMotion = HeroHeightMotion(this)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            setMeasuredDimension(measuredWidth, heightMotion.resolve(measuredWidth, measuredHeight))
        }
    }.apply {
        addView(formats, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val seasons = context.row()
    private val seasonStrip = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(seasons)
    }
    private var latestSeasons = emptyList<Choice>()
    private var seasonTitles = emptyList<Pair<String, Boolean?>>()
    private var currentFormats = emptyList<String>()
    private val actions = context.column().apply {
        setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(4))
        addFullWidth(play)
        addView(resume, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(7) })
        addFullWidth(formatArea)
        addView(seasonStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(7) })
    }

    init {
        container.addFullWidth(frame)
        container.addFullWidth(actions)
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, windowInsets ->
            val safe = windowInsets.getInsets(libraryDetailSafeInsets)
            if (topInset != safe.top) {
                topInset = safe.top
                frame.requestLayout()
            }
            caption.setPadding(safe.left + context.dp(20), 0, safe.right + context.dp(20), context.dp(24))
            actions.setPadding(safe.left + context.dp(16), context.dp(6), safe.right + context.dp(16), context.dp(4))
            windowInsets
        }
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = ViewCompat.requestApplyInsets(view)
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
    }

    fun bind(info: LibraryHero) {
        headline.text = info.title
        subtitle.text = info.subtitle
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val primaryArt = info.primaryArtwork(landscape)
        val fallbackArt = listOfNotNull(info.poster, info.backdrop).firstOrNull { it != primaryArt }
        // Keep the header height stable while returning from an actor or tag and reloading the cover.
        val artworkType = if (info.expectsPoster || info.adultCover != null) TmdbArt.Poster else primaryArt?.type
        if (headerArtworkType != artworkType) {
            headerArtworkType = artworkType
            frame.requestLayout()
        }
        if (artworkKey != info.artworkKey) {
            artworkKey = info.artworkKey
            colorJob?.cancel()
            sampledPoster = null
            sampledBitmap = null
            palette = null
            applyColors()
        }
        if (artworkType == null) frame.background = context.libraryPosterBackground(info.title).apply { cornerRadius = 0f }
        artwork.bind(primaryArt, fallbackArt)
        alternateArtwork.setImageBitmap(info.adultCover)
        alternateArtwork.showWhen(info.adultCover != null)
        info.adultCover?.let { sampleArtwork(null, it) }
        play.text = info.playLabel
        play.setOnClickListener { info.play() }
        val position = info.resume?.resumeMs ?: 0L
        val duration = info.resume?.durationMs?.takeIf { it > position }
        resume.showWhen(position > 0L)
        progress.showWhen(duration != null)
        if (duration != null) progress.progress = libraryProgressValue(position, duration)
        resumeTime.text = if (duration == null) context.getString(R.string.library_resume_at, elapsedPlaybackTime(position))
            else context.getString(R.string.library_resume_with_duration, elapsedPlaybackTime(position), elapsedPlaybackTime(duration))
        if (currentFormats != info.formats) {
            currentFormats = info.formats
            formatArea.setPadding(0, if (info.formats.isEmpty()) 0 else context.dp(10), 0, 0)
            formats.removeAllViews()
            info.formats.forEach { format ->
                formats.addView(context.label(format, 12f).apply {
                    setPaddingRelative(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                    background = GradientDrawable().apply {
                        cornerRadius = context.dp(6).toFloat()
                        setColor(context.raisedSurfaceColor())
                        setStroke(context.dp(1), ColorUtils.setAlphaComponent(currentTextColor, 46))
                    }
                })
            }
        }
        seasonStrip.showWhen(info.seasons.size > 1)
        latestSeasons = info.seasons
        val titles = info.seasons.map { it.title to it.selected }
        if (seasonTitles == titles) return
        seasonTitles = titles
        seasons.removeAllViews()
        titles.forEachIndexed { index, (title, selected) ->
            seasons.addView(context.button(title) { latestSeasons.getOrNull(index)?.action?.invoke() }.apply {
                minimumHeight = context.controlTouchSize
                isSelected = selected == true
                if (isSelected) setTextColor(context.accentColor())
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = context.dp(4) })
        }
        val selected = titles.indexOfFirst { it.second == true }
        if (selected >= 0) seasons.post {
            seasons.getChildAt(selected)?.let { seasonStrip.scrollTo(it.left - context.dp(8), 0) }
        }
    }

    private fun sampleArtwork(poster: TmdbPoster?, bitmap: Bitmap?) {
        val key = artworkKey ?: return
        if (bitmap === sampledBitmap || poster != null && poster == sampledPoster) return
        sampledPoster = poster
        sampledBitmap = bitmap
        colorJob?.cancel()
        if (bitmap == null) {
            palette = null
            applyColors()
            publishColors?.invoke(key, null)
            return
        }
        fun apply(appearance: LibraryArtworkColors) {
            if (key != artworkKey || bitmap !== sampledBitmap || context.appPrivacy?.state?.value?.locked == true) return
            palette = appearance
            publishColors?.invoke(key, applyColors())
        }
        val cached = LibraryArtworkColors.cached(bitmap)
        if (cached != null) apply(cached)
        else colorJob = scope.launch {
            apply(withContext(Dispatchers.Default) { LibraryArtworkColors.from(bitmap) })
        }
    }

    private fun applyColors(): LibraryDetailColors? {
        val colors = palette?.forTheme(context)
        val surface = colors?.surface ?: shadeColor
        frame.setBackgroundColor(surface)
        artworkShade.setArtwork(palette?.softArtwork, sampledPoster?.type == TmdbArt.Poster, surface)
        neutralFade.showWhen(colors == null)
        headline.setTextColor(if (colors == null) Color.WHITE
            else context.contentTextColors()?.defaultColor ?: Color.WHITE)
        subtitle.setTextColor(if (colors == null) 0xffe5e5e7.toInt()
            else context.contentTextColors(secondary = true)?.defaultColor ?: Color.WHITE)
        val button = colors?.let { ColorUtils.blendARGB(Color.WHITE, it.surface, .07f) } ?: context.accentColor()
        val ink = colors?.header ?: if (ColorUtils.calculateContrast(Color.BLACK, button) >
            ColorUtils.calculateContrast(Color.WHITE, button)) Color.BLACK else Color.WHITE
        playShape.setColor(button)
        play.setTextColor(ink)
        (play.background as RippleDrawable).setColor(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ink, 34)))
        return colors
    }

    fun recycle() {
        colorJob?.cancel()
        artworkKey = null
        sampledPoster = null
        sampledBitmap = null
        palette = null
        artwork.bind(null)
        alternateArtwork.setImageDrawable(null)
    }
}

/** Animate the measured height so the other rows in the list also move gradually. */
private class HeroHeightMotion(private val view: View) : View.OnAttachStateChangeListener {
    private var width = -1
    private var target = 0
    private var height = 0
    private var animator: ValueAnimator? = null
    private val start = Runnable {
        animator?.cancel()
        animator = ValueAnimator.ofInt(height, target).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                height = it.animatedValue as Int
                view.requestLayout()
            }
            start()
        }
    }

    init { view.addOnAttachStateChangeListener(this) }

    fun resolve(newWidth: Int, newHeight: Int): Int {
        if (width != newWidth || !view.isLaidOut || !view.isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            stop()
            width = newWidth
            target = newHeight
            height = newHeight
        } else if (target != newHeight) {
            target = newHeight
            view.removeCallbacks(start)
            view.postOnAnimation(start)
        }
        return height
    }

    private fun stop() {
        view.removeCallbacks(start)
        animator?.cancel()
        animator = null
    }

    override fun onViewAttachedToWindow(view: View) = Unit

    override fun onViewDetachedFromWindow(view: View) {
        stop()
        width = -1
    }
}

internal class LibraryMetadataPlaceholderHolder(context: Context) : RecyclerView.ViewHolder(context.column().apply {
    setPaddingRelative(context.dp(20), context.dp(14), context.dp(20), context.dp(16))
}) {
    private val title = context.label(size = 17f).apply {
        setTypeface(null, Typeface.BOLD)
        ViewCompat.setAccessibilityHeading(this, true)
        ViewCompat.setStateDescription(this, context.getString(R.string.tmdb_loading_details))
    }

    init {
        val content = itemView as LinearLayout
        content.addFullWidth(title)
        listOf(MATCH_PARENT, context.dp(144)).forEach { width ->
            content.addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(4).toFloat()
                    setColor(context.raisedSurfaceColor())
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(width, context.dp(9)).apply { topMargin = context.dp(8) })
        }
    }

    fun bind(section: String) { title.text = section }
}

internal fun Context.libraryProgressBar() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
    max = 1000
    progressTintList = ColorStateList.valueOf(accentColor())
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

internal fun libraryProgressValue(position: Long, duration: Long): Int =
    (1000.0 * position / duration).toInt().coerceIn(0, 1000)

internal fun Context.libraryPosterBackground(title: String): GradientDrawable {
    val surface = raisedSurfaceColor()
    val colors = intArrayOf(0xff5e79a4.toInt(), 0xff8771a1.toInt(), 0xff529284.toInt(), 0xffa97968.toInt())
    val color = colors[Math.floorMod(title.hashCode(), colors.size)]
    return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
        ColorUtils.blendARGB(surface, color, .26f), ColorUtils.blendARGB(surface, color, .09f),
    )).apply { cornerRadius = dp(14).toFloat() }
}
