package com.snaix.pikpak

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LibraryArtworkStoreTest {
    @Test fun independentOfDriveSwitchLimitsAndClearAndScopedByAccount() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = UUID.randomUUID().toString()
        val root = Files.createTempDirectory(target.cacheDir.toPath(), name).toFile()
        val prefs = target.getSharedPreferences(name, Context.MODE_PRIVATE)
        val context = object : ContextWrapper(target) {
            override fun getCacheDir() = root.resolve("cache")
            override fun getNoBackupFilesDir() = root.resolve("private")
            override fun getSharedPreferences(name: String?, mode: Int) = prefs
        }
        val bytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val decode = { data: ByteArray -> BitmapFactory.decodeByteArray(data, 0, data.size) }
        val first = LibraryArtworkStore(context, "one")
        val second = LibraryArtworkStore(context, "two")
        try {
            prefs.edit().putBoolean(APPEARANCE_PREVIEW_CACHE, false).apply()
            assertNotNull(first.load("poster", decode) { bytes })
            assertNull(second.load("poster", decode) { null })
            assertNotNull(second.load("poster", decode) { bytes })
            val drive = PreviewDiskCache(context) { "one" }
            assertEquals(PreviewCacheUsage(0, 0), drive.applyLimits())
            drive.clear()
            assertNotNull(LibraryArtworkStore(context, "one").load("poster", decode) { error("downloaded twice") })
            assertNull(first.load("late", decode) { first.clear(); bytes })
            assertNull(first.load("late", decode) { null })
            assertNull(first.load("poster", decode) { null })
            assertNotNull(second.load("poster", decode) { error("wrong account cleared") })
        } finally {
            root.deleteRecursively()
            target.deleteSharedPreferences(name)
        }
    }
}
