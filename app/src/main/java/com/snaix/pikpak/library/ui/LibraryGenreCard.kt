package com.snaix.pikpak.library.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.animation.doOnEnd
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.library.tmdb.TmdbArtwork
import com.snaix.pikpak.library.tmdb.TmdbPoster
import com.snaix.pikpak.library.tmdb.TmdbPosterView
import com.snaix.pikpak.ui.*
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope

private const val GENRE_HALO_MS = 320L
private const val GENRE_FAN_START_MS = 80L
private const val GENRE_FAN_MS = 205L
private const val GENRE_FAN_STAGGER_MS = 25L
private const val GENRE_CLEAR_MS = 80L
private const val GENRE_VISIBLE_WAIT_MS = 90L
private const val GENRE_MIDDLE_OPACITY = .62f
private val genreFanEasing = PathInterpolator(.2f, 1.32f, .35f, 1f)
private val genreFadeEasing = PathInterpolator(.22f, 1f, .36f, 1f)
internal data class LibraryGenreCard(val name: String, val count: String, val posters: List<TmdbPoster>, val loading: Boolean = false)

internal class LibraryGenreCardView(
    context: Context,
    scope: CoroutineScope,
    private val lightAngleDegrees: Float = 0f,
) : FrameLayout(context) {
    private val glass = GenreGlassDrawable(context, context.dp(20).toFloat(), lightAngleDegrees)
    private var posters = emptyList<TmdbPoster>()
    private var loading = false
    private var artworkWaitStarted: Long? = null
    private var showClearLeaves = true
    private var reveal: ValueAnimator? = null
    private val title = context.label(size = 17f).apply {
        setTypeface(null, Typeface.BOLD)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val count = context.label(size = 12f).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPaddingRelative(0, context.dp(4), 0, 0)
    }
    private val caption = context.column().apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addFullWidth(title)
        addFullWidth(count)
    }
    private val loadingCaption = context.column().apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = GONE
        for (width in listOf(50, 31)) {
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(4).toFloat()
                    setColor(context.raisedSurfaceColor())
                }
            }, android.widget.LinearLayout.LayoutParams(context.dp(width), context.dp(8)).apply { bottomMargin = context.dp(6) })
        }
    }
    private val foregroundImage = TmdbPosterView(context, scope, topAlignedPortrait = true,
        onLoadStarted = ::startArtworkWait,
        onLoadFailed = { if (artworkWaitStarted != null) resetReveal() }) { _, bitmap ->
        val waited = artworkWaitStarted?.let { SystemClock.uptimeMillis() - it }
        when {
            bitmap == null -> resetReveal(showFog = posters.isNotEmpty())
            waited != null && waited >= GENRE_VISIBLE_WAIT_MS -> revealArtwork(bitmap)
            reveal == null -> resetReveal()
        }
    }
    private val middleImage = TmdbPosterView(context, scope, topAlignedPortrait = true, softenArtwork = true).apply {
        if (Build.VERSION.SDK_INT >= 31) {
            val blur = context.dp(3).toFloat()
            setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP))
        }
    }
    private val rear = View(context)
    private val middle = posterPane(middleImage).apply {
        alpha = GENRE_MIDDLE_OPACITY
        foreground = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x38768795, 0x06768795))
    }
    private val fog = ImageView(context).apply {
        visibility = GONE
        if (Build.VERSION.SDK_INT >= 31) {
            val blur = context.dp(15).toFloat()
            setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP))
        }
    }
    private val front = posterPane(foregroundImage).apply { addView(fog, LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
    private val fan = object : FrameLayout(context) {
        private val leaves = listOf(rear, middle, front)

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            visibility = GONE
            clipChildren = false
            clipToPadding = false
            leaves.forEach { addView(it, LayoutParams(0, 0)) }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val width = MeasureSpec.getSize(widthMeasureSpec)
            leaves.forEachIndexed { index, leaf ->
                val artHeight = (height * (if (index == 2) .87f else .79f + index * .035f)).toInt()
                val artWidth = minOf((width * .68f).toInt(), (artHeight * .68f).toInt())
                leaf.layoutParams.width = artWidth
                leaf.layoutParams.height = artHeight
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            val offsets = floatArrayOf(.0f, .51f, 1f)
            val angles = floatArrayOf(-18f, -6f, 12f)
            leaves.forEachIndexed { index, leaf ->
                val w = leaf.measuredWidth
                val h = leaf.measuredHeight
                val angle = Math.toRadians(angles[index].toDouble())
                val extraX = ceil(maxOf(0.0, (w * abs(cos(angle)) + h * abs(sin(angle)) - w) * .5)).toInt()
                val extraY = ceil(maxOf(0.0, (h * abs(cos(angle)) + w * abs(sin(angle)) - h) * .5)).toInt()
                val available = width - w
                val foremost = leaf === front
                val leading = if (foremost) available - extraX + context.dp(6)
                    else extraX + ((available - 2 * extraX).coerceAtLeast(0) * offsets[index]).toInt()
                val x = if (rtl) available - leading else leading
                val minTop = extraY + context.dp(3)
                val maxTop = (height - h - extraY - context.dp(4)).coerceAtLeast(minTop)
                val y = if (foremost) extraY - context.dp(4)
                    else ((height - h) / 2 + context.dp(2 - index * 2)).coerceIn(minTop, maxTop)
                leaf.layout(x, y, x + w, y + h)
                leaf.rotation = if (rtl) -angles[index] else angles[index]
            }
        }
    }

    init {
        isFocusable = true
        background = glass
        clipChildren = false
        clipToPadding = false
        foreground = RippleDrawable(ColorStateList.valueOf(0x33ffffff),
            null, GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = glass.radius })
        addView(fan, LayoutParams(0, MATCH_PARENT, Gravity.END))
        addView(caption, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = context.dp(13)
        })
        addView(loadingCaption, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = context.dp(13)
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val artwork = if (fan.visibility == GONE) 0 else (width * .56f).toInt().coerceAtMost(context.dp(125))
        fan.layoutParams.width = artwork
        caption.layoutParams.width = maxOf(0, width - artwork - context.dp(if (artwork == 0) 26 else 12))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (reveal == null) updateClearLeaves()
    }

    private fun updateClearLeaves() {
        if (!showClearLeaves || fan.visibility == GONE || rear.width == 0) {
            glass.setStack(emptyList(), emptyList())
            return
        }
        fun geometry(leaf: View): GenreLeaf {
            val toCard = Matrix().apply {
                setRotate(leaf.rotation, leaf.pivotX, leaf.pivotY)
                postTranslate((fan.left + leaf.left).toFloat(), (fan.top + leaf.top).toFloat())
            }
            return GenreLeaf(leaf.width.toFloat(), leaf.height.toFloat(), toCard, lightAngleDegrees - leaf.rotation)
        }
        val backLeaf = geometry(rear)
        val middleLeaf = geometry(middle)
        val frontLeaf = geometry(front)
        if (posters.size > 1) glass.setStack(listOf(backLeaf), listOf(middleLeaf, frontLeaf))
        else glass.setStack(listOf(backLeaf, middleLeaf), listOf(frontLeaf))
    }

    fun bind(card: LibraryGenreCard, open: () -> Unit) {
        glass.setGenre(if (card.loading) "" else card.name)
        title.text = card.name
        count.text = card.count
        caption.showWhen(!card.loading)
        loadingCaption.showWhen(card.loading)
        contentDescription = if (card.loading) null else "${card.name}, ${card.count}"
        importantForAccessibility = if (card.loading) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (posters != card.posters || loading != card.loading) {
            val frontChanged = posters.firstOrNull() != card.posters.firstOrNull()
            posters = card.posters
            val loadingChanged = loading != card.loading
            loading = card.loading
            fan.showWhen(loading || posters.isNotEmpty())
            middle.visibility = if (posters.size > 1) VISIBLE else INVISIBLE
            if (frontChanged || loadingChanged) {
                fog.background = glass.fogBackground()
                resetReveal(showFog = loading || posters.firstOrNull()?.let { TmdbArtwork.cached(it) == null } == true)
            }
            requestLayout()
        }
        foregroundImage.bind(posters.firstOrNull())
        middleImage.bind(posters.getOrNull(1))
        setOnClickListener(if (loading) null else OnClickListener { open() })
        isFocusable = !loading
    }

    private fun startArtworkWait() {
        if (artworkWaitStarted != null || reveal != null) return
        resetReveal(showFog = true)
        artworkWaitStarted = SystemClock.uptimeMillis()
    }

    private fun revealArtwork(bitmap: Bitmap) {
        artworkWaitStarted = null
        if (!isShown || !ValueAnimator.areAnimatorsEnabled()) {
            resetReveal()
            return
        }
        if (Build.VERSION.SDK_INT >= 31) {
            fog.setImageBitmap(bitmap)
            fog.scaleType = foregroundImage.scaleType
            if (fog.scaleType == ImageView.ScaleType.MATRIX) fog.imageMatrix = foregroundImage.imageMatrix
        }
        val total = GENRE_FAN_START_MS + GENRE_FAN_MS + GENRE_FAN_STAGGER_MS + GENRE_CLEAR_MS
        val animator = ValueAnimator.ofFloat(0f, total.toFloat()).apply {
            duration = total
            interpolator = LinearInterpolator()
            addUpdateListener { drawReveal(it.animatedValue as Float) }
            doOnEnd { if (reveal === it) resetReveal() }
        }
        reveal = animator
        animator.start()
    }

    private fun drawReveal(elapsed: Float) {
        glass.setHalo((elapsed / GENRE_HALO_MS).coerceIn(0f, 1f), fan.layoutDirection == LAYOUT_DIRECTION_RTL)
        val time = elapsed - GENRE_FAN_START_MS
        if (time < 0f) return
        val frontProgress = genreFanEasing.getInterpolation((time / GENRE_FAN_MS).coerceIn(0f, 1f))
        val middleProgress = genreFanEasing.getInterpolation(((time - GENRE_FAN_STAGGER_MS) / GENRE_FAN_MS).coerceIn(0f, 1f))
        val sharpness = genreFadeEasing.getInterpolation((time / 125f).coerceIn(0f, 1f))
        val middleFade = genreFadeEasing.getInterpolation(((time - GENRE_FAN_STAGGER_MS) / 115f).coerceIn(0f, 1f))
        val direction = if (fan.layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
        foregroundImage.alpha = 1f
        fog.alpha = 1f - sharpness
        front.scaleX = .96f + .04f * frontProgress.coerceAtMost(1f)
        front.rotation = (8f + 4f * frontProgress) * direction
        middle.alpha = GENRE_MIDDLE_OPACITY * middleFade
        middle.translationX = (front.left - middle.left) * .72f * (1f - middleProgress)
        middle.rotation = (7f - 13f * middleProgress) * direction
        middle.scaleX = .90f + .10f * middleProgress
        val glassTime = time - GENRE_FAN_MS - GENRE_FAN_STAGGER_MS
        if (glassTime >= 0f) {
            // Use the settled poster outlines so a moving poster never uncovers a stale glass edge.
            if (!showClearLeaves) {
                showClearLeaves = true
                updateClearLeaves()
            }
            glass.setClearOpacity(genreFadeEasing.getInterpolation((glassTime / GENRE_CLEAR_MS).coerceAtMost(1f)))
        }
    }

    private fun resetReveal(showFog: Boolean = false) {
        val animator = reveal
        reveal = null
        animator?.cancel()
        artworkWaitStarted = null
        showClearLeaves = !showFog
        glass.setClearOpacity(if (showFog) 0f else 1f)
        glass.setHalo(0f, false)
        fog.setImageDrawable(null)
        fog.showWhen(showFog)
        fog.alpha = 1f
        foregroundImage.alpha = if (showFog) 0f else 1f
        val direction = if (fan.layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
        front.scaleX = 1f
        front.rotation = 12f * direction
        middle.alpha = if (showFog) 0f else GENRE_MIDDLE_OPACITY
        middle.translationX = 0f
        middle.rotation = -6f * direction
        middle.scaleX = 1f
        updateClearLeaves()
    }

    override fun onDetachedFromWindow() {
        if (reveal != null) resetReveal()
        artworkWaitStarted = null
        super.onDetachedFromWindow()
    }

    private fun posterPane(image: TmdbPosterView) = FrameLayout(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        background = GradientDrawable().apply {
            cornerRadius = context.dp(9).toFloat()
            setColor(0x14ffffff)
        }
        clipToOutline = true
        addView(image, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun recycle() {
        posters = emptyList()
        loading = false
        foregroundImage.bind(null)
        middleImage.bind(null)
        fan.visibility = GONE
        resetReveal()
    }
}

internal class LibraryGenreHolder(context: Context, scope: CoroutineScope, rail: Boolean = false) :
    RecyclerView.ViewHolder(FrameLayout(context).apply {
        layoutParams = RecyclerView.LayoutParams(
            if (rail) context.dp(LibraryShelfLayout.Genre.width + 8) else MATCH_PARENT, WRAP_CONTENT,
        ).apply { if (rail) marginEnd = context.dp(5) }
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setPaddingRelative(context.dp(if (rail) 0 else 5), context.dp(7), context.dp(8), context.dp(if (rail) 0 else 5))
    }) {
    private val card = LibraryGenreCardView(context, scope)
    init {
        val height = if (rail) LibraryShelfLayout.Genre.height else 112
        (itemView as FrameLayout).addView(card, FrameLayout.LayoutParams(MATCH_PARENT, context.dp(height)))
    }
    fun bind(genre: LibraryGenreCard, open: () -> Unit) {
        card.bind(genre, open)
        itemView.setOnClickListener(if (genre.loading) null else View.OnClickListener { open() })
        itemView.isFocusable = false
    }
    fun recycle() = card.recycle()
}

private data class GenreLeaf(val width: Float, val height: Float, val toCard: Matrix, val lightAngle: Float) {
    fun outline(radius: Float) = Path().apply {
        addRoundRect(RectF(0f, 0f, width, height), radius, radius, Path.Direction.CW)
        transform(toCard)
    }
}

private class GenreGlassDrawable(context: Context, val radius: Float, private val lightAngleDegrees: Float) : Drawable() {
    private val optics = LiquidGlassPane(context.resources.displayMetrics.density)
    private val clearOptics = List(2) { LiquidGlassPane(context.resources.displayMetrics.density) }
    private val clearRadius = context.dp(9).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val surface = Path()
    private val haloMatrix = Matrix()
    private var genre = ""
    private var halo: RadialGradient? = null
    private var haloProgress = 0f
    private var haloFromLeft = false
    private var clearOpacity = 1f
    private var scene: Shader? = null
    private var refracted: Shader? = null
    private var panes = emptyList<GenreLeaf>()
    private var posters = emptyList<GenreLeaf>()
    private var clearLayers = emptyList<ClearLayer>()

    private class ClearLayer(val pane: GenreLeaf, val clip: Path, val scene: Shader, val lens: Shader?)

    fun setGenre(name: String) {
        if (genre == name) return
        genre = name
        halo = null
        updateShader()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) { updateShader() }

    private fun tone(offset: Float, saturation: Float, lightness: Float): Int {
        val hue = Math.floorMod(genre.hashCode() * 23, 360).toFloat()
        return ColorUtils.HSLToColor(floatArrayOf((hue + offset + 360f) % 360f, saturation, lightness))
    }

    fun fogBackground() = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        intArrayOf(tone(-12f, .29f, .26f), tone(8f, .34f, .46f), tone(25f, .26f, .22f)))

    private fun backdrop(width: Float, height: Float): Shader {
        fun tint(offset: Float, alpha: Int) = ColorUtils.setAlphaComponent(tone(offset, .68f, .57f), alpha)
        return LinearGradient(0f, height * .92f, width, 0f,
            intArrayOf(tint(-9f, 28), tint(0f, 42), tint(10f, 92), tint(17f, 69)),
            floatArrayOf(0f, .46f, .77f, 1f), Shader.TileMode.CLAMP)
    }

    fun setHalo(progress: Float, fromLeft: Boolean) {
        val visibleProgress = if (progress < 1f) progress else 0f
        if (haloProgress == visibleProgress && haloFromLeft == fromLeft) return
        haloProgress = visibleProgress
        haloFromLeft = fromLeft
        invalidateSelf()
    }

    private fun drawHalo(canvas: Canvas, width: Float, height: Float) {
        val progress = haloProgress
        if (progress <= 0f) return
        val shader = halo ?: RadialGradient(0f, 0f, 1f,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, tone(-30f, .72f, .56f), tone(-8f, .77f, .76f),
                tone(17f, .73f, .86f), tone(36f, .76f, .77f), Color.TRANSPARENT),
            floatArrayOf(0f, .69f, .76f, .82f, .87f, .92f, 1f), Shader.TileMode.CLAMP).also { halo = it }
        val x = width * if (haloFromLeft) .23f else .77f
        val y = height * .46f
        val distance = hypot(maxOf(x, width - x), maxOf(y, height - y))
        val remaining = 1f - progress
        val waveRadius = distance * (.08f + 1.14f * (1f - remaining * remaining * remaining))
        haloMatrix.setScale(waveRadius, waveRadius)
        haloMatrix.postTranslate(x, y)
        shader.setLocalMatrix(haloMatrix)
        paint.shader = shader
        val previousAlpha = paint.alpha
        paint.alpha = (previousAlpha * .42f * (progress / .12f).coerceAtMost(1f) * (1f - progress * progress)).toInt()
        canvas.drawRect(0f, 0f, width, height, paint)
        paint.alpha = previousAlpha
    }

    fun setStack(clear: List<GenreLeaf>, artwork: List<GenreLeaf>) {
        if (panes == clear && posters == artwork) return
        panes = clear
        posters = artwork
        updateClearLayers()
        invalidateSelf()
    }

    fun setClearOpacity(opacity: Float) {
        if (clearOpacity == opacity) return
        clearOpacity = opacity
        invalidateSelf()
    }

    private fun updateShader() {
        if (bounds.isEmpty) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        surface.rewind()
        surface.addRoundRect(RectF(0f, 0f, width, height), radius, radius, Path.Direction.CW)
        scene = backdrop(width, height)
        refracted = optics.shader(width, height, radius, scene, lightAngleDegrees, highlightsEnabled = false)
        updateClearLayers()
    }

    private fun updateClearLayers() {
        if (bounds.isEmpty) return
        val posterMask = Path().apply { posters.forEach { addPath(it.outline(clearRadius)) } }
        clearLayers = panes.mapIndexedNotNull { index, pane ->
            val inverse = Matrix()
            if (!pane.toCard.invert(inverse)) return@mapIndexedNotNull null
            val source = backdrop(bounds.width().toFloat(), bounds.height().toFloat()).apply { setLocalMatrix(inverse) }
            // A faded poster mixes against the base color, so the rear leaf cannot shine through it.
            val edge = pane.outline(clearRadius).apply { op(posterMask, Path.Op.DIFFERENCE) }
            val lens = clearOptics[index].shader(pane.width, pane.height, clearRadius, source, pane.lightAngle,
                highlightsEnabled = false, edgeShadeStrength = .40f)
            ClearLayer(pane, edge, source, lens)
        }
    }

    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        canvas.clipPath(surface)
        val baseShader = if (canvas.isHardwareAccelerated) refracted ?: scene else scene
        val previousAlpha = paint.alpha
        val base = canvas.save()
        clearLayers.forEach { canvas.clipOutPath(it.clip) }
        paint.shader = baseShader
        if (paint.shader != null) canvas.drawRoundRect(0f, 0f, width, height, radius, radius, paint)
        canvas.restoreToCount(base)
        // Each clear pane supplies the transmitted scene once instead of adding a second tint over it.
        clearLayers.forEachIndexed { index, layer ->
            val leaf = canvas.save()
            canvas.clipPath(layer.clip)
            for (next in index + 1 until clearLayers.size) canvas.clipOutPath(clearLayers[next].clip)
            if (clearOpacity < 1f && baseShader != null) {
                paint.shader = baseShader
                paint.alpha = (previousAlpha * (1f - clearOpacity)).toInt()
                canvas.drawRect(0f, 0f, width, height, paint)
            }
            canvas.concat(layer.pane.toCard)
            paint.shader = if (canvas.isHardwareAccelerated) layer.lens ?: layer.scene else layer.scene
            paint.alpha = (previousAlpha * clearOpacity).toInt()
            canvas.drawRoundRect(0f, 0f, layer.pane.width, layer.pane.height, clearRadius, clearRadius, paint)
            canvas.restoreToCount(leaf)
        }
        paint.alpha = previousAlpha
        drawHalo(canvas, width, height)
        canvas.restoreToCount(save)
    }

    override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, radius)
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Required by Drawable")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
