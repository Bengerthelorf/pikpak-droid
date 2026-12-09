package com.snaix.pikpak

import android.content.Intent
import android.os.SystemClock
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.core.view.allViews
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ResourcePreviewTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext

    @Test fun torrentPreviewValidatesSelectedFilePathsAndMetadata() {
        val sample = torrent(path = listOf("series", "one.txt"))
        val members = readTorrent(sample.inputStream()) {}
        assertEquals(listOf(LocalMember("fixture/series/one.txt", 4), LocalMember("fixture/extra.txt", 2)), members)
        assertEquals("series", resourceTree(members).single().children.first().name)
        assertTrue(runCatching { readTorrent(torrent(path = listOf("..", "escape.txt")).inputStream()) {} }.isFailure)
        assertTrue(runCatching { readTorrent(sample.copyOf(sample.size - 2).inputStream()) {} }.isFailure)
        assertTrue(runCatching { readTorrent(torrent(path = listOf("one.txt"), badPieces = true).inputStream()) {} }.isFailure)
        assertTrue(runCatching { readTorrent(torrent(path = listOf("one.txt"), version = 2).inputStream()) {} }
            .exceptionOrNull() is UnsupportedTorrent)
    }

    @Test fun localZipExtractsOnlySelectedPathsIntoNewUserFolder() = fixture { area ->
        val archive = zip("nested/chosen.txt" to byteArrayOf(12, 34), "nested/skip.txt" to byteArrayOf(56))
        val target = File(area, "picked").apply { mkdir() }
        File(target, "existing.txt").writeText("keep")
        LocalZip.read(archive.inputStream(), area) {}.use { parsed ->
            val progress = mutableListOf<Int>()
            parsed.extract(setOf("nested/chosen.txt"), checkNotNull(DocumentFile.fromFile(target)), "extract",
                context.contentResolver, {}, progress::add)
            assertArrayEquals(byteArrayOf(12, 34), File(target, "extract/nested/chosen.txt").readBytes())
            assertFalse(File(target, "extract/nested/skip.txt").exists())
            assertEquals("keep", File(target, "existing.txt").readText())
            assertEquals(100, progress.last())
            assertTrue(runCatching {
                parsed.extract(setOf("nested/skip.txt"), DocumentFile.fromFile(target), "extract",
                    context.contentResolver, {}, {})
            }.isFailure)
            assertArrayEquals(byteArrayOf(12, 34), File(target, "extract/nested/chosen.txt").readBytes())
        }
    }

    @Test fun localZipRejectsUnsafePathsAndRollsBackInterruptedOutput() = fixture { area ->
        for (name in listOf("../escape.txt", "/absolute.txt", "sub\\..\\escape.txt")) {
            assertTrue(runCatching { LocalZip.read(zip(name to byteArrayOf(1)).inputStream(), area) {} }.isFailure)
        }
        val conflict = zip("sub" to byteArrayOf(4), "sub/file" to byteArrayOf(5))
        assertTrue(runCatching { LocalZip.read(conflict.inputStream(), area) {} }.isFailure)
        val archive = zip("nested/chosen.txt" to ByteArray(120_000) { 33 })
        val target = File(area, "picked").apply { mkdir() }
        val keep = File(target, "existing.txt").apply { writeText("keep") }
        LocalZip.read(archive.inputStream(), area) {}.use { parsed ->
            var stop = false
            val failure = runCatching {
                parsed.extract(setOf("nested/chosen.txt"), DocumentFile.fromFile(target), "canceled",
                    context.contentResolver, { if (stop) throw CancellationException() }, { stop = true })
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(File(target, "canceled").exists())
            stop = false
            val partial = runCatching {
                parsed.extract(setOf("nested/chosen.txt"), DocumentFile.fromFile(target), "interrupted",
                    context.contentResolver, { if (stop) throw CancellationException() }) {
                    File(target, "interrupted/unrelated.txt").writeText("keep as well")
                    stop = true
                }
            }.exceptionOrNull()
            assertTrue((partial as? ZipOutputError)?.partialOutput == true)
            assertEquals("keep as well", File(target, "interrupted/unrelated.txt").readText())
            assertFalse(File(target, "interrupted/nested/chosen.txt").exists())
        }
        assertEquals("keep", keep.readText())
        assertFalse(File(area, "escape.txt").exists())
    }

    @Test fun magnetPreviewCanBeCanceledWithoutSubmittingAndReturnsToTheExistingForm() = runBlocking {
        val gateway = PreviewGateway()
        WorkspaceFixtureApplication(context).use { fixture ->
            val model = model(fixture, gateway)
            try {
                launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                    val actions = screen.onActivity { host -> CloudActions(host, model) }
                    val box = screen.onActivity {
                        checkNotNull(actions.addTask(initial = MAGNET))
                    }
                    fun preview() = screen.onActivity { host ->
                        val label = host.getString(R.string.resource_magnet_preview)
                        val button = box.window!!.decorView.allViews.filterIsInstance<TextView>()
                            .first { it.text.toString() == label }
                        assertTrue(button.performClick())
                    }
                    try {
                        preview()
                        assertTrue(gateway.firstRead.await(5, TimeUnit.SECONDS))
                        awaitText(screen, R.string.ui_close, click = true)
                        gateway.release.countDown()
                        assertTrue(screen.onActivity { box.isShowing })
                        assertEquals(0, gateway.offlineCalls.get())
                        preview()
                        awaitText(screen, R.string.resource_incomplete, click = false)
                        awaitText(screen, R.string.ui_close, click = true)
                        assertTrue(screen.onActivity { box.isShowing })
                        assertEquals(2, gateway.reads.get())
                        assertEquals(0, gateway.offlineCalls.get())
                    } finally {
                        gateway.release.countDown()
                        screen.onActivity { actions.dismissDialogs() }
                    }
                }
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test fun oldCoreReturnsUnsupportedBeforeAnyPreviewRequest() = runBlocking {
        val gateway = PreviewGateway(available = false)
        WorkspaceFixtureApplication(context).use { fixture ->
            val model = model(fixture, gateway)
            try {
                val access = checkNotNull(model.playbackAccess())
                val error = runCatching { model.readCloudPreview(access, CloudPreview.Magnet(MAGNET)) }.exceptionOrNull()
                assertEquals("unsupported", (error as? CloudError)?.code)
                assertEquals(0, gateway.reads.get())
                assertEquals(0, gateway.offlineCalls.get())
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test fun runtimeCoreAdvertisesTheExpectedPreviewCapabilities() {
        val expected = InstrumentationRegistry.getArguments().getString("previewsCore") ?: return
        val info = JSONObject(NativeClient.request("""{"op":"core_info"}""")).getJSONObject("value")
        val capabilities = info.getJSONArray("capabilities")
        val names = (0 until capabilities.length()).map(capabilities::getString)
        assertEquals(expected.toBoolean(), "resource_preview" in names)
        assertEquals(expected.toBoolean(), "archive_preview" in names)
        if (expected.toBoolean()) {
            val error = JSONObject(NativeClient.request("""{"op":"archive_preview","id":"fixture","directory":"../escape"}"""))
            assertTrue(error.getString("code") in listOf("auth", "request"))
        }
    }

    private suspend fun model(fixture: WorkspaceFixtureApplication, gateway: Gateway): CloudModel {
        val cloud = withContext(Dispatchers.Main) {
            fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            val history = TransferHistory(fixture)
            history.authenticate("resource-preview@example.invalid") {}
            CloudModel(fixture, gateway, transferHistory = history)
        }
        withTimeout(10_000) { cloud.observe { cloud.signedIn && cloud.hasDriveListing }.first { it } }
        return cloud
    }

    private fun awaitText(screen: FixtureActivity<SettingsActivity>, message: Int, click: Boolean) {
        val end = SystemClock.elapsedRealtime() + 8_000
        do {
            val found = screen.onActivity { activity ->
                val label = activity.getString(message)
                val row = WindowInspector.getGlobalWindowViews().asReversed().asSequence().flatMap { it.allViews }
                    .filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == label }
                row != null && (!click || row.performClick())
            }
            if (found) return
            SystemClock.sleep(40)
        } while (SystemClock.elapsedRealtime() < end)
        error("Preview item not found")
    }

    private class PreviewGateway(private val available: Boolean = true) : Gateway {
        override val supportsResourcePreview get() = available
        val reads = AtomicInteger()
        val offlineCalls = AtomicInteger()
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
            "init" -> true
            "files" -> JSONArray()
            "account" -> JSONObject()
            "resource_preview" -> {
                assertEquals(MAGNET, args.toMap()["url"])
                if (reads.incrementAndGet() == 1) {
                    firstRead.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                }
                JSONObject().put("incomplete", true).put("entries", JSONArray(listOf(
                    JSONObject().put("name", "fixture.txt").put("folder", false).put("size", "42"),
                )))
            }
            "offline" -> { offlineCalls.incrementAndGet(); error("Unexpected write") }
            else -> null
        }
    }

    private fun fixture(action: (File) -> Unit) {
        val area = Files.createTempDirectory(context.cacheDir.toPath(), "zip-fixture-").toFile()
        try { action(area) } finally { area.deleteRecursively() }
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { stream ->
            entries.forEach { (path, content) ->
                stream.putNextEntry(ZipEntry(path))
                stream.write(content)
                stream.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun torrent(path: List<String>, badPieces: Boolean = false, version: Int? = null): ByteArray {
        val sink = ByteArrayOutputStream()
        fun emit(value: String) { sink.write(value.toByteArray()) }
        fun encoded(value: Any) {
            when (value) {
                is String -> encoded(value.toByteArray())
                is ByteArray -> { emit("${value.size}:"); sink.write(value) }
                is Int -> emit("i${value}e")
                is List<*> -> { emit("l"); value.forEach { encoded(checkNotNull(it)) }; emit("e") }
                is Map<*, *> -> {
                    emit("d")
                    value.entries.sortedBy { it.key.toString() }.forEach {
                        encoded(it.key.toString()); encoded(checkNotNull(it.value))
                    }
                    emit("e")
                }
            }
        }
        val info = linkedMapOf<String, Any>(
            "name" to "fixture", "piece length" to 4, "pieces" to ByteArray(if (badPieces) 20 else 40),
            "files" to listOf(mapOf("length" to 4, "path" to path), mapOf("length" to 2, "path" to listOf("extra.txt"))),
        )
        version?.let { info["meta version"] = it }
        encoded(mapOf("info" to info))
        return sink.toByteArray()
    }

    private companion object {
        const val MAGNET = "magnet:?xt=urn:btih:0000000000000000000000000000000000000000"
    }
}
