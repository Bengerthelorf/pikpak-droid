package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SavedDriveSearchesTest {
    @Test fun restoredPresetsAndDeletionStayWithinTheAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        WorkspaceFixtureApplication(context).use { app ->
            val ownerA = "search-fixture-owner-a"
            val ownerB = "search-fixture-owner-b"
            val a = SavedDriveSearch("媒体", "", DriveSearchScope.EntireDrive, DriveSearchFilters(
                types = setOf(FileCategory.Video, FileCategory.Image), minBytes = 0uL, maxBytes = ULong.MAX_VALUE,
                time = DriveSearchTimeRange(DriveSearchTimeField.Modified, Instant.parse("2026-10-01T08:00:00Z")),
                scope = DriveSearchDirectory("folder-a", recursive = true, name = "A 的资料"),
            ))
            val b = SavedDriveSearch("文本", "report", DriveSearchScope.CurrentFolder, DriveSearchFilters(directoriesOnly = true))
            val first = SavedDriveSearches(app)
            first.save(ownerA, a)
            assertTrue(first.load(ownerB).isEmpty())
            first.save(ownerB, b)
            assertEquals(listOf(a), first.load(ownerA))
            val reopened = SavedDriveSearches(app)
            assertEquals(listOf(a), reopened.load(ownerA))
            assertEquals(listOf(b), reopened.load(ownerB))
            reopened.remove(ownerB, a.id)
            assertEquals(listOf(b), reopened.load(ownerB))
            reopened.remove(ownerB, b.id)
            assertTrue(reopened.load(ownerB).isEmpty())
            reopened.save(ownerB, b)
            reopened.clear(ownerA)
            assertTrue(reopened.load(ownerA).isEmpty())
            assertEquals(listOf(b), reopened.load(ownerB))
        }
    }
}
