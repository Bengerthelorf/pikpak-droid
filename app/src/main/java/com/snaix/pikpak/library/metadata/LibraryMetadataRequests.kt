package com.snaix.pikpak.library.metadata

import android.content.Context
import android.os.SystemClock
import com.snaix.pikpak.R
import com.snaix.pikpak.library.metatube.DeviceSource
import com.snaix.pikpak.library.metatube.MetaTubeFailure
import com.snaix.pikpak.library.theporndb.ThePornDbFailure
import com.snaix.pikpak.library.tmdb.TmdbFailure
import com.snaix.pikpak.library.metatube.SourceCatalog
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

internal const val TMDB_LIBRARY_LOOKUPS = 6
internal const val METATUBE_LIBRARY_DEFAULT_LOOKUPS = 6
internal const val METATUBE_LIBRARY_CONCURRENCY = "metatube_library_concurrency"
internal val metaTubeLibraryConcurrencyOptions = listOf(3, METATUBE_LIBRARY_DEFAULT_LOOKUPS, 8, 12, 16)

internal fun metaTubeLibraryLookups(context: Context): Int =
    SourceCatalog.preferences(context).getString(METATUBE_LIBRARY_CONCURRENCY, null)
        ?.toIntOrNull()?.takeIf { it in metaTubeLibraryConcurrencyOptions } ?: METATUBE_LIBRARY_DEFAULT_LOOKUPS

// Metadata scans run on the model's main dispatcher. Only network and storage calls switch dispatchers.
internal class LibraryMetadataRequests(
    private val metaTubeParallelism: Int = METATUBE_LIBRARY_DEFAULT_LOOKUPS,
    private val current: () -> Boolean,
) {
    private val tmdb = Semaphore(TMDB_LIBRARY_LOOKUPS)
    private val metaTube = Semaphore(metaTubeParallelism)
    private val siteLimits = mutableMapOf<DeviceSource, Semaphore>()
    private val thePornDb = Semaphore(1)
    // Only site-wide challenges or long throttles suppress a site for this batch.
    // Empty results and failures for a particular title never suppress other lookups.
    private val blocked = mutableSetOf<Pair<LibraryMetadataProvider, DeviceSource?>>()
    private val notBefore = mutableMapOf<Pair<LibraryMetadataProvider, DeviceSource?>, Long>()

    suspend fun <T> read(provider: LibraryMetadataProvider, request: suspend () -> T?): T? =
        lookup(provider, request = request).value

    suspend fun <T> lookup(provider: LibraryMetadataProvider, request: suspend () -> T?): LibraryLookup<T> =
        firstMatch(provider, listOf(null), distribute = false) { request() }

    // Workers run on the model dispatcher. Reserve one free lane before suspending for I/O.
    // Wake waiters on any release so a slow site cannot own the queue for a faster one.
    private val capacity = MutableStateFlow(0L)
    private var lastSite: DeviceSource? = null

    suspend fun <T> firstMatch(
        provider: LibraryMetadataProvider, sites: List<DeviceSource?>, distribute: Boolean = false,
        request: suspend (DeviceSource?) -> T?,
    ): LibraryLookup<T> {
        val shared = when (provider) {
            LibraryMetadataProvider.Tmdb -> tmdb
            LibraryMetadataProvider.MetaTube -> metaTube
            LibraryMetadataProvider.ThePornDb -> thePornDb
            else -> return LibraryLookup(null)
        }
        fun lanes(site: DeviceSource?) = if (distribute && site != null) siteLimits.getOrPut(site) { Semaphore(metaTubeParallelism) } else shared
        val pending = sites.associateWith { 0 }.toMutableMap()
        val retryAt = mutableMapOf<DeviceSource?, Long>()
        fun readyAt(site: DeviceSource?) = maxOf(retryAt[site] ?: 0L, notBefore[provider to site] ?: 0L)
        var failed = false
        while (current() && pending.isNotEmpty()) {
            if (pending.keys.removeAll { provider to it in blocked }) failed = true
            if (pending.isEmpty()) break
            val now = SystemClock.elapsedRealtime()
            val ready = pending.keys.filter { readyAt(it) <= now }
            if (ready.isEmpty()) {
                delay(pending.keys.minOf(::readyAt) - now)
                continue
            }
            // Try unvisited sites before retries. A null site is the remote fallback.
            val attempts = ready.minOf(pending::getValue)
            val candidates = ready.filter { pending[it] == attempts }
            val local = candidates.filterNotNull()
            val version = capacity.value
            val site = if (distribute && local.isNotEmpty()) {
                val start = (sites.indexOf(lastSite) + 1) % sites.size
                local.filter { lanes(it).availablePermits > 0 }
                    .minByOrNull { (sites.indexOf(it) - start + sites.size) % sites.size }
            } else candidates.first()
            if ((distribute && local.isNotEmpty() && site == null) || !lanes(site).tryAcquire()) {
                capacity.first { it != version }
                continue
            }
            if (distribute && site != null) lastSite = site
            try {
                val match = request(site)
                if (match != null) return LibraryLookup(match)
                pending.remove(site)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val status = when (error) {
                    is TmdbFailure -> error.status
                    is MetaTubeFailure -> error.status
                    is ThePornDbFailure -> error.status
                    else -> null
                }
                // Never stall a whole library behind a challenge or a long Retry-After.
                if (status == 401 || status == 403 || (error is MetaTubeFailure && (error.region || error.verification)))
                    blocked += provider to site
                if (status == 429) {
                    val seconds = when (error) {
                        is TmdbFailure -> error.retryAfterSeconds
                        is ThePornDbFailure -> error.retryAfterSeconds
                        is MetaTubeFailure -> error.retryAfterSeconds
                        else -> null
                    } ?: 60L
                    if (seconds > 5L) blocked += provider to site
                    val until = SystemClock.elapsedRealtime() + seconds.coerceIn(1L, 86400L) * 1000L
                    notBefore[provider to site] = maxOf(notBefore[provider to site] ?: 0L, until)
                }
                val transient = if (status == null) error is IOException
                    else status == 408 || status == 429 || status >= 500
                if (transient && attempts < 3) {
                    pending[site] = attempts + 1
                    retryAt[site] = SystemClock.elapsedRealtime() + (400L shl attempts)
                } else {
                    pending.remove(site)
                    if (status != 404) failed = true
                }
            } finally {
                lanes(site).release()
                capacity.value++
            }
        }
        return LibraryLookup(null, failed || pending.isNotEmpty())
    }
}

internal data class LibraryLookup<out T>(val value: T?, val failed: Boolean = false)

internal class LibraryMetadataMemo<K, V>(private val scope: CoroutineScope) {
    private val lookups = mutableMapOf<K, Deferred<V>>()

    suspend fun get(key: K, load: suspend () -> V): V {
        val task = lookups.getOrPut(key) { scope.async(start = CoroutineStart.LAZY) { load() } }
        val result = task.await()
        if (result is LibraryLookup<*> && result.failed) lookups.remove(key, task)
        return result
    }
}

/** Bounded workers perform lookups. A single collector publishes completed results. */
internal fun <W, R> List<W>.metadataResults(
    parallelism: Int,
    current: () -> Boolean,
    lookup: suspend (W) -> R,
) = channelFlow {
    val remaining = iterator()
    repeat(minOf(size, parallelism)) {
        launch {
            while (current() && remaining.hasNext()) send(lookup(remaining.next()))
        }
    }
}.buffer(0)
