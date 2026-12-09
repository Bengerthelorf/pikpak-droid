package com.snaix.pikpak

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WatchHistoryTest {
    private val app = WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext)
    private val accounts = TransferHistory(app).apply { authenticate(UUID.randomUUID().toString()) {} }
    private val owner = requireNotNull(accounts.verifiedAccountScope())

    @After fun clean() = app.close()

    @Test fun cloudResumeSkipsTheOpeningAndLastTenSeconds() {
        val record = WatchRecord(null, "movie", "Movie", null, 60_000, null)
        assertEquals(0L, record.resumeMs)
        assertEquals(0L, record.copy(positionMs = 3_000).resumeMs)
        assertEquals(3_001L, record.copy(positionMs = 3_001).resumeMs)
        assertEquals(49_999L, record.copy(positionMs = 49_999).resumeMs)
        assertEquals(0L, record.copy(positionMs = 50_000).resumeMs)
        assertEquals(0L, record.copy(positionMs = 60_000).resumeMs)
        assertEquals(50_000L, record.copy(positionMs = 50_000, durationMs = null).resumeMs)
    }

    private class Cloud(private val reported: ConcurrentHashMap<String, WatchRecord> = ConcurrentHashMap()) : Gateway {
        override val supportsWatchHistory = true
        var failHistory = false
        var overrideOwner = "pikpak-user"
        var changeBetweenRequests = false
        var progressGate: CountDownLatch? = null
        val reportFailures = AtomicInteger(0)
        val firstAttempt = CompletableDeferred<Unit>()
        val progressReads = AtomicInteger(0)
        val written = CompletableDeferred<Map<String, Any?>>()
        private fun event(id: String, at: Long) = WatchRecord("event-$id", id, "$id.mp4", at, 60_000,
            "2026-11-26T08:01:00Z").toJson()
        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
            "init" -> true
            "files", "starred" -> JSONArray()
            "playback_owner" -> overrideOwner
            "links" -> {
                checkOwner(args.toMap())
                JSONObject().put("play", JSONArray())
            }
            "playback_progress" -> {
                checkOwner(args.toMap())
                progressReads.incrementAndGet()
                progressGate?.let { check(it.await(10, TimeUnit.SECONDS)) }
                if (failHistory) throw CloudError("connect", "offline")
                val id = args.toMap().getValue("id") as String
                reported[id]?.toJson() ?: if (id == "new-file") null else event(id, 19_000)
            }
            "report_playback" -> {
                val fields = args.toMap()
                firstAttempt.complete(Unit)
                checkOwner(fields)
                if (reportFailures.getAndDecrement() > 0) throw CloudError("connect", "offline")
                val id = fields.getValue("id") as String
                reported[id] = WatchRecord("event-$id", id, "$id.mp4", fields["position_ms"] as Long,
                    fields["duration_ms"] as Long, "2026-11-26T08:01:00Z")
                written.complete(fields)
                true
            }
            "playback_history" -> {
                checkOwner(args.toMap())
                if (failHistory) throw CloudError("connect", "offline")
                val token = args.toMap()["page_token"]
                val page = JSONObject()
                if (token == null) page.put("events", JSONArray(reported.values.map(WatchRecord::toJson)).put(event("other", 60_000)))
                    .put("next_page_token", "older")
                else {
                    check(token == "older")
                    page.put("events", JSONArray().put(event("target", 19_000))).put("next_page_token", JSONObject.NULL)
                }
            }
            else -> error("Unexpected operation $operation")
        }

        private fun checkOwner(args: Map<String, Any?>) {
            if (changeBetweenRequests || args["owner"] != overrideOwner) {
                throw CloudError("owner_changed", "Account changed")
            }
        }
    }

    @Test fun historyPagesAndPlayerResolveRemotePositionsIncludingOlderFiles() = runBlocking {
        val cloud = Cloud()
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = cloud, transferHistory = accounts)
            try {
                suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) { model.observe(check).first { it } }
                awaitState { model.signedIn && !model.loading }
                model.open(Page.WatchHistory)
                awaitState { !model.loading && model.nextWatchPage != null }
                assertEquals(listOf("other"), model.watchRecords.map(WatchRecord::fileId))
                assertTrue(model.watchRecords.single().finished)
                assertEquals(0L, model.watchRecords.single().resumeMs)
                model.loadMoreWatchHistory()
                awaitState { !model.loading && model.nextWatchPage == null }
                assertEquals(listOf("other", "target"), model.watchRecords.map(WatchRecord::fileId))
                val start = CompletableDeferred<WatchStart>()
                model.playbackLinks(CloudFile("target", "target.mp4", false)) { _, offset -> start.complete(offset) }
                assertEquals(WatchStart(19_000, true, owner = "pikpak-user", baselineMs = 19_000), withTimeout(5_000) { start.await() })
                awaitState { model.busy == null }
                cloud.failHistory = true
                val offline = CompletableDeferred<WatchStart>()
                model.playbackLinks(CloudFile("target", "target.mp4", false)) { _, offset -> offline.complete(offset) }
                val cached = withTimeout(5_000) { offline.await() }
                assertEquals(19_000L, cached.position)
                assertFalse(cached.verified)
                assertTrue(cached.warning != 0)
                awaitState { model.busy == null }
                cloud.failHistory = false
                cloud.changeBetweenRequests = true
                var openedAfterAccountChange = false
                model.playbackLinks(CloudFile("target", "target.mp4", false)) { _, _ -> openedAfterAccountChange = true }
                awaitState { model.busy == null && model.notice != null }
                assertFalse(openedAfterAccountChange)
                model.refresh()
                awaitState { !model.loading }
                assertTrue(model.watchRecords.isEmpty())
            } finally { model.viewModelScope.cancel() }
        }
    }

    @Test fun reportedProgressIsVisibleToASecondClientOfTheSameAccount() = runBlocking {
        val sharedEvents = ConcurrentHashMap<String, WatchRecord>()
        val cloud = Cloud(sharedEvents)
        withContext(Dispatchers.Main) { WatchReporter(app, cloud, "pikpak-user", "sample", WatchStart(0, true)).checkpoint(21_500, 67_900, false) }
        val report = withTimeout(5_000) { cloud.written.await() }
        assertEquals("sample", report["id"])
        assertEquals("pikpak-user", report["owner"])
        assertEquals(21_500L, report["position_ms"])
        assertEquals(67_900L, report["duration_ms"])

        val otherClient = Cloud(sharedEvents)
        val remoteOwner = otherClient.watchOwner()
        val latest = otherClient.watchPage(remoteOwner).events.first()
        assertEquals("sample", latest.fileId)
        assertEquals(21_500L, latest.resumeMs)
        val progress = otherClient.call("playback_progress", "owner" to remoteOwner, "id" to "sample") as JSONObject
        assertEquals(latest, WatchRecord.from(progress))
    }

    @Test fun replacingTheSameEpisodeStopsOldProgressCallbacksFromWriting() = runBlocking {
        val oldCloud = Cloud()
        val newCloud = Cloud()
        withContext(Dispatchers.Main) {
            val old = WatchReporter(app, oldCloud, "pikpak-user", "replace", WatchStart(0, true))
            val next = WatchReporter(app, newCloud, "pikpak-user", "replace", WatchStart(0, true))
            old.checkpoint(35_000, 60_000, false)
            old.retire()
            next.checkpoint(11_000, 60_000, false)
            assertEquals(11_000L, withTimeout(5_000) { newCloud.written.await() }["position_ms"])
            next.retire()
        }
        assertFalse(oldCloud.firstAttempt.isCompleted)
    }

    @Test fun temporaryWriteFailureRechecksCloudAndReportsLatestCheckpoint() = runBlocking {
        val cloud = Cloud().apply { reportFailures.set(1) }
        val synced = withContext(Dispatchers.Main) {
            val reporter = WatchReporter(app, cloud, "pikpak-user", "retry", WatchStart(19_000, true, baselineMs = 19_000))
            reporter.checkpoint(22_000, 60_000, false)
            withTimeout(3_000) { cloud.firstAttempt.await() }
            reporter.checkpoint(23_000, 60_000, false)
            reporter.checkpoint(25_000, 60_000, false)
            withTimeout(12_000) { cloud.written.await() }
        }
        assertEquals(25_000L, synced["position_ms"])
        assertTrue(cloud.progressReads.get() > 0)
    }

    @Test fun delayedLookupStartsPromptlyThenEnablesSyncForPreviouslyUnwatchedFile() = runBlocking {
        val release = CountDownLatch(1)
        val cloud = Cloud().apply { progressGate = release }
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = cloud, transferHistory = accounts)
            try {
                withTimeout(5_000) { model.observe { model.signedIn && !model.loading }.first { it } }
                val launched = CompletableDeferred<WatchStart>()
                model.playbackLinks(CloudFile("new-file", "Movie.mp4", false)) { _, start -> launched.complete(start) }
                val start = withTimeout(5_000) { launched.await() }
                assertFalse(start.verified)
                assertEquals(0L, start.position)
                assertTrue(start.lookupTicket != null)
                val reporter = WatchReporter(app, cloud, "pikpak-user", "new-file", start)
                reporter.checkpoint(12_000, 60_000, false)
                release.countDown()
                val report = withTimeout(5_000) { cloud.written.await() }
                assertEquals(12_000L, report["position_ms"])
                assertEquals(1, cloud.progressReads.get())
            } finally {
                release.countDown()
                model.viewModelScope.cancel()
            }
        }
    }

    @Test fun unverifiedStartProtectsNewerCloudPosition() = runBlocking {
        val cloud = Cloud()
        withContext(Dispatchers.Main) {
            val reporter = WatchReporter(app, cloud, "pikpak-user", "other-device", WatchStart(0, false))
            reporter.checkpoint(5_000, 60_000, false)
            withTimeout(5_000) {
                while (cloud.progressReads.get() == 0) kotlinx.coroutines.delay(20)
            }
            assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(500) { cloud.written.await() })
        }
    }

    @Test fun legacyLoginCanPlayDriveFilesWhileUnverifiedHistoryAndChangedAccountsAreRejected() = runBlocking {
        app.getSharedPreferences("local_transfers", Context.MODE_PRIVATE).edit().clear().commit()
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        val legacyAccount = TransferHistory(app)
        val scope = requireNotNull(legacyAccount.currentAccountScope())
        assertEquals(null, legacyAccount.verifiedAccountScope())
        val linkCalls = AtomicInteger()
        var ownerError = "owner_unavailable"
        val cloud = object : Gateway {
            override val supportsWatchHistory = true
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
                "init" -> true
                "files", "starred" -> JSONArray()
                "playback_owner" -> throw CloudError(ownerError, ownerError)
                "links" -> {
                    check(args.toMap() == mapOf("id" to "drive-file"))
                    linkCalls.incrementAndGet()
                    JSONObject()
                }
                else -> error("Unexpected operation $operation")
            }
        }
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = cloud, transferHistory = legacyAccount)
            suspend fun settled() = withTimeout(5_000) { model.observe { model.signedIn && !model.loading && model.busy == null }.first { it } }
            try {
                settled()
                val file = CloudFile("drive-file", "Movie.mp4", false)
                val started = CompletableDeferred<WatchStart>()
                model.playbackLinks(file) { _, start -> started.complete(start) }
                assertEquals(WatchStart(0L, false, R.string.watch_requires_signin, deviceScope = scope),
                    withTimeout(5_000) { started.await() })
                settled()
                ownerError = "owner_changed"
                model.playbackLinks(file) { _, _ -> error("Changed account opened a stream") }
                settled()
                assertEquals(1, linkCalls.get())
                ownerError = "owner_unavailable"
                model.open(Page.WatchHistory)
                settled()
                assertTrue(model.loadError != null)
                model.playbackLinks(file) { _, _ -> error("Unverified history opened a stream") }
                settled()
                assertEquals(1, linkCalls.get())
                legacyAccount.authenticate("replacement@example.invalid") {}
                val failure = runCatching { cloud.deviceScopedPlaybackLinks(TransferHistory(app), scope, file.id) }.exceptionOrNull()
                assertEquals("owner_changed", (failure as? CloudError)?.code)
                assertEquals(1, linkCalls.get())
            } finally { model.viewModelScope.cancel() }
        }
    }

    @Test fun cacheAndLegacyOffsetsStayWithUpgradedAccount() {
        val old = app.getSharedPreferences("playback_positions", Context.MODE_PRIVATE)
        old.edit().putLong("one", 8_000).apply()
        val cache = WatchHistory(app)
        val record = WatchRecord("e", "one", "one.mp4", 17_000, 25_000, null)
        cache.cacheFirstPage(owner, listOf(record))
        assertEquals(listOf(record), WatchHistory(app).cached(owner))
        assertTrue(cache.cached("other").isEmpty())
        assertEquals(8_000L, cache.legacyPosition(owner, "one"))
        assertEquals(0L, cache.legacyPosition("other", "one"))
        cache.saveLegacyPosition(owner, "one", 12_000, 60_000, false)
        assertEquals(12_000L, WatchHistory(app).legacyPosition(owner, "one"))
        assertEquals(0L, cache.legacyPosition("other", "one"))
        cache.retireLegacyPosition(owner, "one")
        assertEquals(0L, cache.legacyPosition(owner, "one"))
        assertFalse(old.contains("one"))
    }
}
