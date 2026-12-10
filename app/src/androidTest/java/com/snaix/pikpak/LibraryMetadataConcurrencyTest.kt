package com.snaix.pikpak

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryMetadataConcurrencyTest {
    @Test fun orderedFallbackRecoversOnNextItemAndStopsAtFirstMatch() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        val sites = DeviceSource.entries
        val calls = mutableListOf<DeviceSource?>()
        repeat(2) { item ->
            val result = requests.firstMatch(LibraryMetadataProvider.MetaTube, sites) { site ->
                calls += site
                if (item == 0 && site == DeviceSource.Jav321) throw MetaTubeFailure(503)
                site
            }
            assertEquals(if (item == 0) DeviceSource.JavBus else DeviceSource.Jav321, result.value)
        }
        assertEquals(listOf(DeviceSource.Jav321, DeviceSource.JavBus, DeviceSource.Jav321), calls)
    }

    @Test fun rateLimitedSiteFallsBackAndAutomaticallyRejoins() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        val sites = DeviceSource.entries
        var probes = 0
        suspend fun lookup() = requests.firstMatch(LibraryMetadataProvider.MetaTube, sites) { site ->
            if (site == DeviceSource.Jav321 && ++probes == 1) throw MetaTubeFailure(429, retryAfterSeconds = 1)
            site
        }.value
        assertEquals(DeviceSource.JavBus, lookup())
        assertEquals(DeviceSource.JavBus, lookup())
        assertEquals(1, probes)
        delay(1100)
        assertEquals(DeviceSource.Jav321, lookup())
    }

    @Test fun distributesSeparateMoviesAcrossThreeSixLaneSites() = runBlocking {
        val requests = LibraryMetadataRequests(6) { true }
        val active = mutableSetOf<Int>()
        val counts = mutableMapOf<DeviceSource?, Int>()
        val full = CompletableDeferred<Unit>()
        val results = async {
            (1..36).toList().metadataResults(24, { true }) { movie ->
                requests.firstMatch(LibraryMetadataProvider.MetaTube, DeviceSource.entries, distribute = true) { site ->
                    assertTrue(active.add(movie))
                    counts[site] = counts.getOrDefault(site, 0) + 1
                    assertTrue(counts.getValue(site) <= 6)
                    if (active.size == 18) {
                        assertEquals(DeviceSource.entries.associateWith { 6 }, counts)
                        full.complete(Unit)
                    }
                    full.await()
                    counts[site] = counts.getValue(site) - 1
                    active.remove(movie)
                    movie
                }.value
            }.toList()
        }
        assertEquals((1..36).toSet(), withTimeout(3000) { results.await() }.toSet())
    }

    @Test fun distributedFallbackIsSequentialAndRecoveredSiteGetsNewWork() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        val calls = mutableListOf<DeviceSource?>()
        repeat(3) {
            val result = requests.firstMatch(LibraryMetadataProvider.MetaTube, DeviceSource.entries, distribute = true) { site ->
                calls += site
                if (calls.size == 1) throw MetaTubeFailure(403)
                site
            }
            assertFalse(result.failed)
        }
        assertEquals(DeviceSource.entries + DeviceSource.Jav321, calls)
    }

    @Test fun aFailedItemNeverDisablesTheNextLookup() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        for (provider in listOf(LibraryMetadataProvider.Tmdb, LibraryMetadataProvider.MetaTube, LibraryMetadataProvider.ThePornDb)) {
            var attempts = 0
            val result = requests.lookup<String>(provider) {
                attempts++
                throw java.io.IOException("temporary")
            }
            assertTrue(result.failed)
            assertEquals(4, attempts)
            assertNull(requests.read<String>(provider) { throw MetaTubeFailure(403, site = true) })
            assertEquals("next", requests.read(provider) { "next" })
        }
    }

    @Test fun retryCanRecoverAndEmptyResultsAreNotRetried() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        var attempts = 0
        val result = requests.lookup(LibraryMetadataProvider.Tmdb) {
            if (++attempts == 1) throw TmdbFailure(503)
            "found"
        }
        assertEquals("found", result.value)
        assertFalse(result.failed)
        var empty = 0
        assertFalse(requests.lookup<String>(LibraryMetadataProvider.MetaTube) { empty++; null }.failed)
        assertEquals(1, empty)
    }

    @Test fun cacheQueueRetainsFinishedItemsAndIgnoresReplacedRuns() = runBlocking(Dispatchers.Main.immediate) {
        val queue = LibraryCacheQueue(this)
        val old = queue.begin()
        old.enqueue(listOf("same" to "Original"))
        old.running("same")

        val current = queue.begin()
        current.enqueue(listOf("same" to "Current", "next" to "Next"), sensitiveIds = setOf("same"))
        current.running("same")
        old.complete("same", LibraryCacheOutcome.Unavailable)
        old.finish()

        val active = withTimeout(2_000) { queue.state.first { it.entries.isNotEmpty() } }
        assertTrue(active.running)
        assertEquals(listOf(LibraryCacheItemState.Running, LibraryCacheItemState.Waiting), active.entries.map { it.state })
        assertTrue(active.entries.first().sensitive)
        assertEquals("Current", active.entries.first().title)

        current.complete("same", LibraryCacheOutcome.Matched)
        current.running("next")
        current.finish()
        val finished = queue.state.value
        assertFalse(finished.running)
        assertEquals(listOf(LibraryCacheItemState.Completed, LibraryCacheItemState.Waiting), finished.entries.map { it.state })
        assertEquals(LibraryCacheOutcome.Matched, finished.entries.first().outcome)

        queue.clear()
        current.enqueue(listOf("late" to "Late"))
        assertTrue(queue.state.value.entries.isEmpty())
    }

    @Test fun providersRunAtIndependentLimitsAndBothMakeProgress() = runBlocking {
        val metaTubeParallelism = 16
        val requests = LibraryMetadataRequests(metaTubeParallelism) { true }
        val tmdb = LibraryMetadataProvider.Tmdb
        val metaTube = LibraryMetadataProvider.MetaTube
        val batch = List(2) { List(TMDB_LIBRARY_LOOKUPS) { tmdb } + List(metaTubeParallelism) { metaTube } }.flatten()
        val active = mutableMapOf<LibraryMetadataProvider, Int>()
        val peak = mutableMapOf<LibraryMetadataProvider, Int>()
        val full = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val results = async {
            batch.metadataResults(batch.size, { true }) { provider ->
                requests.read(provider) {
                    val running = active.merge(provider, 1, Int::plus)!!
                    peak.merge(provider, running, ::maxOf)
                    if (active.values.sum() == TMDB_LIBRARY_LOOKUPS + metaTubeParallelism) full.complete(Unit)
                    try {
                        release.await()
                        provider
                    } finally {
                        active.merge(provider, -1, Int::plus)
                    }
                }
            }.toList()
        }
        withTimeout(1_500) { full.await() }
        assertEquals(mapOf(tmdb to TMDB_LIBRARY_LOOKUPS, metaTube to metaTubeParallelism), active)
        release.complete(Unit)
        assertEquals(batch.groupingBy { it }.eachCount(), results.await().filterNotNull().groupingBy { it }.eachCount())
        assertEquals(mapOf(tmdb to TMDB_LIBRARY_LOOKUPS, metaTube to metaTubeParallelism), peak)
    }

    @Test fun duplicateLookupsShareNetworkWorkAndThrottlingDoesNotSpillAcrossProviders() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        val memo = LibraryMetadataMemo<String, String?>(this)
        var reads = 0
        val results = listOf("first", "second").metadataResults(2, { true }) { file ->
            val title = memo.get("same query") {
                requests.read(LibraryMetadataProvider.Tmdb) {
                    reads++
                    delay(20)
                    "Title"
                }
            }
            file to title
        }.toList()
        assertEquals(1, reads)
        assertEquals(mapOf("first" to "Title", "second" to "Title"), results.toMap())

        var attempts = 0
        assertEquals("retried", requests.read(LibraryMetadataProvider.Tmdb) {
            if (++attempts == 1) throw TmdbFailure(429, 1)
            "retried"
        })
        assertEquals("next", requests.read(LibraryMetadataProvider.Tmdb) { "next" })
        assertEquals("available", requests.read(LibraryMetadataProvider.MetaTube) { "available" })
    }
}
