package com.snaix.pikpak

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class WidgetShareFollowTest {
    @Test fun launcherPreviewShowsAnExampleWithoutAnAccount() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        val export = InstrumentationRegistry.getArguments().getString("exportWidgetPreview") == "yes"
        for (language in listOf("en", "zh-Hans", "zh-Hant")) {
            val config = android.content.res.Configuration(app.resources.configuration).apply {
                setLocale(java.util.Locale.forLanguageTag(language))
                fontScale = 1f
            }
            val context = app.createConfigurationContext(config)
            runner.runOnMainSync {
                val view = WorkspaceWidget.preview(context).apply(context, FrameLayout(context))
                fun pixels(dp: Int) = (dp * context.resources.displayMetrics.density).toInt()
                fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(pixels(dp), View.MeasureSpec.EXACTLY)
                view.measure(exact(320), exact(216))
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                assertTrue(view.findViewById<TextView>(R.id.widget_title).text.isNotBlank())
                assertTrue(view.findViewById<ImageView>(R.id.widget_artwork).drawable != null)
                assertTrue(view.findViewById<android.widget.ProgressBar>(R.id.widget_progress).progress in 1..999)
                if (export) {
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(android.graphics.Canvas(bitmap))
                    java.io.File(app.cacheDir, "preview-$language.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    bitmap.recycle()
                }
            }
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = ShareInput("https://mypikpak.com/s/fixture-share/fixture-anchor", "fixture-only-passcode")
    private val path = listOf(Folder("first-folder", "Initial folder"))
    private val route = FollowShareRoute(source, path)

    @Test fun widgetHasOneProviderAndRendersResponsiveResumeCards() {
        val component = ComponentName(context, WorkspaceWidgetProvider::class.java)
        @Suppress("DEPRECATION")
        val registered = context.packageManager.getReceiverInfo(component, PackageManager.GET_META_DATA)
        assertFalse(registered.exported)
        assertEquals(R.xml.workspace_widget, registered.metaData.getInt("android.appwidget.provider"))
        val key = UUID.randomUUID().toString()
        val route = WorkspaceWidget.intent(context, 45, key)
        assertEquals(MainActivity::class.java.name, route.component?.className)
        assertEquals(WorkspaceWidget.ACTION, route.action)
        assertEquals(listOf("45", key), route.data?.pathSegments)
        assertNull(route.extras)
        assertNull(WorkspaceWidget.samsungExpanded(Bundle()))
        assertEquals(false, WorkspaceWidget.samsungExpanded(Bundle().apply {
            putInt("semAppWidgetRowSpan", 2)
            putInt(android.appwidget.AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 218)
        }))
        assertEquals(true, WorkspaceWidget.samsungExpanded(Bundle().apply { putInt("semAppWidgetRowSpan", 4) }))

        val cards = (1..3).map { index ->
            val file = CloudFile("id-$index", "Fixture $index.mkv", false)
            val clip = Bitmap.createBitmap(48, 28, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            WidgetPlayback(file, WatchRecord(null, file.id, file.name, 32_180, 48_060, null), "Fixture $index",
                artwork = clip.takeIf { index == 1 })
        }
        val keys = cards.associate { it.file.id to UUID.randomUUID().toString() }
        launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
            screen.onActivity { activity ->
                // A real launcher inflates platform Views. AppCompat's Activity inflater would
                // substitute an AppCompatImageView whose override is not remotely callable.
                val host = android.view.ContextThemeWrapper(context, R.style.AppTheme)
                val root = FrameLayout(host)
                for (expanded in listOf(false, true)) {
                    val view = WorkspaceWidget.views(host, 45, cards, keys, R.string.widget_no_resume, expanded).apply(host, root)
                    val title = view.findViewById<TextView>(R.id.widget_title)
                    assertEquals("Fixture 1", title.text.toString())
                    assertTrue(view.findViewById<ImageView>(R.id.widget_artwork).drawable != null)
                    val progress = view.findViewById<android.widget.ProgressBar>(R.id.widget_progress)
                    assertEquals(libraryProgressValue(32_180, 48_060), progress.progress)
                    if (expanded) {
                        assertEquals("Fixture 2", view.findViewById<TextView>(R.id.widget_entry_one_title).text.toString())
                        assertEquals("Fixture 3", view.findViewById<TextView>(R.id.widget_entry_two_title).text.toString())
                    }
                    WorkspaceWidget.views(host, 45, emptyList(), emptyMap(), R.string.widget_unlock, expanded).reapply(host, view)
                    assertEquals(View.GONE, view.findViewById<View>(R.id.widget_content).visibility)
                    assertEquals("", title.text.toString())
                    if (expanded) assertEquals("", view.findViewById<TextView>(R.id.widget_entry_one_title).text.toString())
                    assertEquals(activity.getString(R.string.widget_unlock),
                        view.findViewById<TextView>(R.id.widget_placeholder).text.toString())
                }
            }
        }
    }

    @Test fun widgetResolvesOnlyItsExactAccountFileAndRevokesStaleGrants() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val routes = WidgetRoutes(fixture)
            val a = AccountProfile("a", null, "owner-a")
            val b = AccountProfile("b", null, "owner-b")
            val first = routes.update(42, a, setOf("video-a", "video-b")).getValue("video-a")
            assertEquals("video-a", WidgetRoutes(fixture).verify(42, first, a))
            assertNull(routes.verify(42, first, b))
            assertNull(routes.verify(43, first, a))
            routes.update(42, a, setOf("video-b"))
            assertNull(routes.verify(42, first, a))
            val next = routes.update(42, b, setOf("video-a")).getValue("video-a")
            assertNotEquals(first, next)
            routes.clear()
            assertNull(routes.verify(42, next, b))
        }
    }

    @Test fun widgetFindsDurableCheckpointsAndExcludesFinishedItems() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val owner = AccountProfile("a", null, "scope-a")
            val video = QueueVideo("clip-a", "A Film (2024).mkv", "movies")
            val finished = QueueVideo("clip-b", "B Film (2024).mkv", "movies")
            val classified = QueueVideo("clip-c", "QA-142.mkv", "private")
            val onlyAdultSources = QueueVideo("clip-d", "Example.mkv", "private")
            val history = WatchHistory(fixture)
            assertTrue(history.checkpointDevice(owner.dataScope, video, 21_800, 54_000, ended = false))
            assertTrue(history.checkpointDevice(owner.dataScope, finished, 54_000, 54_000, ended = true))
            assertTrue(history.checkpointDevice(owner.dataScope, classified, 21_800, 54_000, ended = false))
            assertTrue(history.checkpointDevice(owner.dataScope, onlyAdultSources, 21_800, 54_000, ended = false))
            val match = ThePornDbMatch("fixture", "QA-142", "Example", "", "", null, "", emptyList(), emptyList(), null)
            assertTrue(ThePornDbMatchStore(fixture).bind(owner.dataScope, classified.id, match, ThePornDbConfigStore.revision.value))
            MediaLibraryStore(fixture).edit(owner.dataScope) { data ->
                data.copy(sources = listOf(LibrarySource(Folder("private", "Private"), files = listOf(onlyAdultSources.file()),
                    metadata = LibraryMetadataPolicy(sourceIds = listOf(LibraryMetadataProvider.MetaTube.id)))))
            }
            val cards = WidgetLibrary(fixture).cards(owner)
            assertEquals(listOf(video.id), cards.map { it.file.id })
            assertEquals(21_800L, WidgetLibrary(fixture).find(owner, video.id)?.record?.resumeMs)
            assertNull(WidgetLibrary(fixture).find(owner, classified.id))
            assertNull(WidgetLibrary(fixture).find(owner.copy(dataScope = "scope-b"), video.id))
        }
    }

    @Test fun shareRequiresTheSameAnchorAndCompleteChildListings() = runBlocking {
        val calls = mutableListOf<Pair<String, Map<String, Any?>>>()
        suspend fun read(operation: String, values: List<Pair<String, Any?>>): Any {
            val args = values.toMap()
            calls.add(operation to args)
            return if (operation == "share_open") {
                assertEquals(source.link, args["url"])
                assertEquals(source.accessCode, args["code"])
                opened(source.link, rows(file("first-folder", "Folder", folder = true), file("outside", "Outside")))
            } else {
                assertEquals("fixture-session-token", args["token"])
                when (args["parent"]) {
                    "first-folder" -> rows(file("deep", "A subfolder", folder = true), file("first", "First"))
                    "deep" -> rows(file("second", "Second"))
                    else -> error("Read outside the followed subtree")
                }
            }
        }
        assertEquals(setOf("first", "second"), snapshotFollowShare(route, ::read))
        assertEquals(listOf(null, "first-folder", "deep"), calls.map { it.second["parent"] })
        val bad = runCatching {
            snapshotFollowShare(route) { operation, args ->
                if (args.toMap()["parent"] == "deep") JSONObject().put("partial", true).put("files", rows(file("second", "Second")))
                else read(operation, args)
            }
        }.exceptionOrNull()
        assertTrue(bad is FollowShareIncomplete)
        val missing = runCatching {
            snapshotFollowShare(route) { _, _ -> opened(source.link, rows(file("outside", "Outside"))) }
        }.exceptionOrNull()
        assertTrue(missing is FollowShareUnavailable)
        val changed = runCatching {
            snapshotFollowShare(route) { _, _ -> opened("other-share", rows(file("outside", "Outside"))) }
        }.exceptionOrNull()
        assertTrue(changed is FollowShareIncomplete)
    }

    @Test fun firstScanRenameFailureRestartAndUnfollowCannotDuplicateNotices() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val owner = UUID.randomUUID().toString()
            val store = FollowedShares(fixture)
            try {
                assertTrue(store.follow(owner, route))
                val baseline = store.list(owner).single()
                assertNull(store.apply(owner, baseline, FollowShareStatus.Current, setOf("one", "two")))
                val saved = FollowedShares(fixture)
                assertEquals(setOf("one", "two"), saved.list(owner).single().seen)
                assertTrue(saved.list("different-account").isEmpty())
                val raw = fixture.noBackupFilesDir.listFiles().orEmpty().single { it.name.startsWith("share-follow-") }.readText()
                assertFalse(raw.contains(source.accessCode.orEmpty()))
                assertFalse(raw.contains("Initial folder"))
                assertFalse(raw.contains("fixture-anchor"))
                assertNull(saved.apply(owner, baseline, FollowShareStatus.Incomplete, null))
                assertEquals(setOf("one", "two"), saved.list(owner).single().seen)
                assertNull(saved.apply(owner, baseline, FollowShareStatus.Current, setOf("two")))
                val new = saved.apply(owner, baseline, FollowShareStatus.Current, setOf("one", "two", "new"))
                assertEquals(1, new?.count)
                assertNull(FollowedShares(fixture).apply(owner, baseline, FollowShareStatus.Current, setOf("new", "two", "one")))
                val overlapping = FollowShareRoute(source, emptyList())
                assertTrue(saved.follow(owner, overlapping))
                val overlap = saved.list(owner).single { it.route.key == overlapping.key }
                assertNull(saved.apply(owner, overlap, FollowShareStatus.Current, setOf("one")))
                assertNull(saved.apply(owner, overlap, FollowShareStatus.Current, setOf("one", "new")))
                saved.remove(owner, overlapping.key)
                saved.remove(owner, route.key)
                assertNull(saved.apply(owner, baseline, FollowShareStatus.Current, setOf("late")))
                assertTrue(saved.list(owner).isEmpty())
            } finally { store.clear(owner) }
        }
    }

    @Test fun modelReopensTheFollowedFolderAndSeparatesUnavailableFromIncomplete() = runBlocking {
        WorkspaceFixtureApplication(context).use { fixture ->
            val history = TransferHistory(fixture).apply { authenticate("${UUID.randomUUID()}@example.invalid") { } }
            val owner = checkNotNull(history.verifiedAccountScope())
            val store = FollowedShares(fixture)
            var mode = "normal"
            val gateway = object : Gateway {
                override val supportsShareBrowsing = true
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                    val values = args.toMap()
                    return when (operation) {
                        "init" -> true
                        "account", "user_info", "about" -> JSONObject()
                        "files", "favorites", "shares" -> rows()
                        "share_open" -> {
                            assertEquals(source.link, values["url"])
                            if (mode == "revoked") throw CloudError("share", "Synthetic share rejected")
                            opened(source.link, rows(file("first-folder", "Renamed in share", folder = true)))
                        }
                        "share_folder" -> when {
                            values["parent"] != "first-folder" -> error("Unexpected path")
                            mode == "partial" -> JSONObject().put("partial", true)
                            else -> rows(file("first", "File"))
                        }
                        else -> error("Unexpected call $operation")
                    }
                }
            }
            val model = withContext(Dispatchers.Main) { CloudModel(fixture, gateway, transferHistory = history) }
            try {
                await(model, "restore the synthetic account") { model.signedIn }
                withContext(Dispatchers.Main) { model.openShare(source.link, source.accessCode.orEmpty()) }
                await(model, "open the share anchor") { model.page == Page.SharedFiles }
                withContext(Dispatchers.Main) { model.openFolder(model.entries.single()) }
                await(model, "open the selected share folder") { model.location.folder?.id == "first-folder" && !model.loading }
                withContext(Dispatchers.Main) {
                    val access = checkNotNull(model.playbackAccess())
                    val selected = checkNotNull(model.currentFollowShare())
                    assertEquals(route.key, selected.key)
                    model.addFollowedShare(selected, access)
                }
                await(model, "persist the watch") { model.busy == null }
                withContext(Dispatchers.Main) {
                    model.scanFollowedShares(owner)
                    assertEquals(setOf("first"), store.list(owner).single().seen)
                    mode = "partial"
                    model.scanFollowedShares(owner)
                    assertEquals(FollowShareStatus.Incomplete, store.list(owner).single().status)
                    mode = "revoked"
                    model.scanFollowedShares(owner)
                    assertEquals(FollowShareStatus.Unavailable, store.list(owner).single().status)
                    assertEquals(setOf("first"), store.list(owner).single().seen)
                    mode = "normal"
                    model.open(Page.Shares)
                    model.openFollowedShare(store.list(owner).single(), checkNotNull(model.playbackAccess()))
                }
                await(model, "reopen the original subtree") { model.location.folder?.id == "first-folder" && !model.loading }
                withContext(Dispatchers.Main) {
                    assertEquals("Renamed in share", model.location.title)
                    assertEquals(Page.SharedFiles, model.location.parent?.page)
                    assertEquals("first", model.entries.single().id)
                }
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
                store.clear(owner)
            }
        }
    }

    @Test fun encryptedBaselineSurvivesAnInstrumentationProcessRestart() {
        val arguments = InstrumentationRegistry.getArguments()
        val phase = arguments.getString("shareFollowPhase")
        assumeTrue("Run seed and reopen in distinct instrumentation processes", phase == "seed" || phase == "reopen")
        val nonce = checkNotNull(arguments.getString("shareFollowNonce"))
        check(UUID.fromString(nonce).toString() == nonce)
        val folder = File(context.cacheDir, "share-follow-restart-$nonce")
        val fixture = WorkspaceFixtureApplication(context, folder)
        val store = FollowedShares(fixture)
        val marker = File(fixture.noBackupFilesDir, "seed-pid")
        if (phase == "seed") {
            assertTrue(store.follow(nonce, route))
            val watch = store.list(nonce).single()
            assertNull(store.apply(nonce, watch, FollowShareStatus.Current, setOf("before-restart")))
            marker.writeText(Process.myPid().toString())
        } else try {
            assertNotEquals(marker.readText().toInt(), Process.myPid())
            val watch = store.list(nonce).single()
            assertEquals(setOf("before-restart"), watch.seen)
            assertNull(store.apply(nonce, watch, FollowShareStatus.Current, setOf("before-restart")))
            assertEquals(1, store.apply(nonce, watch, FollowShareStatus.Current, setOf("before-restart", "after-restart"))?.count)
            assertNull(store.apply(nonce, watch, FollowShareStatus.Current, setOf("before-restart", "after-restart")))
        } finally {
            store.clear(nonce)
            fixture.close()
        }
    }


    private suspend fun await(model: CloudModel, step: String, ready: () -> Boolean) {
        check(withTimeoutOrNull(8_000) { model.observe(ready).first { it } } == true) { "Could not $step" }
    }

    private fun opened(handle: String, data: JSONArray) =
        JSONObject().put("share", handle).put("token", "fixture-session-token").put("files", data)

    private fun rows(vararg entries: JSONObject) = JSONArray(entries.toList())
    private fun file(id: String, name: String, folder: Boolean = false) = JSONObject()
        .put("id", id).put("name", name).put("kind", if (folder) "drive#folder" else "drive#file")
}
