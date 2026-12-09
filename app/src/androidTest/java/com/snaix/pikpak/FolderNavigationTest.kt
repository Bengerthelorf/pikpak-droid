package com.snaix.pikpak

import android.content.Intent
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FolderNavigationTest {
    @Test fun legacyFolderHistoryKeepsPathHintsAndPrunesOnlyTheOwningAccount() {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { app ->
            val shelf = FolderRoute(listOf(Folder("shelf", "Shelf")))
            val book = FolderRoute(shelf.folders + Folder("book", "Book"))
            seedFolderHistory(app, "a", pinned = listOf(book))
            val first = FolderShortcuts(app)
            first.visit("a", shelf)
            first.visit("a", book)
            first.rememberTarget("a", shelf)
            first.rememberTarget("b", book)
            val reopened = FolderShortcuts(app)
            assertEquals(listOf(book, shelf), reopened.load("a").visited)
            assertEquals(listOf(shelf), reopened.load("a").targets)
            assertEquals(listOf(book), reopened.load("a").pinned)
            assertTrue(reopened.load("b").visited.isEmpty())
            reopened.prune("a", setOf("shelf"))
            assertEquals(FolderShortcutsSnapshot(), reopened.load("a"))
            assertEquals(listOf(book), reopened.load("b").targets)
        }
    }

    @Test fun indexedTargetPagesKeepSameNamesAndLegacyScopeIsExplicit() = fixture { model, api, app, owner ->
        seedFolderHistory(app, owner, pinned = listOf(FolderRoute(listOf(Folder("right", "Right")))),
            visited = listOf(FolderRoute(listOf(Folder("left", "Left")))))
        api.supportsFilteredDriveSearch = true
        val root = FolderRoute(emptyList())
        val first = model.readFolderTargets("Same", root, null, setOf("source"))
        assertTrue(first.indexed)
        assertEquals(listOf("same-a"), first.files.map { it.file.id })
        assertEquals(listOf("left", "same-a"), first.files.single().path?.folders?.map(Folder::id))
        val second = model.readFolderTargets("Same", root, checkNotNull(first.next), emptySet())
        assertEquals(listOf("same-b"), second.files.map { it.file.id })
        assertEquals(listOf("right", "same-b"), second.files.single().path?.folders?.map(Folder::id))
        assertEquals(listOf("Left", "Same"), model.reviewFolderTarget("same-a", emptySet()).folders.map(Folder::name))
        assertEquals(listOf("Right", "Same"), model.reviewFolderTarget("same-b", emptySet()).folders.map(Folder::name))
        api.supportsFilteredDriveSearch = false
        val scoped = model.readFolderTargets("Same", FolderRoute(listOf(Folder("right", "Right"))), null, emptySet())
        assertFalse(scoped.indexed)
        assertEquals("same-b", scoped.files.single().file.id)
        assertEquals(listOf("right", "same-b"), scoped.files.single().path?.folders?.map(Folder::id))
    }

    @Test fun relocationRejectsDescendantsAndChangedPathsBeforeAnyWrite() = fixture { model, api, _, _ ->
        val picked = CloudFile("source", "Source", folder = true)
        val old = model.reviewFolderTarget("same-a", setOf(picked.id))
        api.moveLeft = "source"
        model.relocateTo(listOf(picked), "copy", old, "Confirm copy", "Done")
        await(model) { model.busy == null }
        assertTrue(api.writes.isEmpty())
        api.moveLeft = "right"
        model.relocateTo(listOf(picked), "move", old, "Confirm move", "Done")
        await(model) { model.busy == null }
        assertTrue(api.writes.isEmpty())
        val checked = model.reviewFolderTarget("same-a", setOf(picked.id))
        model.relocateTo(listOf(picked), "copy", checked, "Confirm copy", "Done")
        await(model) { model.busy == null && !model.loading }
        assertEquals(listOf("copy" to "same-a"), api.writes)
        withTimeout(5_000) {
            while (model.folderShortcuts().targets.isEmpty()) delay(20)
        }
        assertEquals(listOf(checked), model.folderShortcuts().targets)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun sameNamePickerShowsBothPathsBeforeSendingTheChosenId() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        WorkspaceFixtureApplication(context).use { app ->
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            val history = TransferHistory(app).apply { authenticate("picker-fixture@example.invalid") {} }
            val api = FixtureGateway().apply { supportsFilteredDriveSearch = true; duplicateFirstPage = true }
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
                val model = screen.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(app, api, transferHistory = history) }
                    })["target-picker-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                }
                fun visibleText() = WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>()
                    .flatMap { it.descendants.toList() }.filterIsInstance<TextView>().filter(View::isShown)
                fun awaitUi(label: String, test: (MainActivity) -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 10_000
                    while (SystemClock.elapsedRealtime() < deadline) {
                        if (screen.onActivity(test)) return
                        SystemClock.sleep(20)
                    }
                    error("Expected $label")
                }
                awaitUi("ready workspace") { model.signedIn && !model.loading }
                screen.onActivity { activity ->
                    val source = CloudFile("source", "Source", folder = true)
                    FolderRelocationPicker(activity, model, CloudActions(activity, model), listOf(source),
                        "copy", activity.getString(R.string.ui_copy)).browse()
                }
                awaitUi("find folders action") { activity ->
                    visibleText().firstOrNull { it.text.toString() == activity.getString(R.string.folder_target_search) }
                        ?.performClick() == true
                }
                awaitUi("target search field") {
                    visibleText().filterIsInstance<TextInputEditText>().firstOrNull()?.let { it.setText("Same"); true } == true
                }
                awaitUi("two same-name results with canonical paths") {
                    visibleText().any { it.text.contains("Left / Same") } && visibleText().any { it.text.contains("Right / Same") }
                }
                screen.onActivity {
                    val row = visibleText().first { it.text.contains("Right / Same") }
                    val list = generateSequence<View>(row) { it.parent as? View }.filterIsInstance<ListView>().first()
                    val position = list.getPositionForView(row)
                    check(list.performItemClick(row, position, list.adapter.getItemId(position)))
                }
                awaitUi("review shows the selected path") { activity ->
                    visibleText().any { it.text.toString() == activity.getString(R.string.ui_cloud_drive) + " / Right / Same" }
                }
                screen.onActivity { activity ->
                    assertTrue(api.writes.isEmpty())
                    val button = visibleText().first { it.id == android.R.id.button1 && it.text.toString() == activity.getString(R.string.ui_copy) }
                    check(button.performClick())
                }
                awaitUi("one copy to the chosen destination") { model.busy == null && api.writes.size == 1 }
                assertEquals(listOf("copy" to "same-b"), api.writes)
            }
        }
    }

    private fun fixture(run: suspend (CloudModel, FixtureGateway, WorkspaceFixtureApplication, String) -> Unit) = runBlocking {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { app ->
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            val history = TransferHistory(app).apply { authenticate("browse-fixture@example.invalid") {} }
            val owner = checkNotNull(history.verifiedAccountScope())
            val api = FixtureGateway()
            withContext(Dispatchers.Main) {
                val model = CloudModel(app, api, transferHistory = history)
                try {
                    await(model) { model.signedIn && !model.loading }
                    run(model, api, app, owner)
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        }
    }

    private suspend fun await(model: CloudModel, ready: () -> Boolean) {
        withTimeout(10_000) { model.observe(ready).first { it } }
    }

    private fun seedFolderHistory(context: Context, owner: String, pinned: List<FolderRoute>,
                                  visited: List<FolderRoute> = emptyList()) {
        fun routes(values: List<FolderRoute>) = JSONArray(values.map { route ->
            JSONArray(route.folders.map { JSONObject().put("id", it.id).put("name", it.name) })
        })
        val directory = File(context.noBackupFilesDir, "folder-shortcuts-v1").apply { mkdirs() }
        File(directory, digestKey(owner) + ".json").writeText(JSONObject().put("owner", owner)
            .put("pinned", routes(pinned)).put("visited", routes(visited)).put("targets", JSONArray()).toString())
    }

    private class FixtureGateway : Gateway {
        @Volatile override var supportsFilteredDriveSearch = false
        @Volatile var moveLeft: String? = null
        @Volatile var duplicateFirstPage = false
        val writes = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()

        private val names = linkedMapOf("source" to "Source", "left" to "Left", "right" to "Right",
            "same-a" to "Same", "same-b" to "Same")
        private fun parent(id: String) = when (id) {
            "same-a" -> moveLeft ?: "left"
            "same-b" -> "right"
            else -> ""
        }

        private fun row(id: String) = JSONObject().put("id", id).put("name", names.getValue(id))
            .put("parent_id", parent(id)).put("kind", "Folder")

        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
            val values = args.toMap()
            return when (operation) {
                "init" -> true
                "files" -> JSONArray(names.keys.filter { parent(it) == values["parent"] }.map(::row))
                "info" -> row(values["id"] as String)
                "drive_search_filtered" -> {
                    check((values["filters"] as JSONObject).getBoolean("directories_only"))
                    check(values["limit"] == 24)
                    val first = values["after"] == null
                    val files = when {
                        duplicateFirstPage -> listOf(row("same-a"), row("same-b"))
                        first -> listOf(row("same-a"), row("source"))
                        else -> listOf(row("same-b"))
                    }
                    JSONObject().put("count", if (duplicateFirstPage) 2 else 3).put("has_next", first && !duplicateFirstPage)
                        .put("files", JSONArray(files))
                        .put("checked_at", System.currentTimeMillis() / 1_000)
                        .put("snapshot", "a".repeat(32)).put("snapshot_changed", false)
                }
                "move", "copy" -> {
                    writes += operation to (values["parent"] as String)
                    null
                }
                else -> error("Unexpected request $operation")
            }
        }
    }
}
