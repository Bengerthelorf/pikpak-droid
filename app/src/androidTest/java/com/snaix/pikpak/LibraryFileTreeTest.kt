package com.snaix.pikpak

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryFileTreeTest {
    private val folder = Folder("mo", "MO")

    @Test fun completeCacheCountsFilesAndSkipsExcludedSubtrees() = runBlocking {
        val rowsRead = mutableListOf<String>()
        val updates = mutableListOf<LibraryTreeResult>()
        val result = scanLibraryFileTree(folder, excludedFolderIds = setOf("cn"), readCached = { parent ->
            rowsRead += parent
            when (parent) {
                "mo" -> listOf(CloudFile("cn", "CN", true), CloudFile("empty", "Empty", true),
                    CloudFile("video", "Film.mkv", false), CloudFile("text", "Film.srt", false))
                "empty" -> emptyList()
                else -> error("Not a library directory: $parent")
            }
        }, onUpdate = { updates += it })

        assertEquals(listOf("mo", "empty"), rowsRead)
        assertEquals(listOf("video"), result.snapshot.files.map { it.id })
        assertEquals(mapOf("empty" to "mo"), result.snapshot.folderParents)
        assertEquals(2, updates.last().files)
        assertEquals(2, updates.last().totalFiles)
        assertTrue(updates.last().complete)
    }

    @Test fun missingDirectoryKeepsDiscoveringCachedSiblings() = runBlocking {
        val rowsRead = mutableListOf<String>()
        val updates = mutableListOf<LibraryTreeResult>()
        val result = scanLibraryFileTree(folder, excludedFolderIds = setOf("cn"), readCached = { parent ->
            rowsRead += parent
            when (parent) {
                "mo" -> listOf(CloudFile("video", "Film.mkv", false), CloudFile("missing", "Missing", true),
                    CloudFile("series", "Series", true))
                "missing" -> null
                "series" -> listOf(CloudFile("cn", "CN", true), CloudFile("episode", "Series S01E01.mkv", false))
                else -> error("Not a library directory: $parent")
            }
        }, onUpdate = { updates += it })

        assertEquals(listOf("mo", "missing", "series"), rowsRead)
        assertEquals(listOf("video", "episode"), result.snapshot.files.map { it.id })
        assertEquals("series", result.snapshot.files.last().parentId)
        assertEquals(1, result.pendingFolders)
        assertNull(result.totalFiles)
        assertFalse(result.complete)
        assertEquals(result, updates.last())
    }
}
