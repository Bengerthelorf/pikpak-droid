package com.snaix.pikpak

import android.content.Context
import com.snaix.pikpak.library.cache.LibraryCacheOutcome
import com.snaix.pikpak.library.cache.LibraryCheckpoint
import com.snaix.pikpak.library.cache.LibraryDatabase
import com.snaix.pikpak.library.metadata.*
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.workspace.emptyDetails
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Runs inside the Test APK with isolated SQLite scopes and no access to real media. */
internal fun metadataRegression(context: Context) = runBlocking {
    val bundled = SourceCatalog.bundled(context)
    check(listOf("javbus", "jav321", "missav").all { SourceCatalog.original(it).test?.query == "SSNI-776" })
    val custom = JSONObject(bundled.getValue("javbus")).put("id", "example")
    custom.remove("test")
    val source = DeviceSource("example", custom, validateSourceRule(custom), builtin = false, trustedBuiltin = false)
    check(source.test == null && checkDeviceSource(source) == LookupStatus.Unconfigured)
    val sample = SourceTest("a title", "ABC-123", SourceTest("other", "DEF-456"))
    check(SourceTest.parse(sample.json()) == sample)
    check(runCatching { validateSourceRule(custom.put("test", JSONObject())) }.isFailure)
    val calls = mutableListOf<String>()
    check(testSamples(sample) { calls.add(it.query); it == sample.fallback } == LookupStatus.Available)
    check(calls == listOf("a title", "other"))
    calls.clear()
    check(testSamples(sample) { calls.add(it.query); throw SocketTimeoutException() } == LookupStatus.Timeout)
    check(calls.size == 1)
    check(testSamples(sample) { false } == LookupStatus.Missing)
    check(testSamples(sample) { throw MetaTubeFailure(403, verification = true) } == LookupStatus.Verification)
    check(testSamples(sample) {
        MovieRuleDocument("<html></html>", "https://example.org/", false)
            .details(requireNotNull(source.compiledRule).details, source.provider, "abc")
        true
    } == LookupStatus.Parse)
    check(runCatching { testSamples(sample) { throw CancellationException() } }.exceptionOrNull() is CancellationException)

    val requests = LibraryMetadataRequests { true }
    val provider = LibraryMetadataProvider.MetaTube
    check(requests.lookup(provider) { throw MetaTubeFailure(404) }.emptyDetails() == LibraryCacheOutcome.NoDetails)
    val sites = listOf(DeviceSource.MissAv, DeviceSource.Jav321)
    var blocked = 0
    repeat(2) {
        val found = requests.firstMatch(provider, sites) {
            if (it == sites.first()) {
                blocked++
                throw MetaTubeFailure(429, retryAfterSeconds = 90)
            }
            "ok"
        }
        check(found.value == "ok" && !found.failed)
    }
    check(blocked == 1)
    check(requests.firstMatch(provider, listOf(sites.first())) { "unexpected" }.emptyDetails() == LibraryCacheOutcome.Unavailable)

    val db = LibraryDatabase.get(context)
    val owner = "regression-" + UUID.randomUUID()
    val journal = LibraryCheckpoint(db, owner)
    val run = journal.begin("initial", null)
    journal.record(run, "no-result", LibraryCacheOutcome.NoMatch)
    journal.record(run, "no-detail", LibraryCacheOutcome.NoDetails)
    journal.record(run, "timeout", LibraryCacheOutcome.Unavailable)
    check(journal.completed(run).keys == setOf("no-result", "no-detail"))
    journal.finish(run)
    val next = LibraryCheckpoint(db, owner)
    check(next.recentMisses() == setOf("no-result", "no-detail"))
    check(next.pending() == null)
    val retry = next.begin("retry", null)
    next.record(retry, "no-result", LibraryCacheOutcome.Matched)
    check(next.recentMisses() == setOf("no-detail"))
    check(next.recentMisses(System.currentTimeMillis() + 8L * 86400000).isEmpty())
    next.finish(retry)
}
