package com.snaix.pikpak

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveFileTreeTest {
    @Test fun fileTypesStayDistinctWithTintAndWithoutThumbnails() {
        val files = mapOf(
            "Movie.MP4" to Symbol.Video,
            "Movie.mkv" to Symbol.Video,
            "Camera.m2ts" to Symbol.Video,
            "Song.flac" to Symbol.Audio,
            "Photo.avif" to Symbol.Image,
            "Notes.md" to Symbol.Text,
            "Movie.ass" to Symbol.Subtitles,
            "Movie.vtt" to Symbol.Subtitles,
            "Archive.zip" to Symbol.Archive,
            "Unknown" to Symbol.Document,
        )
        val preview = Uri.parse("https://example.invalid/thumbnail")
        files.forEach { (name, expected) ->
            val file = CloudFile("file", name, folder = false)
            assertEquals(name, expected, file.typeSymbol)
            assertEquals(name, expected, file.copy(thumbnail = preview).typeSymbol)
        }
        assertEquals(Symbol.Folder, CloudFile("folder", "Movie.mkv", folder = true).typeSymbol)
        assertEquals(FileCategory.Document, CloudFile("file", "Camera.m2ts", folder = false).category)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val symbols = files.values.toSet() + Symbol.Folder
        for (accent in listOf(Color.rgb(32, 90, 162), Color.rgb(170, 204, 255))) {
            val masks = symbols.map { symbol ->
                val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
                val drawable = checkNotNull(context.icon(symbol, accent))
                drawable.setBounds(0, 0, 48, 48)
                drawable.draw(Canvas(bitmap))
                val pixels = IntArray(48 * 48)
                bitmap.getPixels(pixels, 0, 48, 0, 0, 48, 48)
                val ink = pixels.map { (it ushr 24) > 128 }
                assertTrue(symbol.name, ink.count { it } in 40..(pixels.size * 2 / 3))
                ink
            }
            assertEquals(symbols.size, masks.toSet().size)
        }
    }

    @Test fun individualBranchesCanExpandAndReplaceTheirWholeListing() {
        val tree = DriveFileTree(Folder("root", "Root"), compareBy(CloudFile::name))
        val folder = CloudFile("folder", "Folder", folder = true)
        val document = CloudFile("doc", "Document.txt", folder = false)
        assertEquals(DriveTreeStatus.Loading, tree.rows().last().status)
        tree.setChildren("root", listOf(document, folder))
        assertEquals(listOf("root", "folder", "doc"), tree.rows().map { it.file?.id })
        tree.toggle("folder")
        tree.setChildren("folder", null)
        assertEquals(DriveTreeStatus.Unavailable, tree.rows()[2].status)
        tree.setChildren("folder", listOf(document.copy(id = "new")))
        assertEquals(listOf("root", "folder", "new", "doc"), tree.rows().map { it.file?.id })
        assertEquals("folder", tree.rows()[2].parent)
        tree.setChildren("folder", emptyList())
        assertEquals(DriveTreeStatus.Empty, tree.rows()[2].status)
        tree.toggle("folder")
        assertEquals(listOf("root", "folder", "doc"), tree.rows().map { it.file?.id })
    }
}
