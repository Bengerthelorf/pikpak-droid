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
    @Test fun oneBadMovieDoesNotDisableMetaTubeButCredentialsStillStopIt() = runBlocking {
        val requests = LibraryMetadataRequests { true }
        val provider = LibraryMetadataProvider.MetaTube
        assertNull(requests.read<String>(provider) { throw MetaTubeFailure(500) })
        assertFalse(requests.isUnavailable(provider))
        assertEquals("next", requests.read(provider) { "next" })
        assertNull(requests.read<String>(provider) { throw MetaTubeFailure(401) })
        assertTrue(requests.isUnavailable(provider))
        assertNull(requests.read<String>(provider) { error("must not retry credentials") })
        assertEquals("fallback", requests.read(LibraryMetadataProvider.ThePornDb) { "fallback" })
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

        assertNull(requests.read(LibraryMetadataProvider.Tmdb) { throw TmdbFailure(429) })
        assertNull(requests.read(LibraryMetadataProvider.Tmdb) { throw AssertionError("Throttled provider still received a request") })
        assertEquals("available", requests.read(LibraryMetadataProvider.MetaTube) { "available" })
    }
}
