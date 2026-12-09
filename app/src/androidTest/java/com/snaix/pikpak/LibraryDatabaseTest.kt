package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LibraryDatabaseTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun failedImportRollsBackAndRetriesWithoutDeletingOriginal() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val db = LibraryDatabase.get(fixture)
            val original = File(fixture.noBackupFilesDir,"old.json").apply { parentFile!!.mkdirs(); writeText("{}") }
            assertTrue(runCatching {
                db.records("a","migration") { rows ->
                    rows.put("test","partial",JSONObject())
                    error("invalid legacy data")
                }
            }.isFailure)
            assertTrue(original.exists())
            val rows = db.records("a","migration") { listOf(original) }
            assertTrue(rows.texts("test").isEmpty())
            assertFalse(original.exists())
            db.records("a","migration") { error("must not import twice") }
        }
    }

    @Test fun retainedMetadataAndManualLinksSurviveCapacityAndCacheClear() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val catalog = TmdbCatalog(fixture)
            val epoch = TmdbCatalog.revision.value
            repeat(270) { i ->
                val work = TmdbWork(i+1,TmdbKind.Movie,"Movie $i",2000,"",null)
                assertTrue(catalog.bind("a","en-US",setOf("$i"),work,epoch))
                catalog.saveDocument("a","en-US","person-$i",JSONObject().put("id",i),epoch)
            }
            assertEquals(270,catalog.library("a","en-US").works.size)
            assertEquals(0,catalog.document("a","en-US","person-0",epoch)?.getInt("id"))
            assertTrue(catalog.library("b","en-US").links.isEmpty())
            catalog.clearCache("a")
            assertEquals(270,catalog.library("a","en-US").manualFiles.size)
            assertTrue(catalog.library("a","en-US").works.isEmpty())
        }
    }

    @Test fun groupingReopensAndSearchIsScoped() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val db = LibraryDatabase.get(fixture)
            val files = listOf("S01E01","S02E01").map { CloudFile(it,"銀河 Example $it.mkv",false,parentId="root") }
            val account = LibraryAccount(listOf(LibrarySource(Folder("root","Root"),files=files)))
            fun load() = LibraryGrouping(db).resolve("a",account,emptyMap(),emptyMap())
            val works = load()
            assertEquals(account.works(emptyMap()),works)
            assertEquals(works,load())
            val data = LibraryPresentation("a",account.sources,works,emptyMap(),emptyMap(),false)
            db.index(data,"",emptyMap())
            assertTrue(db.search("a","銀")!!.second.isNotEmpty())
            assertTrue(db.search("a","Example")!!.second.isNotEmpty())
            assertTrue(db.search("b","Example")!!.second.isEmpty())
            db.index(data.copy(works=emptyList()),"",emptyMap())
            assertTrue(db.search("a","Example")!!.second.isEmpty())
        }
    }

    @Test fun interruptedRunRetainsOnlyCommittedTasksForThisAccount() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val db = LibraryDatabase.get(fixture)
            val first = LibraryCheckpoint(db, "a")
            val run = first.begin("run1", "root")
            first.record(run, "matched", LibraryCacheOutcome.Matched)
            first.record(run, "retry", LibraryCacheOutcome.Unavailable)
            assertNull(LibraryCheckpoint(db, "b").pending())
            val reopened = LibraryCheckpoint(db, "a")
            assertEquals(run, reopened.begin("restart", null))
            assertEquals(mapOf("matched" to LibraryCacheOutcome.Matched), reopened.completed(run))
            val other = reopened.begin("run2", "other")
            first.record(run, "late", LibraryCacheOutcome.Checked)
            first.finish(run)
            assertEquals(other, reopened.pending())
            assertTrue(reopened.completed(other).isEmpty())
            reopened.finish(other)
            assertNull(reopened.pending())
        }
    }

    @Test fun incrementalGroupsFollowLinksSplitsAndKeepUnrelatedWorks() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val db = LibraryDatabase.get(fixture)
            val files = listOf("Alpha S01E01", "Beta S02E01", "Other (2020)").mapIndexed { i, name ->
                CloudFile(i.toString(), "$name.mkv", false, parentId = "root")
            }
            val account = LibraryAccount(listOf(LibrarySource(Folder("root", "Root"), files = files)))
            val links = listOf("0", "1").associateWith { TmdbWork(10, TmdbKind.Tv, "Show", 2020, "", null).identity }
            val first = db.grouping.resolve("a", account, emptyMap(), emptyMap())
            val merged = db.grouping.resolve("a", account, emptyMap(), links)
            assertEquals(account.works(emptyMap(), links), merged)
            assertSame(first.last(), merged.last())
            assertEquals(first, db.grouping.resolve("a", account, emptyMap(), emptyMap()))
            assertEquals(first, LibraryGrouping(db).resolve("a", account, emptyMap(), emptyMap()))
        }
    }
}
