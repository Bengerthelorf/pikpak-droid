package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.core.view.allViews
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class LibraryCollectionsClipTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext
    private val now = Instant.parse("2026-12-08T12:00:00Z")

    @Test fun collectionsKeepUnknownZeroAndPlaybackEvidenceSeparateAcrossVersions() {
        val absent = media("absent", "2026-12-06T12:00:00Z")
        val zero = media("zero", "2026-12-05T12:00:00Z")
        val watching = media("watching", "2026-10-01T12:00:00Z")
        val ended = media("ended", "")
        val work = LibraryWork("Fixture versions", null, LibraryCategory.Films, listOf(absent, zero, watching, ended))
        val history = mapOf("zero" to watch("zero", 0L), "watching" to watch("watching", 13_000L))
        val data = LibraryPresentation("a", emptyList(), listOf(work),
            mapOf("absent" to MediaAnnotation(MediaLabel.Red), "watching" to MediaAnnotation(MediaLabel.Blue)),
            history, incomplete = true, finishedLocally = setOf("ended"),
            tmdbLinks = mapOf("absent" to TmdbIdentity(TmdbKind.Movie, 1)))
        fun result(choice: LibraryCollection, custom: LibraryRule? = null) =
            data.copy(collections = LibraryCollections(choice, custom)).collectionWorks(LibraryCategory.All, null, now)
                .flatMap { it.media.map { item -> item.file.id } }
        assertEquals(LibraryWatchCondition.Unknown, data.watchStatus("absent"))
        assertEquals(LibraryWatchCondition.Unwatched, data.watchStatus("zero"))
        assertEquals(LibraryWatchCondition.InProgress, data.watchStatus("watching"))
        assertEquals(LibraryWatchCondition.Finished, data.watchStatus("ended"))
        assertEquals(listOf("absent", "zero"), result(LibraryCollection.Recent))
        assertEquals(listOf("watching"), result(LibraryCollection.Unfinished))
        assertEquals(listOf("zero"), result(LibraryCollection.Unwatched))
        assertEquals(listOf("absent"), result(LibraryCollection.Custom, LibraryRule("Unknown red", LibraryCategory.Films,
            MediaLabel.Red, LibraryWatchCondition.Unknown, 7)))
        assertTrue(result(LibraryCollection.Custom, LibraryRule("Different editions", LibraryCategory.Films,
            MediaLabel.Red, LibraryWatchCondition.InProgress, 30)).isEmpty())
    }

    @Test fun collectionPrefsAndShuffleOrderAreAccountScopedAndRepeatable() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val rule = LibraryRule("Fixture list", LibraryCategory.Series, MediaLabel.Red, LibraryWatchCondition.Unknown, 30)
            val store = LibraryCollectionStore(fixture)
            store.write("a", LibraryCollection.Custom, rule)
            assertEquals(LibraryCollections(LibraryCollection.Custom, rule), LibraryCollectionStore(fixture).read("a"))
            assertEquals(LibraryCollections(), LibraryCollectionStore(fixture).read("b"))
            store.write("a", LibraryCollection.Recent, null)
            assertEquals(rule, store.read("a").custom)
            val works = (0 until 40).map { LibraryWork("Film $it", null, LibraryCategory.Films, listOf(media("film-$it", ""))) }
            val data = LibraryPresentation("a", emptyList(), works, emptyMap(), emptyMap(), incomplete = false)
            fun order(library: LibraryPresentation, seed: Long) =
                library.collectionWorks(LibraryCategory.All, null, now, seed).map(LibraryWork::title)
            val original = order(data, 42)
            assertEquals(original, order(data, 42))
            assertNotEquals(original, order(data, 43))
            val some = data.copy(works = works.drop(5))
            assertEquals(original.filter { title -> some.works.any { it.title == title } }, order(some, 42))
        }
    }

    @Test fun clipBudgetBoundsRedirectsRequestsAndBytes() {
        val budget = LibraryClipBudget(remaining = 16, requests = 2)
        budget.request()
        assertEquals(16, budget.limit(100))
        budget.read(6)
        budget.request()
        assertEquals(10, budget.limit(100))
        assertTrue(runCatching { budget.request() }.exceptionOrNull() is LibraryClipLimitReached)
        budget.read(10)
        assertTrue(runCatching { budget.limit(1) }.exceptionOrNull() is LibraryClipLimitReached)
        val manifest = JSONObject().put("download", "https://example.invalid/playlist.m3u8")
        assertEquals(null, libraryClipSource(manifest))
        val sources = JSONObject().put("play", JSONArray().put(source("high", "https://example.invalid/full.mp4", 1080))
            .put(source("small", "https://example.invalid/preview.mp4", 360)))
        assertEquals(Uri.parse("https://example.invalid/preview.mp4"), libraryClipSource(sources))
    }

    @Test fun isolatedClipOnThePosterGridDoesNotChangeTheQueueAndReturnsToTheSameAnchor() {
        withNetworkVideo(instrument.context) { mediaUri, mediaRequests ->
            WorkspaceFixtureApplication(context).use { fixture ->
                fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
                val history = TransferHistory(fixture).apply { activate("library-clip-fixture") }
                val owner = checkNotNull(history.verifiedAccountScope())
                val sourceFolder = Folder("", "Synthetic videos")
                val created = Instant.now().minusSeconds(60).toString()
                val videos = (0 until 36).map { index ->
                    CloudFile("sample-$index", "Clip Sample ${index.toString().padStart(2, '0')}.mp4",
                        false, created = created, parentId = "")
                }
                val sentinel = VideoQueue(listOf(QueueVideo("saved", "Existing queue", "")), "saved", position = 18_001)
                val queues = PlaybackQueues(fixture)
                queues.replace(owner, sentinel)
                val baseline = MediaLibraryStore(fixture)
                baseline.edit(owner) { it.copy(sources = listOf(LibrarySource(sourceFolder, files = videos))) }
                val remoteCalls = CopyOnWriteArrayList<String>()
                val available = AtomicBoolean(false)
                val gateway = object : Gateway {
                    override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                        remoteCalls.add(operation)
                        return when (operation) {
                            "init" -> true
                            "files" -> JSONArray(videos.map(CloudFile::listingJson))
                            "account" -> JSONObject()
                            "starred" -> JSONArray()
                            "links" -> JSONObject().apply {
                                if (available.get()) put("play", JSONArray().put(source("sample", mediaUri.toString(), 360)))
                            }
                            else -> error("Unexpected operation: $operation")
                        }
                    }
                }
                launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                    val model = screen.onActivity { CloudModel(fixture, gateway, transferHistory = history) }
                    var workspace: WorkspaceView? = null
                    try {
                        await(screen, "restore isolated library owner") { model.signedIn }
                        val actions = screen.onActivity { activity ->
                            CloudActions(activity, model).also {
                                workspace = WorkspaceView(activity, model, it)
                                activity.setContentView(workspace!!.root)
                                model.open(Page.Library)
                            }
                        }
                        await(screen, "index the sample library") { model.library?.works?.size == videos.size && !model.loading }
                        val wide = cellCount(screen, 870)
                        val narrow = cellCount(screen, 340)
                        assertTrue("The library must show more columns at wider sizes ($narrow -> $wide)", wide > narrow)
                        screen.onActivity { model.selectLibraryCollection(LibraryCollection.Unwatched) }
                        await(screen, "show unmatched entries as an empty collection") { label(R.string.library_collection_empty) != null }
                        screen.onActivity { model.selectLibraryCollection(LibraryCollection.Recent) }
                        await(screen, "persist the selected collection") { model.library?.collections?.selected == LibraryCollection.Recent }
                        screen.onActivity { model.shuffleLibrary(true) }
                        await(screen, "display the shuffled posters") { model.libraryRandomSeed != null && list(it).adapter!!.itemCount >= videos.size }
                        val seed = screen.onActivity { model.libraryRandomSeed }
                        screen.onActivity {
                            (list(it).layoutManager as GridLayoutManager).scrollToPositionWithOffset(11, 0)
                        }
                        await(screen, "scroll to the middle of the library") { first(it) > 4 }
                        val anchor = screen.onActivity { first(it) }
                        val file = videos.first()
                        val full = Uri.parse("android.resource://${instrument.context.packageName}/raw/gesture_playback")
                        fun openClip() {
                            screen.onActivity { activity ->
                                val access = checkNotNull(model.playbackAccess())
                                actions.show(libraryClipDialog(activity, model, access, file) {
                                    activity.startActivity(PlaybackActivity.localIntent(activity, full, "Synthetic full video"))
                                })
                            }
                        }
                        openClip()
                        await(screen, "show the unavailable preview") { label(R.string.library_clip_unavailable) != null }
                        assertEquals(0, mediaRequests.get())
                        available.set(true)
                        openClip()
                        await(screen, "render the real preview frame") {
                            assertTrue("Playable preview was marked unavailable", label(R.string.library_clip_unavailable) == null)
                            label(R.string.library_clip_playing) != null
                        }
                        val firstFrame = SystemClock.elapsedRealtime()
                        await(screen, "finish the preview within the clip duration", timeoutMs = 15_000) {
                            label(R.string.library_clip_finished) != null
                        }
                        val playedMs = SystemClock.elapsedRealtime() - firstFrame
                        assertTrue("Preview ended after ${playedMs} ms", playedMs in 10_000..14_000)
                        assertEquals(2, remoteCalls.count { it == "links" })
                        assertTrue(mediaRequests.get() in 1..5)
                        assertEquals(sentinel, queues.read(owner))
                        val previewFlow = awaitFixtureActivity(PlaybackActivity::class.java) {
                            screen.onActivity {
                                val button = WindowInspector.getGlobalWindowViews().asSequence()
                                    .mapNotNull { it.findViewById<TextView>(android.R.id.button1) }
                                    .first { it.text.toString() == context.getString(R.string.library_clip_full) && it.isShown }
                                assertTrue(button.performClick())
                            }
                        }
                        previewFlow.use { it.onActivity { activity -> assertTrue(activity.hasWindowFocus()) } }
                        await(screen, "return to the library position") { it.hasWindowFocus() && first(it) == anchor }
                        assertEquals(seed, screen.onActivity { model.libraryRandomSeed })
                        assertEquals(sentinel, queues.read(owner))
                        assertFalse(remoteCalls.any { it in setOf("report_playback", "playback_progress", "playback_history") })
                    } finally {
                        screen.onActivity { workspace?.dispose(); model.viewModelScope.cancel() }
                    }
                }
            }
        }
    }

    @Test fun smartCollectionAndAccountScopePersistAcrossAnAndroidProcessRestart() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("collectionPhase")
        assumeTrue("Run seed and reopen in separate instrumentation processes", phase == "seed" || phase == "reopen")
        val id = checkNotNull(args.getString("collectionNonce"))
        check(UUID.fromString(id).toString() == id)
        val fixture = WorkspaceFixtureApplication(context, File(context.cacheDir, "collection-restart-$id"))
        val store = LibraryCollectionStore(fixture)
        val marker = File(fixture.noBackupFilesDir, "seed-pid")
        val rule = LibraryRule("Resume anime", LibraryCategory.Anime, MediaLabel.Blue, LibraryWatchCondition.InProgress, 7)
        if (phase == "seed") {
            store.write("a", LibraryCollection.Custom, rule)
            marker.writeText(Process.myPid().toString())
        } else try {
            assertNotEquals(marker.readText().toInt(), Process.myPid())
            assertEquals(LibraryCollections(LibraryCollection.Custom, rule), store.read("a"))
            assertEquals(LibraryCollections(), store.read("b"))
        } finally { fixture.close() }
    }

    private fun media(id: String, created: String) = ScreenMedia(CloudFile(id, "$id.mp4", false, created = created),
        parseScreenTitle("$id.mp4"), null)

    private fun watch(id: String, position: Long) = WatchRecord(null, id, id, position, 120_000L, null)

    private fun source(label: String, uri: String, height: Int) =
        JSONObject().put("available", true).put("label", label).put("url", uri).put("height", height)

    private fun list(activity: SettingsActivity): RecyclerView = activity.findViewById(R.id.workspace_list)
    private fun first(activity: SettingsActivity) = (list(activity).layoutManager as GridLayoutManager).findFirstVisibleItemPosition()

    private fun cellCount(screen: FixtureActivity<SettingsActivity>, widthDp: Int): Int {
        screen.onActivity { host ->
            list(host).apply { layoutParams = layoutParams.apply { width = host.dp(widthDp) } }
        }
        await(screen, "lay out the library at $widthDp dp") { list(it).width == it.dp(widthDp) }
        return screen.onActivity { (list(it).layoutManager as GridLayoutManager).spanCount }
    }

    private fun label(id: Int): TextView? = WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.allViews }
        .filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == context.getString(id) }

    private fun await(screen: FixtureActivity<SettingsActivity>, step: String, timeoutMs: Long = 9_000,
                      condition: (SettingsActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (screen.onActivity(condition)) return
            SystemClock.sleep(30)
        } while (SystemClock.elapsedRealtime() < end)
        assertTrue(step, screen.onActivity(condition))
    }
}
