package com.snaix.pikpak.library.metadata

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import android.widget.ImageView
import androidx.appcompat.widget.AppCompatImageView
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.library.cache.LibraryArtworkStore
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.ui.GalleryZoom
import com.snaix.pikpak.library.metatube.MetaTubeCandidate
import com.snaix.pikpak.library.metatube.MetaTubeClient
import com.snaix.pikpak.library.metatube.MetaTubeConfigStore
import com.snaix.pikpak.library.theporndb.ThePornDbArtwork
import com.snaix.pikpak.library.theporndb.ThePornDbConfigStore
import com.snaix.pikpak.settings.adultMetadataEnabled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal sealed interface AdultPoster {
    val owner: String
    val configuration: Int
}

internal data class MetaTubePoster(
    override val owner: String,
    val movie: MetaTubeCandidate,
    override val configuration: Int,
    val still: String? = null,
) : AdultPoster

internal data class ThePornDbPoster(
    override val owner: String,
    val id: String,
    val url: String,
    override val configuration: Int,
) : AdultPoster

internal fun MetaTubePoster.cacheKey(endpoint: android.net.Uri): String {
    val base = "metatube/$endpoint/${movie.provider}/${movie.id}"
    return still?.let { "$base/still/${digestKey(it)}" } ?: base
}
internal val ThePornDbPoster.cacheKey get() = "theporndb/$id/$url"

internal object AdultArtwork {
    private val network = Semaphore(2)
    private val images = object : LruCache<AdultPoster, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: AdultPoster, value: Bitmap) = value.allocationByteCount
    }
    private var generation = 0

    fun clear() = synchronized(images) {
        generation++
        images.evictAll()
    }

    private suspend fun loadCover(context: Context, poster: AdultPoster, key: String, fetch: () -> ByteArray?) =
        kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
            LibraryArtworkStore(context.applicationContext, poster.owner).load(key, ::decodeAdultPoster, fetch)
        }

    fun current(context: Context, poster: AdultPoster): Boolean {
        val configuration = when (poster) {
            is MetaTubePoster -> MetaTubeConfigStore.revision.value
            is ThePornDbPoster -> ThePornDbConfigStore.revision.value
        }
        val model = (context.applicationContext as? DroidApplication)?.activeCloudModel
        return adultMetadataEnabled(context) && poster.configuration == configuration &&
            context.appPrivacy?.state?.value?.locked != true &&
            (model == null || model.driveActivityOwner() == poster.owner)
    }

    suspend fun load(context: Context, poster: AdultPoster): Bitmap? {
        val privacy = context.appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = epoch == privacy?.accessEpoch && AdultArtwork.current(context, poster)
        if (!current()) return null
        val start = synchronized(images) {
            images.get(poster)?.let { return it }
            generation
        }
        val bitmap = network.withPermit {
            if (!current()) return@withPermit null
            when (poster) {
                is MetaTubePoster -> {
                    val connection = withContext(Dispatchers.IO) { MetaTubeConfigStore(context.applicationContext).readActive() }
                        ?: return@withPermit null
                    if (!current()) return@withPermit null
                    val movie = poster.movie
                    loadCover(context, poster, poster.cacheKey(connection.endpoint)) {
                        val client = MetaTubeClient(connection)
                        poster.still?.let { client.stillBytes(movie, it) } ?: client.coverBytes(movie)
                    }
                }
                is ThePornDbPoster -> loadCover(context, poster, poster.cacheKey) {
                    ThePornDbArtwork.download(poster)
                }
            }
        } ?: return null
        return synchronized(images) {
            bitmap.takeIf { start == generation && current() }?.also { images.put(poster, it) }
        }
    }
}

internal fun decodeAdultPoster(bytes: ByteArray): Bitmap? = decodeAdultPoster(bytes, 1000)

internal fun decodeAdultPoster(bytes: ByteArray, target: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth !in 1..4096 || options.outHeight !in 1..6144) return null
    val sample = Integer.highestOneBit(maxOf(options.outWidth, options.outHeight) / target).coerceAtLeast(1)
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

internal class AdultPosterView(
    context: Context,
    private val scope: CoroutineScope,
    gallery: Boolean = false,
) : AppCompatImageView(context) {
    private val zoom = if (gallery) GalleryZoom(this) else null
    private var source: AdultPoster? = null
    private var request: Job? = null
    private var privacyWatch: Job? = null
    private var failedAt: Long? = null

    init {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(poster: AdultPoster?) {
        if (source != poster) {
            source = poster
            reset()
            watchPrivacy()
        } else if (poster != null && !AdultArtwork.current(context, poster)) {
            reset()
        }
        load()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        watchPrivacy()
        load()
    }

    override fun onDetachedFromWindow() {
        privacyWatch?.cancel()
        privacyWatch = null
        reset()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        zoom?.applyMatrix()
    }

    private fun reset() {
        zoom?.reset()
        request?.cancel()
        request = null
        failedAt = null
        setImageDrawable(null)
    }

    private fun watchPrivacy() {
        if (source == null) {
            privacyWatch?.cancel()
            privacyWatch = null
            return
        }
        val privacy = context.appPrivacy ?: return
        if (!isAttachedToWindow || privacyWatch?.isActive == true) return
        privacyWatch = scope.launch {
            privacy.state.collect { if (it.locked) reset() else load() }
        }
    }

    private fun load() {
        val poster = source ?: return
        if (!isAttachedToWindow || request?.isActive == true || drawable != null ||
            !AdultArtwork.current(context, poster) ||
            failedAt?.let { SystemClock.elapsedRealtime() - it < 30_000L } == true) return
        val epoch = context.appPrivacy?.accessEpoch
        request = scope.launch {
            com.snaix.pikpak.library.ui.deferFlingArtwork(this@AdultPosterView)
            val bitmap = try {
                AdultArtwork.load(context, poster)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (!isAttachedToWindow || source != poster || epoch != context.appPrivacy?.accessEpoch ||
                !AdultArtwork.current(context, poster)) return@launch
            if (bitmap == null) {
                failedAt = SystemClock.elapsedRealtime()
                if (zoom != null) setImageResource(android.R.drawable.ic_menu_report_image)
            } else {
                setImageBitmap(bitmap)
                zoom?.reset()
            }
        }
    }
}
