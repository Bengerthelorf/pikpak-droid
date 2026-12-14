package com.snaix.pikpak.library.tmdb

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import android.widget.ImageView
import androidx.appcompat.widget.AppCompatImageView
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.library.cache.LibraryArtworkStore
import com.snaix.pikpak.library.ui.GalleryZoom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal data class TmdbPoster(val owner: String, val path: String, val client: TmdbClient, val type: TmdbArt = TmdbArt.Poster)

internal object TmdbArtwork {
    private val dispatcher = Dispatchers.IO.limitedParallelism(3)
    private val images = object : LruCache<Pair<TmdbPoster, Int>, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Pair<TmdbPoster, Int>, value: Bitmap) = value.allocationByteCount
    }
    private var generation = 0

    fun clear() = synchronized(images) {
        generation++
        images.evictAll()
    }

    fun cached(poster: TmdbPoster): Bitmap? = synchronized(images) {
        poster.type.widths.asReversed().firstNotNullOfOrNull { size -> images.get(poster to size) }
    }

    fun cached(owner: String, path: String, type: TmdbArt): Bitmap? = synchronized(images) {
        images.snapshot().entries.filter { (key, _) ->
            key.first.owner == owner && key.first.path == path && key.first.type == type
        }.maxByOrNull { (key, _) -> key.second }?.value
    }

    // Keep original bytes on disk. Only the visible gallery pages retain full-size bitmaps.
    suspend fun original(context: Context, poster: TmdbPoster): Bitmap? {
        val path = tmdbImagePath(poster.path) ?: return null
        return runInterruptible(dispatcher) {
            LibraryArtworkStore(context.applicationContext, poster.owner).load("tmdb/original/$path", decode = { bytes ->
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                val w = options.outWidth
                val h = options.outHeight
                if (w !in 1..32768 || h !in 1..32768) return@load null
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                // Bound both texture dimensions and memory when several pages are attached.
                while (maxOf(w, h) / options.inSampleSize > 4096 ||
                    (w / options.inSampleSize).toLong() * (h / options.inSampleSize) > 8_388_608L) {
                    options.inSampleSize *= 2
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }) { poster.client.originalArtwork(path) }
        }
    }

    suspend fun load(context: Context, poster: TmdbPoster, width: Int): Pair<Bitmap, Boolean>? {
        val path = tmdbImagePath(poster.path) ?: return null
        val size = poster.type.widths.firstOrNull { it >= width } ?: poster.type.widths.last()
        val key = poster to size
        val epoch = synchronized(images) {
            images.get(key)?.let { return it to false }
            generation
        }
        val result = runInterruptible(dispatcher) {
            val disk = LibraryArtworkStore(context.applicationContext, poster.owner)
            disk.load("tmdb/$size/$path", decode = { bytes ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth in 1..1280 && bounds.outHeight in 1..1536)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
            }) { poster.client.artwork(path, size, poster.type) }
        } ?: return null
        return synchronized(images) {
            if (generation != epoch) null else result.also { images.put(key, it) } to true
        }
    }
}

internal class TmdbPosterView(context: Context, private val scope: CoroutineScope,
    private val fitPoster: Boolean = false, gallery: Boolean = false,
    private val topAlignedPortrait: Boolean = false,
    private val softenArtwork: Boolean = false,
    private val onLoadStarted: (() -> Unit)? = null,
    private val onLoadFailed: (() -> Unit)? = null,
    private val onArtwork: ((TmdbPoster?, Bitmap?) -> Unit)? = null,
) : AppCompatImageView(context) {
    private val zoom = if (gallery) GalleryZoom(this) else null
    private var sources = emptyList<TmdbPoster>()
    private var knownWidth = 0
    private var failedAt: Long? = null
    private var request: Job? = null
    private var privacyWatch: Job? = null
    internal var renderedPoster: TmdbPoster? = null
        private set

    init {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(poster: TmdbPoster?, fallback: TmdbPoster? = null) {
        val next = listOfNotNull(poster, fallback)
        if (next != sources) {
            zoom?.reset()
            request?.cancel()
            request = null
            sources = next
            failedAt = null
            renderedPoster = null
            animate().cancel()
            alpha = 1f
            setImageDrawable(null)
        }
        watchPrivacy()
        loadIfVisible()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        watchPrivacy()
        loadIfVisible()
    }

    override fun onDetachedFromWindow() {
        request?.cancel()
        request = null
        privacyWatch?.cancel()
        privacyWatch = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        zoom?.applyMatrix() ?: renderedPoster?.let { positionArtwork(it.type) }
        if (w != knownWidth) {
            knownWidth = w
            failedAt = null
            request?.cancel()
            request = null
            renderedPoster = null
            loadIfVisible()
        }
    }

    private fun loadIfVisible() {
        val expected = sources
        val privacy = context.appPrivacy
        if (expected.isEmpty() || !isAttachedToWindow || knownWidth <= 0 || renderedPoster != null ||
            privacy?.state?.value?.locked == true || request?.isActive == true ||
            failedAt?.let { SystemClock.elapsedRealtime() - it < 30_000L } == true) return
        val width = knownWidth
        val epoch = privacy?.accessEpoch
        if (topAlignedPortrait || zoom != null) {
            // Reuse the image from the wall at its available size while the full-size image loads.
            expected.firstNotNullOfOrNull { poster -> TmdbArtwork.cached(poster)?.let { poster to it } }?.let { (poster, bitmap) ->
                showPoster(bitmap)
                positionArtwork(poster.type)
                onArtwork?.invoke(poster, bitmap)
            }
        }
        if (drawable == null) onLoadStarted?.invoke()
        request = scope.launch {
            if (zoom == null && !topAlignedPortrait && TmdbArtwork.cached(expected.first()) == null)
                com.snaix.pikpak.library.ui.deferFlingArtwork(this@TmdbPosterView)
            for (poster in expected) {
                val full = if (zoom != null) try {
                    TmdbArtwork.original(context, poster)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                } else null
                val (bitmap, fresh) = if (full != null) full to false else try {
                    TmdbArtwork.load(context, poster, width)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                } ?: continue
                if (!isAttachedToWindow || sources != expected || width != knownWidth ||
                    epoch != privacy?.accessEpoch || privacy?.state?.value?.locked == true) return@launch
                showPoster(bitmap)
                positionArtwork(poster.type)
                renderedPoster = poster
                onArtwork?.invoke(poster, bitmap)
                if (fresh && (fitPoster || poster.type == TmdbArt.Still) && ValueAnimator.areAnimatorsEnabled()) {
                    alpha = 0f
                    animate().alpha(1f).setDuration(200).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                }
                return@launch
            }
            if (!isAttachedToWindow || sources != expected || width != knownWidth ||
                epoch != privacy?.accessEpoch || privacy?.state?.value?.locked == true) return@launch
            failedAt = SystemClock.elapsedRealtime()
            onLoadFailed?.invoke()
        }
    }

    private fun showPoster(bitmap: Bitmap) {
        if (!softenArtwork || Build.VERSION.SDK_INT >= 31) {
            setImageBitmap(bitmap)
            return
        }
        val scale = 20f / maxOf(bitmap.width, bitmap.height)
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val sample = Bitmap.createScaledBitmap(bitmap, width, height, true)
        setImageBitmap(Bitmap.createScaledBitmap(sample, width * 4, height * 4, true))
        if (sample !== bitmap) sample.recycle()
    }

    private fun positionArtwork(type: TmdbArt) {
        if (zoom != null) return zoom.applyMatrix()
        val portrait = type == TmdbArt.Poster
        scaleType = when {
            fitPoster && portrait -> ImageView.ScaleType.FIT_CENTER
            topAlignedPortrait && portrait -> ImageView.ScaleType.MATRIX
            else -> ImageView.ScaleType.CENTER_CROP
        }
        if (scaleType != ImageView.ScaleType.MATRIX) return
        val art = drawable ?: return
        val contentWidth = width - paddingLeft - paddingRight
        val contentHeight = height - paddingTop - paddingBottom
        if (art.intrinsicWidth <= 0 || art.intrinsicHeight <= 0 || contentWidth <= 0 || contentHeight <= 0) return
        val scale = maxOf(contentWidth.toFloat() / art.intrinsicWidth, contentHeight.toFloat() / art.intrinsicHeight)
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate((contentWidth - art.intrinsicWidth * scale) / 2f, 0f)
        }
    }

    private fun watchPrivacy() {
        if (sources.isEmpty()) {
            privacyWatch?.cancel()
            privacyWatch = null
            return
        }
        val privacy = context.appPrivacy ?: return
        if (!isAttachedToWindow || privacyWatch?.isActive == true) return
        privacyWatch = scope.launch {
            privacy.state.collect { state ->
                if (state.locked) {
                    request?.cancel()
                    request = null
                    renderedPoster = null
                    failedAt = null
                    animate().cancel()
                    alpha = 1f
                    setImageDrawable(null)
                    onArtwork?.invoke(null, null)
                } else loadIfVisible()
            }
        }
    }
}
