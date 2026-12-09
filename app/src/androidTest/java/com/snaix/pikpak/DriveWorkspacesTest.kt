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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveWorkspacesTest {
    @Test fun twoTabsRestoreTheirOwnFolderSortFilterAndAnchor() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        WorkspaceFixtureApplication(context).use { fixture ->
            withContext(Dispatchers.Main) {
                fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
                val history = TransferHistory(fixture)
                val api = DirectoryFixture()
                history.authenticate("workspace-a@example.invalid") {}
                val first = CloudModel(fixture, api, transferHistory = history)
                val (tabA, tabB) = try {
                    first.ready()
                    first.openFolder(first.entries.single { it.id == "A" })
                    first.ready()
                    first.applyPresentation(DrivePresentation(sort = FileSort.Name, descending = false))
                    first.editQuery("alpha")
                    first.createWorkspaceTab(DriveWorkspaceAnchor(2, -5, "alpha-first"))
                    val a = first.driveWorkspaces.tabs.first()
                    assertNotEquals(a.id, first.driveWorkspaces.active)
                    assertTrue(first.back())
                    first.ready()
                    first.openFolder(first.entries.single { it.id == "B" })
                    first.ready()
                    first.applyPresentation(DrivePresentation(sort = FileSort.Size, descending = true))
                    first.editQuery("beta")
                    first.saveWorkspaceAnchor(first.location, DriveWorkspaceAnchor(3, -9, "beta-first"))
                    val b = checkNotNull(first.driveWorkspaces.activeTab())
                    first.selectWorkspaceTab(a.id)
                    first.ready()
                    assertEquals("A", first.folder.id)
                    assertEquals("alpha", first.query)
                    assertEquals(FileSort.Name, first.presentation.sort)
                    assertEquals(a.anchor, first.workspaceAnchor(first.location))
                    first.selectWorkspaceTab(b.id)
                    first.ready()
                    a to b
                } finally {
                    first.viewModelScope.cancel()
                }

                val restored = CloudModel(fixture, api, transferHistory = history)
                try {
                    restored.ready()
                    assertEquals(tabB.id, restored.location.workspaceTabId)
                    assertEquals("B", restored.folder.id)
                    assertEquals("beta", restored.query)
                    assertEquals(FileSort.Size, restored.presentation.sort)
                    assertEquals(tabB.anchor, restored.workspaceAnchor(restored.location))
                } finally {
                    restored.viewModelScope.cancel()
                }

                api.hasB = false
                val missing = CloudModel(fixture, api, transferHistory = history)
                try {
                    withTimeout(10_000) {
                        missing.observe {
                            missing.signedIn && !missing.loading && missing.hasDriveListing &&
                                missing.location.workspaceTabId == tabB.id && missing.folder.id.isEmpty()
                        }.first { it }
                    }
                    assertNull(missing.workspaceAnchor(missing.location))
                    assertEquals("", missing.query)
                    assertEquals(tabA.route, missing.driveWorkspaces.tabs.first().route)
                } finally {
                    missing.viewModelScope.cancel()
                }

                history.authenticate("workspace-b@example.invalid") {}
                val other = CloudModel(fixture, api, transferHistory = history)
                try {
                    other.ready()
                    assertTrue(other.driveWorkspaces.tabs.isEmpty())
                    assertNull(other.location.workspaceTabId)
                } finally {
                    other.viewModelScope.cancel()
                }
            }
        }
    }

    @Test fun spaceReaderHandlesLegacyTotalsAndRestartsChangedPages() {
        val legacy = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any {
                assertEquals("folder_stats_cached", operation)
                return JSONObject().put("A", JSONObject().put("bytes", "0").put("is_empty", true))
            }
        }
        val subtotal = legacy.readDriveSpace("A", DriveSpaceView.Tree, null, 0)
        assertEquals(DriveSpaceCoverage.Partial, subtotal.coverage)
        assertEquals(0UL, subtotal.bytes)
        assertTrue(subtotal.rows.isEmpty())
        assertEquals(DriveSpaceCoverage.Unknown, legacy.readDriveSpace("missing", DriveSpaceView.Tree, null, 0).coverage)
        val offsets = mutableListOf<Any?>()
        val indexed = object : Gateway {
            override val supportsDriveSpace = true
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any {
                assertEquals("drive_space", operation)
                val query = args.toMap()
                offsets += query["offset"]
                val first = query["snapshot"] == "old"
                return JSONObject().put("coverage", "complete").put("bytes", "42")
                    .put("empty", false).put("snapshot", "new").put("snapshot_changed", first)
                    .put("rows", if (first) JSONArray() else JSONArray(listOf(JSONObject()
                        .put("id", "one").put("name", "one").put("parent", "A")
                        .put("folder", false).put("bytes", "42").put("empty", false))))
            }
        }
        val current = indexed.readDriveSpace("A", DriveSpaceView.Largest, "old", 40)
        assertEquals(listOf<Any?>(40, 0), offsets)
        assertEquals("new", current.snapshot)
        assertTrue(current.restarted)
        assertEquals("one", current.rows.single().id)
    }

    private suspend fun CloudModel.ready() = withTimeout(10_000) { observe { signedIn && !loading && hasDriveListing }.first { it } }

    private class DirectoryFixture : Gateway {
        @Volatile var hasB = true
        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
            val params = args.toMap()
            return when (operation) {
                "init" -> true
                "info" -> when (val id = params["id"]) {
                    "A" -> folder("A")
                    "B" -> if (hasB) folder("B") else throw CloudError("not_found", "Fixture directory was removed")
                    else -> error("Unexpected fixture info: $id")
                }
                "files" -> when (params["parent"]) {
                    "A" -> JSONArray(listOf(file("alpha-first", "A")))
                    "B" -> if (hasB) JSONArray(listOf(file("beta-first", "B"))) else throw CloudError("not_found", "Fixture directory was removed")
                    else -> JSONArray(listOfNotNull(folder("A"), folder("B").takeIf { hasB }))
                }
                "account" -> JSONObject()
                else -> null
            }
        }

        private fun folder(id: String) = JSONObject().put("id", id).put("name", id)
            .put("kind", "drive#folder").put("parent_id", "")

        private fun file(id: String, parent: String) = JSONObject().put("id", id).put("name", id)
            .put("kind", "drive#file").put("parent_id", parent).put("size", "1")
    }
}
