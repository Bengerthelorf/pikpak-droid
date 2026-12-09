package com.snaix.pikpak

import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ScreenCatalogTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun labeledNamesMeasureExactWrongAndUnmatchedSeparately() {
        data class Sample(val name: String, val expected: Triple<String, Int?, ScreenPart?>?)
        val episode = ScreenPart(ScreenKind.Episode, 2, 3)
        val film = ScreenPart(ScreenKind.Film)
        val samples = listOf(
            Sample("[Maple] North.Sea.2022.S02E03.1080p.x265.mkv", Triple("North Sea", 2022, episode)),
            Sample("North Sea (2022) 2x03 720p.mkv", Triple("North Sea", 2022, episode)),
            Sample("Mar Azul Temporada 2 Episodio 3.mp4", Triple("Mar Azul", null, episode)),
            Sample("Mer Bleue Saison 2 Épisode 3.mkv", Triple("Mer Bleue", null, episode)),
            Sample("海辺 第2期 第3話.mkv", Triple("海辺", null, episode)),
            Sample("海边第二季第三集.mp4", Triple("海边", null, episode)),
            Sample("海岸 第２季第３話.mkv", Triple("海岸", null, episode)),
            Sample("Sea (2024) WEB-DL.mp4", Triple("Sea", 2024, film)),
            Sample("Sea.2001.BluRay.mkv", Triple("Sea", 2001, film)),
            Sample("Sea S00E02.mkv", Triple("Sea", null, ScreenPart(ScreenKind.Special, season = 0, episode = 2))),
            Sample("海辺 特別編二.mkv", Triple("海辺", null, ScreenPart(ScreenKind.Special, episode = 2))),
            Sample("Sea OVA 1.mp4", Triple("Sea", null, ScreenPart(ScreenKind.Ova, episode = 1))),
            Sample("Harbor S02E01E02.mkv", Triple("Harbor", null, ScreenPart(ScreenKind.Collection, 2, 1, 2))),
            Sample("Harbor S02E01-E12.mkv", Triple("Harbor", null, ScreenPart(ScreenKind.Collection, 2, 1, 12))),
            Sample("海边第二季合集.mkv", Triple("海边", null, ScreenPart(ScreenKind.Collection, 2))),
            Sample("North Sea EP03.mkv", Triple("North Sea", null, ScreenPart(ScreenKind.Episode, episode = 3))),
            Sample("[Local] Sea - 03v2.mkv", Triple("Sea", null, ScreenPart(ScreenKind.Episode, episode = 3))),
            Sample("Nord Folge 4.mkv", Triple("Nord", null, ScreenPart(ScreenKind.Episode, episode = 4))),
            Sample("海岸 第十二话.mkv", Triple("海岸", null, ScreenPart(ScreenKind.Episode, episode = 12))),
            Sample("2030 A New Shore.mkv", null),
            Sample("Clip 008 1080p.mkv", null),
            Sample("Recording.mp4", null),
            Sample("Opaque sample 031.mp4", Triple("North Sea", 2022, episode)),
            Sample("Opaque sample 032.mp4", Triple("Sea", 2001, film)),
        )
        var correct = 0
        var wrong = 0
        var unmatched = 0
        var correctlyLeftUnmatched = 0
        for (sample in samples) {
            val parsed = parseScreenTitle(sample.name)
            assertEquals(sample.name, parsed.original)
            val observed = parsed.part?.let { Triple(parsed.title, parsed.year, it) }
            when {
                observed != null && observed == sample.expected -> correct++
                observed != null -> {
                    wrong++
                    android.util.Log.w("ScreenCatalogFixture", "Incorrect ${sample.name}: $observed")
                }
                sample.expected != null -> unmatched++
                else -> correctlyLeftUnmatched++
            }
        }
        val tagged = parseScreenTitle(samples.first().name)
        assertEquals(1080, tagged.height)
        assertEquals("HEVC", tagged.codec)
        assertEquals("Maple", tagged.releaseGroup)
        val fraction = parseScreenTitle("8½ (1963).mkv")
        assertTrue(fraction.confident)
        assertEquals("8 1⁄2", fraction.title)
        assertEquals(screenTitleKey("8 1/2"), screenTitleKey("8½"))
        assertTrue(parseScreenTitle("Harbor S02E01-E12.mkv").confident)
        val unknown = parseScreenTitle("Camera.mov")
        assertNull(unknown.height)
        assertNull(unknown.codec)
        assertNull(unknown.releaseGroup)
        assertEquals("exact / wrong / unmatched / correctly left unmatched", listOf(19, 0, 2, 3),
            listOf(correct, wrong, unmatched, correctlyLeftUnmatched))
    }

    @Test fun separateEpisodesUnknownsAndFoldersAndPreferManualFileBindings() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val first = video("a", "Sea (2024) S02E03 1080p.mkv")
            val second = video("b", "[Maple] Sea 2024 S02E03 720p.mp4")
            val foreign = video("c", first.name, "different-folder")
            val sameNameOtherYear = video("d", "Sea (1994) S02E03 720p.mp4")
            val uncertain = video("e", "Sea EP03 720p.mp4")
            val collection = video("f", "Sea (2024) S02E01-E06.mkv")
            val next = video("g", "Sea (2024) S02E04.mkv")
            val files = listOf(first, second, foreign, sameNameOtherYear, uncertain, collection, next, second)
            val initial = ScreenCatalog(files, emptyMap())
            val a = checkNotNull(initial.item("a"))
            val key = checkNotNull(a.binding)
            assertEquals(listOf("a", "b"), initial.versions(a).map { it.file.id })
            assertTrue(initial.candidates(checkNotNull(initial.item("e"))).any { it.file.id == "a" })
            assertNull(initial.item("e")?.binding)
            assertEquals(ScreenPart(ScreenKind.Collection,2,1,6),initial.item("f")?.binding?.part)
            assertEquals(listOf("f"),initial.versions(checkNotNull(initial.item("f"))).map { it.file.id })

            val store = ScreenBindings(fixture)
            assertTrue(store.update("owner-a", mapOf("a" to ScreenChange(null, key), "e" to ScreenChange(null, key))))
            val moved = uncertain.copy(parentId = "after-move", name = "New name.mkv")
            val afterRestart = ScreenBindings(fixture)
            val sticky = ScreenCatalog(listOf(first, second, moved), afterRestart.read("owner-a"))
            val corrected = checkNotNull(sticky.item("e"))
            assertEquals(listOf("a", "b", "e"), sticky.versions(corrected).map { it.file.id })
            assertEquals("New name.mkv", corrected.parsed.original)
            assertEquals("Sea", corrected.manual?.title)
            assertNull(ScreenCatalog(listOf(moved), afterRestart.read("owner-b")).item("e")?.binding)
            val separate = key.copy(partition = ScreenMedia.partition(null, uncertain.id))
            assertFalse(afterRestart.update("owner-a", mapOf("e" to ScreenChange(null, separate), "b" to ScreenChange(null, key))))
            assertFalse("A stale multi-file edit is rejected atomically", afterRestart.read("owner-a").containsKey("b"))
            assertTrue(afterRestart.update("owner-a", mapOf("e" to ScreenChange(key, separate))))
            val split = ScreenCatalog(listOf(first, moved), afterRestart.read("owner-a"))
            assertEquals(listOf("e"), split.versions(checkNotNull(split.item("e"))).map { it.file.id })
            assertTrue(afterRestart.update("owner-a", mapOf("e" to ScreenChange(separate, null))))
            assertNull(ScreenCatalog(listOf(moved), afterRestart.read("owner-a")).item("e")?.binding)
            assertTrue(afterRestart.update("owner-b", mapOf("e" to ScreenChange(null, separate))))
            afterRestart.clear("owner-a")
            assertTrue(afterRestart.read("owner-a").isEmpty())
            assertEquals(separate, afterRestart.read("owner-b")["e"])
        }
    }

    @Test fun processRestartRestoresCorrectionsOnlyForTheOwningAccount() {
        val arguments = InstrumentationRegistry.getArguments()
        val phase = arguments.getString("screenPhase")
        val run = arguments.getString("screenRun")
        assumeTrue(phase in listOf("seed", "reopen") && run?.matches(Regex("[a-zA-Z0-9-]+")) == true)
        val fixture = WorkspaceFixtureApplication(context, File(context.cacheDir, "screen-restart-$run"))
        val store = ScreenBindings(fixture)
        val pid = File(fixture.filesDir, "pid")
        val binding = ScreenBinding("Sea", 2024, ScreenPart(ScreenKind.Special, episode = 2), "directory:archive")
        val other = binding.copy(title = "Different title")
        if (phase == "seed") {
            assertTrue(store.read("fixture-a").isEmpty())
            assertTrue(store.update("fixture-a", mapOf("same-id" to ScreenChange(null, binding))))
            assertTrue(store.update("fixture-b", mapOf("same-id" to ScreenChange(null, other))))
            pid.writeText(Process.myPid().toString())
        } else {
            fixture.use {
                assertNotEquals(pid.readText(), Process.myPid().toString())
                val moved = video("same-id", "Renamed.mkv", "destination")
                assertEquals(binding, ScreenCatalog(listOf(moved), store.read("fixture-a")).item(moved.id)?.binding)
                assertEquals(other, ScreenCatalog(listOf(moved), store.read("fixture-b")).item(moved.id)?.binding)
                assertTrue(store.update("fixture-a", mapOf(moved.id to ScreenChange(binding, null))))
                assertNull(ScreenCatalog(listOf(moved), store.read("fixture-a")).item(moved.id)?.binding)
                assertEquals(other, store.read("fixture-b")[moved.id])
            }
        }
    }

    @Test fun originalDetailsNeverUseATranscodedTrackAsTheFileVersion() {
        fun original(origin: Boolean) = JSONObject().put("is_origin", origin)
            .put("video", JSONObject().put("width", 3840).put("height", 2160).put("video_codec", "hevc"))
        val info = JSONObject().put("medias", JSONArray().put(original(false)))
        assertNull(ScreenFileDetails.from(info))
        info.getJSONArray("medias").put(original(true))
        assertEquals(ScreenFileDetails(3840, 2160, "hevc"), ScreenFileDetails.from(info))
        info.getJSONArray("medias").put(original(true))
        assertNull(ScreenFileDetails.from(info))
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun fileMenuShowsVersionsAndSavesSplitUndoAndManualMergeWithoutNetworkLookup() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val first = video("one", "Bay S01E02 1080p.mkv", "")
            val second = video("two", "Bay S01E02 720p.mkv", "")
            val uncertain = video("three", "Bay EP02.mkv", "")
            val reads = AtomicInteger()
            val writes = AtomicInteger()
            val gateway = object : Gateway {
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                    "init" -> true
                    "files" -> JSONArray(listOf(first, second, uncertain).map {
                        JSONObject().put("id", it.id).put("name", it.name).put("kind", "drive#file").put("parent_id", "")
                    })
                    "info" -> {
                        reads.incrementAndGet()
                        JSONObject().put("id", args.toMap()["id"]).put("medias", JSONArray())
                    }
                    else -> {
                        writes.incrementAndGet()
                        error("Unexpected fixture operation $operation")
                    }
                }
            }
            val history = TransferHistory(fixture).apply { activate("catalog-fixture-owner") }
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { scenario ->
                val model = scenario.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(fixture, gateway, CloudPreviews { null }, history) }
                    })["screen-catalog-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                }
                wait(scenario) { model.entries.size == 3 && model.playbackAccess() != null && !model.loading }
                val actions = scenario.onActivity { CloudActions(it, model) }
                val owner = checkNotNull(scenario.onActivity { model.playbackAccess() }).owner
                fun open(file: CloudFile) {
                    scenario.onActivity { actions.fileMenu(file) }
                    tap(scenario, context.getString(R.string.screen_catalog))
                }
                open(first)
                wait(scenario) { choices(it).any { row -> row.title == second.name } }
                assertEquals(0, reads.get())
                tap(scenario, context.getString(R.string.screen_split))
                wait(scenario) { choices(it).any { row -> row.title == context.getString(R.string.screen_reset) } }
                assertTrue(scenario.onActivity { choices(it).none { row -> row.title == second.name } })
                assertNotNull(ScreenBindings(fixture).read(owner)[first.id])

                tap(scenario, context.getString(R.string.screen_reset))
                wait(scenario) { choices(it).any { row -> row.title == second.name } }
                assertNull(ScreenBindings(fixture).read(owner)[first.id])
                open(uncertain)
                tap(scenario, context.getString(R.string.screen_join))
                tap(scenario, second.name)
                wait(scenario) { dialogButton(context.getString(R.string.ui_save)) != null }
                scenario.onActivity { assertTrue(checkNotNull(dialogButton(context.getString(R.string.ui_save))).performClick()) }
                wait(scenario) { choices(it).any { row -> row.title == first.name } }
                assertEquals(ScreenBindings(fixture).read(owner)[second.id], ScreenBindings(fixture).read(owner)[uncertain.id])
                assertNotNull(ScreenBindings(fixture).read(owner)[uncertain.id])
                assertEquals(0, reads.get())
                tap(scenario, second.name)
                tap(scenario, context.getString(R.string.screen_file_details))
                wait(scenario) { reads.get() == 1 && dialogButton(context.getString(R.string.ui_done)) != null }
                assertEquals(0, writes.get())
            }
        }
    }

    private fun video(id: String, name: String, parent: String = "folder") = CloudFile(id, name, false, parentId = parent)

    private fun choices(activity: MainActivity): List<Choice> =
        (activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet)?.actions.orEmpty()

    private fun tap(scenario: FixtureActivity<MainActivity>, title: String) {
        wait(scenario) { activity ->
            val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
            val list = sheet?.view?.findViewById<ListView>(R.id.cloud_sheet_actions)
            list != null && list.childCount > 0 && choices(activity).any { it.title == title }
        }
        scenario.onActivity { activity ->
            val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
            val list = checkNotNull(sheet.view).findViewById<ListView>(R.id.cloud_sheet_actions)
            val row = sheet.actions.indexOfFirst { it.title == title }
            assertTrue(list.performItemClick(list.getChildAt(row - list.firstVisiblePosition), row, list.adapter.getItemId(row)))
        }
    }

    private fun dialogButton(title: String): View? = WindowInspector.getGlobalWindowViews().asSequence()
        .flatMap { it.allViews }.filterIsInstance<TextView>().firstOrNull { it.text.toString() == title && it.isClickable }

    private fun wait(scenario: FixtureActivity<MainActivity>, predicate: (MainActivity) -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 8_000
        while (SystemClock.elapsedRealtime() < until) {
            if (scenario.onActivity(predicate)) return
            SystemClock.sleep(50)
        }
        assertTrue("Expected catalog state did not appear", scenario.onActivity(predicate))
    }
}
