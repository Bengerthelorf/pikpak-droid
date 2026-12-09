package com.snaix.pikpak

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

internal const val TMDB_LIBRARY_LOOKUPS = 6
internal const val METATUBE_LIBRARY_DEFAULT_LOOKUPS = 6
internal const val METATUBE_LIBRARY_CONCURRENCY = "metatube_library_concurrency"
internal val metaTubeLibraryConcurrencyOptions = listOf(3, METATUBE_LIBRARY_DEFAULT_LOOKUPS, 8, 12, 16)

internal fun metaTubeLibraryLookups(context: Context): Int =
    context.appearancePreferences().getString(METATUBE_LIBRARY_CONCURRENCY, null)
        ?.toIntOrNull()?.takeIf { it in metaTubeLibraryConcurrencyOptions } ?: METATUBE_LIBRARY_DEFAULT_LOOKUPS

// Metadata scans run on the model's main dispatcher. Only network and storage calls switch dispatchers.
internal class LibraryMetadataRequests(
    metaTubeParallelism: Int = METATUBE_LIBRARY_DEFAULT_LOOKUPS,
    private val current: () -> Boolean,
) {
    private val tmdb = Semaphore(TMDB_LIBRARY_LOOKUPS)
    private val metaTube = Semaphore(metaTubeParallelism)
    private val thePornDb = Semaphore(1)
    private val unavailable = mutableSetOf<LibraryMetadataProvider>()
    private var metaTubeFailures = 0
    private var retryMetaTubeAt = 0L
    private var hadTransientFailure = false
    val hasUnavailableProvider get() = unavailable.isNotEmpty() || hadTransientFailure
    fun isUnavailable(provider: LibraryMetadataProvider) = provider in unavailable ||
        provider == LibraryMetadataProvider.MetaTube && android.os.SystemClock.elapsedRealtime() < retryMetaTubeAt

    suspend fun <T> read(provider: LibraryMetadataProvider, request: suspend () -> T): T? {
        val limit = when (provider) {
            LibraryMetadataProvider.Tmdb -> tmdb
            LibraryMetadataProvider.MetaTube -> metaTube
            LibraryMetadataProvider.ThePornDb -> thePornDb
            else -> return null
        }
        if (isUnavailable(provider)) return null
        return limit.withPermit {
            if (!current() || isUnavailable(provider)) return@withPermit null
            try {
                request().also {
                    if (provider == LibraryMetadataProvider.MetaTube) metaTubeFailures = 0
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // A single upstream movie can fail while the rest of the self-hosted catalog works.
                if (provider == LibraryMetadataProvider.MetaTube &&
                    (error is IOException || error is MetaTubeFailure && error.status >= 500)) {
                    hadTransientFailure = true
                    if (++metaTubeFailures >= 3) {
                        retryMetaTubeAt = android.os.SystemClock.elapsedRealtime() + 15_000L
                        metaTubeFailures = 0
                    }
                } else if (providerUnavailable(error)) unavailable.add(provider)
                null
            }
        }
    }

    private fun providerUnavailable(error: Exception): Boolean {
        val status = when (error) {
            is TmdbFailure -> error.status
            is MetaTubeFailure -> error.status
            is ThePornDbFailure -> error.status
            else -> return error is IOException
        }
        return status == 401 || status == 403 || status == 429 || status >= 500
    }
}

internal class LibraryMetadataMemo<K, V>(private val scope: CoroutineScope) {
    private val lookups = mutableMapOf<K, Deferred<V>>()

    suspend fun get(key: K, load: suspend () -> V): V =
        lookups.getOrPut(key) { scope.async(start = CoroutineStart.LAZY) { load() } }.await()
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
