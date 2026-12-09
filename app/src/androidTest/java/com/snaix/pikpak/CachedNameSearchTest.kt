package com.snaix.pikpak

import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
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
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CachedNameSearchTest {
    private val app = WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext)
    private val history = TransferHistory(app).apply { authenticate("search-owner@example.invalid") {} }
    private val owner = checkNotNull(history.verifiedAccountScope())
    private val listings = DriveListingCache(app)

    @After fun closeFixture() = app.close()

    @Test fun coldSearchShowsDeepCachedChineseNamesBeforeTheWildcardFinishes() = runBlocking {
        val branches = (1..32).map { CloudFile("branch-$it", "目录 $it", folder = true) }
        val album = CloudFile("album", "三上相册", folder = true)
        val movie = CloudFile("movie", "精选·三上.mp4", folder = false)
        val hidden = CloudFile("foreign", movie.name, folder = false)
        val cloudOnly = CloudFile("new", "三上新片.mp4", folder = false)
        val remote = CountDownLatch(1)
        val wildcardReads = AtomicInteger()
        listings.write(owner, branches.last().id, listOf(album), listings.beginRead())
        listings.write(owner, album.id, listOf(movie), listings.beginRead())
        listings.write("a-different-account", album.id, listOf(hidden), listings.beginRead())
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()

        val gateway = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                if (operation == "init") return true
                if (operation == "info") throw CloudError("network", "offline")
                check(operation == "files")
                return when (args.toMap()["parent"]) {
                    "" -> arrayOfFiles(branches)
                    album.id -> arrayOfFiles(listOf(movie))
                    "*" -> {
                        wildcardReads.incrementAndGet()
                        check(remote.await(30, TimeUnit.SECONDS))
                        arrayOfFiles(listOf(album, cloudOnly))
                    }
                    else -> error("Local search requested an unrelated remote directory")
                }
            }
        }
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("三上")
                val localIds = setOf(album.id, movie.id)
                awaitState(model) { model.entries.map(CloudFile::id).toSet() == localIds }
                assertFalse(checkNotNull(model.searchStatus).complete)
                assertTrue(model.loading)
                model.openFolder(model.entries.single(CloudFile::folder))
                awaitState(model) { !model.loading && model.folder.id == album.id }
                assertEquals(listOf(movie.id), model.entries.map(CloudFile::id))
                assertEquals(listOf(null, branches.last().id, album.id), model.location.drivePath.map { it.folder?.id })
                assertTrue(model.back())
                awaitState(model) { model.location.search != null && model.entries.map(CloudFile::id).toSet() == localIds }
                remote.countDown()
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(setOf(album.id, cloudOnly.id), model.entries.map(CloudFile::id).toSet())
                assertEquals(1, wildcardReads.get())
            } finally {
                remote.countDown()
                model.viewModelScope.cancel()
            }
        }
    }

    @Test fun freshLegacyWholeDriveSnapshotAnswersAColdChineseQueryWithoutNetwork() = runBlocking {
        val child = CloudFile("nested", "子目录", folder = true)
        val stale = CloudFile("stale", "三上（旧名称）", folder = false)
        val indexed = CloudFile("indexed", "收藏·三上.mp4", folder = false)
        listings.write(owner, child.id, listOf(stale), listings.beginRead())
        // Write the legacy on-disk format independently of the current writer.
        File(app.cacheDir, "drive-search-v1.jsonl").writeText(
            JSONArray().put(owner).put(System.currentTimeMillis()).put(1).toString() + "\n" +
                """{"id":"indexed","name":"收藏·三上.mp4","kind":"file","size":"123","bytes":123}""" + "\n",
        )
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        val wildcardReads = AtomicInteger()
        val gateway = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                if (operation == "init") return true
                check(operation == "files")
                if (args.toMap()["parent"] == "") return arrayOfFiles(listOf(child))
                wildcardReads.incrementAndGet()
                error("A fresh whole-drive index should answer this query locally")
            }
        }
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("三上")
                awaitState(model) { model.entries.isNotEmpty() }
                assertEquals(listOf(indexed.id), model.entries.map(CloudFile::id))
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(indexed.name, model.entries.single().name)
                model.editQuery("三上.mp4")
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(listOf(indexed.id), model.entries.map(CloudFile::id))
                assertEquals(0, wildcardReads.get())
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    private class NativeGateway(
        val readPage: (Map<String, Any?>) -> JSONObject?,
        val sync: () -> Unit = {},
        val list: (String) -> JSONArray = { JSONArray() },
        val info: (String) -> JSONObject = { error("Unexpected info request for $it") },
        val readFilteredPage: ((Map<String, Any?>) -> JSONObject?)? = null,
    ) : Gateway {
        val syncs = AtomicInteger()
        val wildcards = AtomicInteger()
        val clears = AtomicInteger()
        override val supportsDriveSearch = true
        override val supportsFilteredDriveSearch: Boolean get() = readFilteredPage != null
        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
            "init" -> true
            "info" -> info(args.toMap().getValue("id") as String)
            "drive_search_cached" -> readPage(args.toMap())
            "drive_search_filtered" -> checkNotNull(readFilteredPage)(args.toMap())
            "drive_search_clear" -> { clears.incrementAndGet(); null }
            "folder_stats_begin", "folder_stats_cancel" -> null
            "folder_index_sync" -> {
                assertEquals(true, args.toMap()["report_unavailable"])
                syncs.incrementAndGet()
                sync()
                null
            }
            "files" -> {
                val parent = args.toMap().getValue("parent") as String
                if (parent == "*") wildcards.incrementAndGet()
                list(parent)
            }
            else -> error("Unexpected operation $operation")
        }
    }

    private fun nativePage(files: List<CloudFile>, count: Int = files.size, next: Boolean = false,
        seconds: Long = System.currentTimeMillis() / 1_000): JSONObject = JSONObject()
        .put("files", arrayOfFiles(files)).put("count", count).put("has_next", next).put("checked_at", seconds)

    @Test fun filterOnlyQueriesRestartOnAChangedSnapshotAndReportAnUncoveredScope() = runBlocking {
        val seconds = System.currentTimeMillis() / 1_000
        val original = "a".repeat(32)
        val replaced = "b".repeat(32)
        val first = CloudFile("first", "Clip.MP4", false)
        val inserted = first.copy(id = "inserted")
        val bound = Instant.parse("2026-11-25T10:00:00Z")
        val filters = DriveSearchFilters(
            types = setOf(FileCategory.Video), minBytes = 0uL, maxBytes = ULong.MAX_VALUE,
            time = DriveSearchTimeRange(DriveSearchTimeField.Modified, from = bound),
            scope = DriveSearchDirectory("folder", recursive = true),
        )
        val gateway = NativeGateway(
            readPage = { error("A filtered query must never use the unfiltered operation") },
            readFilteredPage = read@{ args ->
                assertEquals("", args["query"])
                val request = args["filters"] as JSONObject
                assertEquals("Video", request.getJSONArray("types").getString(0))
                assertEquals("0", request.getString("min_bytes"))
                assertEquals(ULong.MAX_VALUE.toString(), request.getString("max_bytes"))
                assertEquals(bound.toString(), request.getJSONObject("time").getString("from"))
                val scope = request.getJSONObject("scope")
                assertTrue(scope.getBoolean("recursive"))
                if (scope.getString("parent") == "uncovered") return@read null
                assertEquals("folder", scope.getString("parent"))
                if (args["after"] == null) {
                    assertEquals(null, args["snapshot"])
                    nativePage(listOf(first), 2, next = true, seconds = seconds)
                        .put("snapshot", original).put("snapshot_changed", false)
                } else {
                    assertEquals(first.id, (args["after"] as JSONObject).getString("id"))
                    assertEquals(original, args["snapshot"])
                    nativePage(listOf(inserted), 3, next = true, seconds = seconds)
                        .put("snapshot", replaced).put("snapshot_changed", true)
                }
            },
        )
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive(filters = filters)
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(listOf(first.id), model.entries.map(CloudFile::id))
                model.changeSearchPage(forward = true)
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(listOf(inserted.id), model.entries.map(CloudFile::id))
                assertEquals(0, model.searchStatus?.page)
                assertEquals(3, model.searchStatus?.count)
                model.setSearchFilters(filters.copy(scope = DriveSearchDirectory("uncovered", recursive = true)))
                awaitState(model) { model.searchStatus?.failure != null && !model.loading }
                assertEquals(false, model.searchStatus?.complete)
                assertTrue(model.entries.isEmpty())
                assertEquals(1, gateway.syncs.get())
                assertEquals(0, gateway.wildcards.get())
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test fun aLegacyCoreCanSearchNamesAfterRejectingFilters() = runBlocking {
        val file = CloudFile("clip", "Clip.mp4", false)
        val gateway = NativeGateway(readPage = { args ->
            assertEquals("Clip", args["query"])
            nativePage(listOf(file))
        })
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("Clip", DriveSearchFilters(types = setOf(FileCategory.Video)))
                awaitState(model) { model.searchStatus?.failure != null && !model.loading }
                assertEquals(false, model.searchStatus?.complete)
                assertTrue(model.entries.isEmpty())
                assertEquals(0, gateway.syncs.get())
                model.setSearchFilters(DriveSearchFilters())
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(listOf(file.id), model.entries.map(CloudFile::id))
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test fun searchNavigatesToTheRealPathAndRevealsTheMovedFileById() = runBlocking {
        val season = CloudFile("s", "Season", true)
        val series = CloudFile("a", "Series", true)
        val video = CloudFile("v", "Video.mp4", false, parentId = "old-location")
        val rootVideo = CloudFile("r", "Root video.mp4", false)
        val siblings = listOf(video.copy(id = "same-name"), video)
        val items = listOf(season, video, rootVideo)
        val parents = mapOf("a" to "", "s" to "a", "v" to "s", "r" to "")
        val names = (items + series).associate { it.id to it.name }
        val gateway = NativeGateway(
            readPage = { nativePage(items) },
            info = { id -> JSONObject().put("id", id).put("name", names.getValue(id)).put("parent_id", parents.getValue(id)) },
            list = { id -> arrayOfFiles(when (id) {
                "" -> listOf(series, rootVideo)
                "a" -> listOf(season)
                "s" -> siblings
                else -> error("Unexpected folder $id")
            }) },
        )
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("video")
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                val search = model.location
                model.openFolder(model.entries.first { it.id == season.id })
                awaitState(model) { model.folder.id == "s" && !model.loading }
                assertEquals(listOf(null, "a", "s"), model.location.drivePath.map { it.folder?.id })
                assertTrue(model.back())
                awaitState(model) { model.location === search && !model.loading }

                model.showInFolder(model.entries.first { it.id == "v" })
                awaitState(model) { model.fileReveal?.id == "v" && !model.loading }
                assertEquals("s", model.folder.id)
                assertEquals(siblings.map { it.id }, model.entries.map { it.id })
                model.openAncestor(checkNotNull(model.location.parent))
                awaitState(model) { model.folder.id == "a" && !model.loading }
                assertEquals(null, model.fileReveal)

                model.searchDrive("root")
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                model.showInFolder(model.entries.first { it.id == "r" })
                awaitState(model) { model.fileReveal?.id == "r" && !model.loading }
                assertEquals("", model.folder.id)
                assertTrue(model.back())
                assertEquals("root", model.query)
            } finally { model.viewModelScope.cancel() }
        }
    }

    @Test fun freshNativeSearchPaginatesWithoutDirectoryOrRefreshRequests() = runBlocking {
        val files = (0..301).map { CloudFile("id$it", "三上%03d".format(it), false) }
        val reads = AtomicInteger()
        val snapshot = System.currentTimeMillis() / 1_000
        val gateway = NativeGateway(readPage = { args ->
            reads.incrementAndGet()
            assertEquals("三上", args["query"])
            assertEquals("Name", args["sort"])
            assertEquals(false, args["descending"])
            assertEquals(DRIVE_SEARCH_VISIBLE_LIMIT, args["limit"])
            val cursor = args["after"] as? JSONObject
            if (cursor == null) nativePage(files.take(300), files.size, next = true, seconds = snapshot)
            else {
                assertEquals("id299", cursor.getString("id"))
                assertEquals("File", cursor.getString("kind"))
                nativePage(files.drop(300), files.size, seconds = snapshot)
            }
        })
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("三上")
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(302, model.searchStatus?.count)
                assertTrue(checkNotNull(model.searchStatus).hasNextPage)
                assertEquals(300, model.entries.size)
                model.changeSearchPage(forward = true)
                awaitState(model) { model.searchStatus?.page == 1 && !model.loading }
                assertEquals(listOf("id300", "id301"), model.entries.map(CloudFile::id))
                model.changeSearchPage(forward = false)
                awaitState(model) { model.searchStatus?.page == 0 && !model.loading }
                assertEquals(3, reads.get())
                assertEquals(0, gateway.syncs.get())
                assertEquals(0, gateway.wildcards.get())
            } finally { model.viewModelScope.cancel() }
        }
    }

    @Test fun changedIndexRestartsPaginationAndKeepsNativeFolderStats() = runBlocking {
        val folder = CloudFile("folder", "Folder", true)
        val latest = CloudFile("latest", "Folder two", false)
        var snapshot = System.currentTimeMillis() / 1_000
        val gateway = NativeGateway(readPage = { args ->
            assertEquals(true, args["folder_stats"])
            val page = nativePage(if (args["after"] == null) listOf(folder) else listOf(latest), 2,
                next = args["after"] == null, seconds = snapshot)
            if (args["after"] == null) page.getJSONArray("files").getJSONObject(0).put("folder_stats",
                JSONObject().put("bytes", "9001").put("modified_at", "2026-04-05T01:02:03Z").put("is_empty", false))
            else {
                val cursor = args["after"] as JSONObject
                assertEquals("9001", cursor.getJSONObject("folder_stats").getString("bytes"))
            }
            page
        })
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, true).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("Folder")
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(9001uL, model.entries.single().displayBytes)
                assertTrue(model.hasListingFolderStats)
                assertFalse(model.canScanFolders)
                snapshot -= 2
                model.changeSearchPage(forward = true)
                awaitState(model) { model.searchStatus?.page == 0 && !model.loading }
                assertEquals("folder", model.entries.single().id)
                assertEquals(0, gateway.syncs.get())
                assertEquals(0, gateway.wildcards.get())
            } finally { model.viewModelScope.cancel() }
        }
    }

    @Test fun coldNativeIndexUsesAvailableFoldersAndReplacesThemAfterSharedSync() = runBlocking {
        val local = CloudFile("old", "三上旧名字", false)
        val updated = CloudFile("new", "三上新名字", false)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateway = NativeGateway(
            readPage = { if (done.get()) nativePage(listOf(updated)) else null },
            sync = { started.countDown(); check(release.await(30, TimeUnit.SECONDS)); done.set(true) },
            list = { parent -> check(parent.isEmpty()); arrayOfFiles(listOf(local)) },
        )
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("三上")
                awaitState(model) { model.entries.singleOrNull()?.id == "old" && model.searchStatus?.complete == false }
                assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
                model.editQuery("三上新")
                release.countDown()
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(listOf("new"), model.entries.map(CloudFile::id))
                assertEquals(1, gateway.syncs.get())
                assertEquals(0, gateway.wildcards.get())
            } finally { release.countDown(); model.viewModelScope.cancel() }
        }
    }

    @Test fun staleNativePageSurvivesFailedSyncAndUsesExplicitClear() = runBlocking {
        val file = CloudFile("file", "收藏电影", false)
        val gateway = NativeGateway(
            readPage = { nativePage(listOf(file), seconds = 1) },
            sync = { throw CloudError("connect", "offline") },
        )
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("电影")
                awaitState(model) { model.searchStatus?.failure != null && !model.loading }
                assertEquals(listOf("file"), model.entries.map(CloudFile::id))
                assertTrue(checkNotNull(model.searchStatus).complete)
                assertEquals(0, gateway.wildcards.get())
                val legacy = File(app.cacheDir, "drive-search-v1.jsonl")
                legacy.writeText("old snapshot")
                withContext(Dispatchers.IO) { DriveSearchCache(app).clearAccountIndex(gateway, hasOwner = true) }
                awaitState(model) { model.searchStatus?.complete == false && model.entries.isEmpty() }
                assertEquals(1, gateway.clears.get())
                assertFalse(legacy.exists())
            } finally { model.viewModelScope.cancel() }
        }
    }

    @Test fun unsupportedAccountUsesWildcardCompatibilityPath() = runBlocking {
        val legacy = CloudFile("legacy", "旧课件", false)
        val gateway = NativeGateway(
            readPage = { null },
            sync = { throw CloudError("index_unavailable", "no index watermark") },
            list = { parent -> if (parent == "*") arrayOfFiles(listOf(legacy)) else JSONArray() },
        )
        app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        withContext(Dispatchers.Main) {
            val model = CloudModel(app, api = gateway, transferHistory = history)
            try {
                awaitState(model) { model.signedIn && !model.loading }
                model.searchDrive("课件")
                awaitState(model) { model.searchStatus?.complete == true && !model.loading }
                assertEquals(listOf("legacy"), model.entries.map(CloudFile::id))
                assertEquals(1, gateway.syncs.get())
                assertEquals(1, gateway.wildcards.get())
            } finally { model.viewModelScope.cancel() }
        }
    }

    private suspend fun awaitState(model: CloudModel, condition: () -> Boolean) {
        withTimeout(10_000) { model.observe(condition).first { it } }
    }

    private fun arrayOfFiles(files: List<CloudFile>): JSONArray = JSONArray().apply {
        files.forEach { put(it.listingJson()) }
    }
}
