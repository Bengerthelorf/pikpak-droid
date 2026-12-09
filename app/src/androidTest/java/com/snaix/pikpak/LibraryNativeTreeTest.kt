package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LibraryNativeTreeTest {
    @Test fun pinnedPagesDeltaResetAndNewerVisit() = runBlocking {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { app ->
            val cache = DriveListingCache(app)
            var revision = "one"
            var pages = 0
            val folder = CloudFile("sub","Nested",true,parentId="root")
            val video = CloudFile("a","First.mkv",false,parentId="sub")
            val replacement = video.copy(id="b",name="Second.mkv")
            val api = object : Gateway {
                override val supportsMediaIndex = true
                override fun call(operation: String,vararg args: Pair<String,Any?>): Any? {
                    val page = JSONObject().put("state","ready").put("revision",revision)
                    if (operation == "drive_media_index_version") return page
                    if (operation == "drive_list_cached") return JSONArray().put(video.listingJson())
                    val fields = args.toMap()
                    assertEquals(revision,fields["revision"])
                    assertEquals("root",fields["folder_id"])
                    pages++
                    if (operation == "drive_media_index_delta") {
                        if (revision == "reset") return page.put("state","reset_required")
                        return page.put("removed_ids",JSONArray().put("a"))
                            .put("entries",JSONArray().put(replacement.listingJson()))
                    }
                    assertEquals("drive_media_index_snapshot",operation)
                    if (revision == "reset") return page.put("entries",JSONArray())
                    return if (fields["after"] == null) page.put("entries",JSONArray().put(folder.listingJson()))
                        .put("next_after","next") else page.put("entries",JSONArray().put(video.listingJson()))
                }
            }
            val root = LibrarySource(Folder("root","Root"))
            val first = checkNotNull(api.nativeLibraryTree("owner",root,cache))
            assertEquals(listOf(video),first.snapshot.files)
            val prior = root.copy(files=first.snapshot.files,folderParents=first.snapshot.folderParents,indexRevision="one")
            assertEquals(first,api.nativeLibraryTree("owner",prior,cache))
            assertEquals(2,pages)
            revision = "two"
            assertEquals(listOf(replacement),api.nativeLibraryTree("owner",prior,cache)?.snapshot?.files)
            assertEquals(3,pages)
            revision = "reset"
            assertEquals(emptyList<CloudFile>(),api.nativeLibraryTree("owner",prior,cache)?.snapshot?.files)
            revision = "one"
            cache.write("owner","sub",emptyList(),cache.beginRead())
            assertNull(api.nativeLibraryTree("owner",prior,cache))
            assertEquals(emptyList<CloudFile>(),cache.read("owner","sub"))
        }
    }
}
