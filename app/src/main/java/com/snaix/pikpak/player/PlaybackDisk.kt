package com.snaix.pikpak.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.player.PlaybackSource
import java.io.File

/** A shared capacity limit with separate keys for each account, file and rendition. */
@OptIn(UnstableApi::class)
internal class PlaybackDisk(context: Context, capacity: Long = 128L shl 20, name: String = "playback-v1") {
    private val cache by lazy {
        SimpleCache(File(context.cacheDir, name), LeastRecentlyUsedCacheEvictor(capacity), StandaloneDatabaseProvider(context))
    }
    private val privateCache by lazy {
        object : Cache by cache {
            override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
                // Never persist the signed redirect URL. A miss uses the current source's link.
                cache.applyContentMetadataMutations(key, mutations.remove(ContentMetadata.KEY_REDIRECTED_URI))
            }
        }
    }
    private val inUse = mutableMapOf<String, Int>()
    private val deferredClear = mutableSetOf<String>()
    private val lock = Any()

    fun source(
        media: PlaybackCacheMedia,
        uri: Uri,
        upstream: DataSource.Factory,
        cached: () -> Unit,
    ): DataSource.Factory = DataSource.Factory {
        object : DataSource {
            private var delegate: DataSource? = null
            private val listeners = mutableListOf<TransferListener>()
            private var leased = false

            override fun addTransferListener(listener: TransferListener) {
                listeners += listener
                delegate?.addTransferListener(listener)
            }
            override fun getUri() = delegate?.uri
            override fun getResponseHeaders() = delegate?.responseHeaders.orEmpty()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                checkNotNull(delegate).read(buffer, offset, length)

            override fun open(dataSpec: DataSpec): Long {
                leased = dataSpec.uri == uri && claim(media.prefix)
                val target = if (leased) runCatching {
                    CacheDataSource.Factory()
                        .setCache(privateCache)
                        .setCacheKeyFactory { media.key }
                        .setUpstreamDataSourceFactory(upstream)
                        .setCacheWriteDataSinkFactory { CacheDataSink(privateCache, 2L shl 20) }
                        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                        .setCacheReadDataSourceFactory {
                            FileDataSource().apply {
                                addTransferListener(object : TransferListener {
                                    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                                    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                                    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                                        if (bytesTransferred > 0) cached()
                                    }
                                    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                                })
                            }
                        }.createDataSource()
                }.getOrNull() else null
                val active = target ?: upstream.createDataSource()
                delegate = active
                listeners.forEach(active::addTransferListener)
                return try {
                    val request = if (target == null) dataSpec else dataSpec.buildUpon()
                        .setFlags(dataSpec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build()
                    active.open(request)
                } catch (error: Exception) {
                    close()
                    throw error
                }
            }

            override fun close() {
                try {
                    delegate?.close()
                } finally {
                    delegate = null
                    if (leased) {
                        leased = false
                        idle(media.prefix)
                    }
                }
            }
        }
    }

    fun clear(owner: String, fileId: String): Boolean = synchronized(lock) {
        val prefix = PlaybackCacheMedia.prefix(owner, fileId)
        if (inUse.keys.any { it.startsWith(prefix) }) return false
        remove(prefix)
        true
    }

    fun forget(owner: String) = synchronized(lock) {
        val prefix = PlaybackCacheMedia.prefix(owner)
        if (inUse.keys.any { it.startsWith(prefix) }) deferredClear += prefix
        else remove(prefix)
    }

    private fun claim(prefix: String): Boolean = synchronized(lock) {
        if (deferredClear.any(prefix::startsWith)) return false
        inUse[prefix] = (inUse[prefix] ?: 0) + 1
        true
    }

    private fun idle(prefix: String) = synchronized(lock) {
        val left = (inUse[prefix] ?: 1) - 1
        if (left > 0) inUse[prefix] = left else inUse.remove(prefix)
        val complete = deferredClear.filter { scope -> inUse.keys.none { it.startsWith(scope) } }
        for (scope in complete) {
            remove(scope)
            deferredClear.remove(scope)
        }
    }

    private fun remove(prefix: String) {
        cache.keys.filter { it.startsWith(prefix) }.forEach(cache::removeResource)
    }
}

internal data class PlaybackCacheMedia(val prefix: String, val key: String) {
    companion object {
        fun prefix(owner: String) = digestKey("playback-owner", owner) + "/"
        fun prefix(owner: String, file: String) = prefix(owner) + digestKey(file) + "/"
        fun from(owner: String?, file: String, source: PlaybackSource, revision: String): PlaybackCacheMedia? {
            if (owner.isNullOrBlank() || file.isEmpty() || (source.mediaId == null && source.isOriginal != true)) return null
            val prefix = prefix(owner, file)
            val uri = source.uri
            val item = digestKey(revision, source.mediaId.orEmpty(), source.isOriginal.toString(),
                uri.encodedAuthority.orEmpty(), uri.encodedPath.orEmpty())
            return PlaybackCacheMedia(prefix, prefix + item)
        }
    }
}
