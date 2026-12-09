package com.snaix.pikpak

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import android.widget.ImageView
import androidx.appcompat.widget.AppCompatImageView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class MetaTubePoster(val owner: String, val movie: MetaTubeCandidate, val configuration: Int)

internal object MetaTubeArtwork {
    private val network = Semaphore(2)
    private val images = object : LruCache<MetaTubePoster, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: MetaTubePoster, value: Bitmap) = value.allocationByteCount
    }
    private var generation = 0

    fun clear() = synchronized(images) {
        generation++
        images.evictAll()
    }

    suspend fun load(context: Context, poster: MetaTubePoster): Bitmap? {
        val privacy = context.appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = adultMetadataEnabled(context) && poster.configuration == MetaTubeConfigStore.revision.value &&
            epoch == privacy?.accessEpoch && privacy?.state?.value?.locked != true
        if (!current()) return null
        val start = synchronized(images) {
            images.get(poster)?.let { return it }
            generation
        }
        val bitmap = network.withPermit {
            if (!current()) return@withPermit null
            val connection = withContext(Dispatchers.IO) { MetaTubeConfigStore(context.applicationContext).read() }
                ?: return@withPermit null
            if (!current()) return@withPermit null
            MetaTubeClient(connection).cover(poster.movie)
        } ?: return null
        return synchronized(images) {
            bitmap.takeIf { start == generation && current() }?.also { images.put(poster, it) }
        }
    }
}

internal class MetaTubePosterView(context: Context, private val scope: CoroutineScope) : AppCompatImageView(context) {
    private var source: MetaTubePoster? = null
    private var request: Job? = null
    private var privacyWatch: Job? = null
    private var failedAt: Long? = null

    init {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(poster: MetaTubePoster?) {
        if (source != poster) {
            source = poster
            reset()
            watchPrivacy()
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

    private fun reset() {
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
            context.appPrivacy?.state?.value?.locked == true ||
            failedAt?.let { SystemClock.elapsedRealtime() - it < 30_000L } == true) return
        request = scope.launch {
            val bitmap = try {
                MetaTubeArtwork.load(context, poster)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (!isAttachedToWindow || source != poster) return@launch
            if (bitmap == null) failedAt = SystemClock.elapsedRealtime() else setImageBitmap(bitmap)
        }
    }
}
