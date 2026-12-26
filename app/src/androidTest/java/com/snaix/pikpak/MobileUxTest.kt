package com.snaix.pikpak

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.drive.preview.*
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.library.ui.indexStretch
import com.snaix.pikpak.library.ui.indexCell
import com.snaix.pikpak.settings.APPEARANCE_PREVIEW_CACHE
import com.snaix.pikpak.settings.appearancePreferences
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** On-device regression checks. Synthetic rows and bitmaps only, no cloud account or site requests. */
class MobileUxTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun sdkFactoriesMatchThePackagedOptInRegistry() {
        assertEquals(31, NativeMetaTube.movies.size)
        assertEquals(NativeMetaTube.hosts + ("Gfriends" to "github.com"), NativeMetaTube.installed())
        val rules = SourceCatalog.bundled(target).keys
        assertTrue(NativeMetaTube.movies.none { it.id in rules || it.compiledRule != null || it.trustedBuiltin })
        val bus = NativeMetaTube.movies.first { it.nativeName == "JavBus" }
        assertNull(NativeMetaTube.artwork(bus, "https://www.javbus.com.invalid/example.png"))
        assertNull(NativeMetaTube.artwork(bus, "https://127.0.0.1/example.png"))
        assertNull(NativeMetaTube.artwork(bus, "https://user:pass@www.javbus.com/example.png"))
        assertTrue(validRemoteStill("JavBus", "https://www.javbus.com/example.png"))
        assertFalse(validRemoteStill("JavBus", "http://www.javbus.com/example.png"))
    }

    @Test fun localGoSelectionDoesNotBecomeADeviceRuleOnAnotherPhone() {
        val prefs = isolated().getSharedPreferences("source-sync", Context.MODE_PRIVATE)
        val sources = listOf(DeviceSource.Jav321)
        prefs.edit().putBoolean(SourcePreferences.DEVICE, true).putBoolean(DeviceSource.Jav321.key, false)
            .putStringSet(NativeMetaTube.MOVIES, setOf("JavBus")).apply()
        val export = SourcePreferences.export(prefs, sources)
        assertFalse(export.getBoolean("deviceEnabled"))
        assertFalse(export.toString().contains("JavBus"))
        val remote = isolated().getSharedPreferences("source-sync", Context.MODE_PRIVATE)
        SourcePreferences.restore(remote, sources, export.put("deviceEnabled", true))
        assertFalse(remote.getBoolean(SourcePreferences.DEVICE, false))
        assertFalse(remote.getBoolean(DeviceSource.Jav321.key, false))
        SourcePreferences.restore(prefs, sources, export)
        assertTrue(prefs.getBoolean(SourcePreferences.DEVICE, false))
        assertFalse(prefs.getBoolean(DeviceSource.Jav321.key, false))
    }

    @Test fun ruleStillsAreBoundedAndIndependentOfCover() {
        val src = DeviceSource.JavBus
        val rule = requireNotNull(src.compiledRule)
        val base = "https://www.javbus.com"
        val html = """
            <a class="bigImage"><img title="Example" src="/cover.jpg"></a>
            <div class="info"><p><span>品番:</span> ABC-123</p><p><span>監督:</span> <a>Sample</a></p></div>
            <div id="sample-waterfall"><a href="/cover.jpg"></a><a href="/one.jpg"></a><a href="/one.jpg"></a>
            <a href="/two.jpg"></a></div>
        """.trimIndent()
        val match = MovieRuleDocument(html, base, false).details(rule.details, src.provider, "abc")
        assertEquals("Sample", match.director)
        assertEquals(listOf("$base/one.jpg", "$base/two.jpg"), match.stills)
        assertEquals(match, MetaTubeMatch.from(match.json()))
        val old = match.json().apply { remove("preview_images") }
        assertTrue(checkNotNull(MetaTubeMatch.from(old)).stills.isEmpty())
        val images = org.json.JSONArray(List(70) { "$base/image-$it.jpg" })
        assertEquals(24, MetaTubeMatch.from(old.put("preview_images", images))?.stills?.size)
        val transport = MovieRuleTransport(src, com.snaix.pikpak.settings.DeviceSites())
        assertNull(transport.allowedUrl("https://example.invalid/a.jpg", rule.still))
    }

    @Test fun magnetStretchesOnlyWhileMovingBetweenDiscreteGroups() {
        assertEquals(2, indexCell(2.04f, -1, 7))
        assertEquals(1, indexCell(2.04f, 1, 7))
        assertEquals(2, indexCell(2.1f, 1, 7))
        assertEquals(2, indexCell(1.98f, 2, 7))
        assertEquals(6, indexCell(7.4f, 1, 7))
        assertEquals(0f, indexStretch(2f, 2), .001f)
        assertEquals(.6f, indexStretch(1.5f, 2), .001f)
        assertEquals(-.6f, indexStretch(2.5f, 2), .001f)
        assertEquals(0f, indexStretch(1f, 6), .001f)
    }

    private fun isolated(): Context {
        val prefix = "ux-fixture-" + UUID.randomUUID()
        return object : ContextWrapper(target) {
            override fun getCacheDir() = File(super.getCacheDir(), prefix)
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$prefix-$name", mode)
        }.also { it.appearancePreferences().edit().putBoolean(APPEARANCE_PREVIEW_CACHE, true).apply() }
    }

    private fun item(id: String, ext: String, thumb: Boolean = true) =
        CloudFile(id, "$id.$ext", false, 100, thumbnail = if (thumb) Uri.parse("https://example.invalid/$id") else null)
    private fun color(uri: Uri) = when (uri.lastPathSegment) {
        "a" -> Color.RED
        "b" -> Color.BLUE
        else -> Color.GREEN
    }
    private fun tile(uri: Uri) = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(color(uri)) }

    @Test fun sameFolderCanChangeEmptyAndRefillWithoutTimestampOrCountChange() = runBlocking {
        val context = isolated()
        var owner = "test-one"
        val disk = PreviewDiskCache(context) { owner }
        val root = CloudFile("root", "My Pack", true, modified = "2025-01-01T00:00:00Z")
        val reads = mutableListOf<String>()
        var current = listOf(item("doc", "pdf"), item("a", "mp4"))
        val previews = CloudPreviews(fetchImage = { uri, _, _ -> reads += uri.toString(); tile(uri) }, disk = disk) { null }
        val covers = FolderCovers(context, previews, disk, { owner }, cachedChildren = { current }) { error("read live") }
        val request = FolderCoverRequest(root, emptyList(), covers.key(root, emptyList()))
        val first = checkNotNull(covers.storageKey(request))
        assertEquals(Color.RED, covers.load(request)?.getPixel(96, 60))
        assertTrue(disk.contains(first, owner))
        assertTrue(reads.first().endsWith("/a"))
        current = listOf(item("doc", "pdf"), item("b", "jpg"))
        assertNotEquals(first, covers.storageKey(request))
        assertEquals(Color.BLUE, covers.load(request)?.getPixel(96, 60))
        current = emptyList()
        assertNull(covers.storageKey(request))
        assertNull(covers.load(request))
        current = listOf(item("new", "webp"))
        assertEquals(Color.GREEN, covers.load(request)?.getPixel(96, 60))
        owner = "test-two"
        assertNull(covers.load(request))
        assertFalse(disk.contains(first, owner))
    }

    @Test fun coverResolvesMissingThumbnailWithNoVideoDownloadAndHonorsExplicitChoice() = runBlocking {
        val context = isolated()
        val disk = PreviewDiskCache(context) { "synthetic" }
        val root = CloudFile("dir", "Samples", true)
        val child = CloudFile("sub", "Nested", true)
        val reads = mutableListOf<String>()
        val previews = CloudPreviews(fetchImage = { uri, _, _ -> reads += uri.toString(); tile(uri) }, disk = disk) {
            JSONObject().put("download", "https://example.invalid/video.mp4").put("thumbnail", "https://example.invalid/$it")
        }
        val tree = mapOf("dir" to listOf(child, item("b", "pdf")), "sub" to listOf(item("a", "mp4", false)))
        val covers = FolderCovers(context, previews, disk, { "synthetic" }) { tree.getValue(it) }
        fun request(items: List<FolderCoverItem>) = FolderCoverRequest(root, items, covers.key(root, items))
        assertEquals(Color.RED, covers.load(request(emptyList()))?.getPixel(96, 60))
        assertEquals(Color.BLUE, covers.load(request(listOf(FolderCoverItem("b"))))?.getPixel(96, 60))
        assertFalse(reads.any { it.endsWith("mp4") })
    }
}
