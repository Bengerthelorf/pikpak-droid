package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/** Use a background display and the fixture from Core's search_benchmark.py. */
class DriveSearchBenchmarkTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()

    @Test fun visibleFirstPageAndNativeLatency() {
        assumeBenchmark()
        val context = instrument.targetContext
        val warmSamples = args.getString("searchSamples")?.toInt() ?: 30
        launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
            Fixture(context).use { fixture ->
                WorkspaceFixtureApplication(context).use { app ->
                    DrivePresentation(sort = FileSort.Size, descending = true).save(app.appearancePreferences())
                    app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false)
                        .putBoolean(APPEARANCE_PREVIEW_CACHE, false).putBoolean(APPEARANCE_THUMBNAILS, false).commit()
                    val history = TransferHistory(app).apply { authenticate("search-benchmark@example.invalid") {} }
                    val model = screen.onActivity { activity ->
                        ViewModelProvider(activity, viewModelFactory {
                            initializer { CloudModel(app, fixture.gateway, transferHistory = history) }
                        })["search-performance-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                    }
                    val timeLimit = SystemClock.elapsedRealtime() + 10_000
                    while (!screen.onActivity { model.signedIn && !model.loading }) {
                        check(SystemClock.elapsedRealtime() < timeLimit) { "Search workspace did not load" }
                        SystemClock.sleep(15)
                    }
                    publish("searchBenchmarkEnvironment", fixture.info.put("refresh_rate", screen.onActivity { it.display?.refreshRate }))
                    val global = fixture.case("global_media")
                    val keyword = fixture.case("global_media_keyword")
                    publish("searchCold", measure(screen, model, fixture, global, startSearch = true))
                    if (warmSamples > 0) {
                        val byCase = listOf(global, keyword).associate { it.name to mutableListOf<JSONObject>() }
                        repeat((warmSamples + 5) * 2) { index ->
                            val case = if (index % 2 == 0) keyword else global
                            val measured = measure(screen, model, fixture, case, startSearch = false)
                            if (index >= 10) byCase.getValue(case.name) += measured
                        }
                        byCase.forEach { (name, values) ->
                            publish("searchWarm", JSONObject().put("case", name)
                                .put("first_frame", stats(values.map { it.getDouble("frame_ms") }))
                                .put("jni", stats(values.map { it.getDouble("jni_ms") }))
                                .put("samples", JSONArray(values)))
                        }
                    }
                    if (args.getString("searchVerifyPages") == "true") verifyPages(fixture)
                }
            }
        }
    }

    @Test fun nativePagesMatchIndependentTruth() {
        assumeBenchmark()
        Fixture(instrument.targetContext).use(::verifyPages)
    }

    private fun verifyPages(fixture: Fixture) {
        for (name in listOf("global_media", "global_media_keyword", "deep_media", "root_folders", "legacy_name")) {
            val case = fixture.case(name)
            val request = JSONObject(case.request.toString()).put("limit", 300)
            var position = 0
            var pages = 0
            do {
                val page = try {
                    fixture.request(request) as JSONObject
                } catch (e: Exception) {
                    throw IllegalStateException("Native query failed for $name page $pages", e)
                }
                check(page.getInt("count") == case.ids.size)
                val ids = page.getJSONArray("files").objects().map { it.getString("id") }
                check(ids == case.ids.subList(position, minOf(position + 300, case.ids.size))) { "Wrong $name page $pages" }
                position += ids.size
                pages++
                val hasNext = page.getBoolean("has_next")
                check(hasNext == (position < case.ids.size))
                if (hasNext) {
                    val files = page.getJSONArray("files")
                    request.put("after", files.getJSONObject(files.length() - 1))
                    if (page.has("snapshot")) request.put("snapshot", page.getString("snapshot"))
                }
            } while (hasNext)
            publish("searchVerified", JSONObject().put("case", name).put("matches", position).put("pages", pages))
        }
        val empty = fixture.request(JSONObject("""{"op":"drive_search_filtered","query":"","filters":{"scope":{"parent":"empty"}}}""")) as JSONObject
        check(empty.getInt("count") == 0)
        check(fixture.request(JSONObject("""{"op":"drive_search_filtered","query":"","filters":{"scope":{"parent":"hidden"}}}""")) == null)
        fixture.switchOwner("synthetic-search-benchmark-other")
        check(fixture.request(fixture.case("global_media").request) == null)
    }

    private fun assumeBenchmark() {
        assumeTrue(args.getString("searchBenchmark") == "true")
        check((args.getString("displayId")?.toIntOrNull() ?: 0) > 0)
    }

    private fun publish(key: String, value: JSONObject) =
        instrument.sendStatus(2, Bundle().apply { putString(key, value.toString()) })

    private fun measure(
        screen: FixtureActivity<MainActivity>,
        model: CloudModel,
        fixture: Fixture,
        case: SearchCase,
        startSearch: Boolean,
    ): JSONObject {
        val finished = CountDownLatch(1)
        var frameNanos = 0L
        var marker = ""
        val term = case.request.getString("query")
        val filters = JSONObject(case.request.getJSONObject("filters").toString()).put("directories_only", false)
        val preset = SavedDriveSearch.fromJson(JSONObject()
            .put("id", case.name).put("name", case.name).put("term", term)
            .put("scope", DriveSearchScope.EntireDrive.name).put("filters", filters))
        screen.onActivity { activity ->
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val observer = root.viewTreeObserver
            val visible = Rect()
            val heading = activity.getString(R.string.search_results_heading)
            val started = SystemClock.elapsedRealtimeNanos()
            observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (model.query == term && model.searchStatus?.count == case.ids.size) {
                        val rows = root.descendants.filterIsInstance<RecyclerView>()
                            .filter { it.id == R.id.workspace_list }.flatMap { it.children }.toList()
                        fun shown(view: View) = view.isShown && view.getGlobalVisibleRect(visible)
                        val firstRow = rows.any { it.getTag(R.id.workspace_list) == case.ids.first() && shown(it) }
                        val summary = rows.filterIsInstance<ViewGroup>().any { row ->
                            row.descendants.filterIsInstance<TextView>().any { it.text.toString() == heading && shown(it) }
                        }
                        if (firstRow || summary) {
                            marker = if (firstRow) "first_row" else "result_summary"
                            frameNanos = SystemClock.elapsedRealtimeNanos() - started
                            observer.removeOnPreDrawListener(this)
                            finished.countDown()
                        }
                    }
                    return true
                }
            })
            if (startSearch) model.searchDrive(term, preset.filters)
            else model.applySavedDriveSearch(preset)
        }
        if (!finished.await(10, TimeUnit.SECONDS)) {
            screen.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val lists = root.descendants.filterIsInstance<RecyclerView>().filter { it.id == R.id.workspace_list }
                error("No result view for " + case.name + " status=" + model.searchStatus + " loadError=" + model.loadError +
                    " first=" + model.entries.firstOrNull()?.id + " lists=" + lists.map { list ->
                        list.children.map { view -> view.getTag(R.id.workspace_list) }.toList()
                    }.toList())
            }
        }
        screen.onActivity { check(model.entries.map(CloudFile::id) == case.ids.take(300)) }
        return JSONObject().put("case", case.name).put("frame_ms", frameNanos / 1_000_000.0)
            .put("jni_ms", fixture.lastQueryNanos / 1_000_000.0).put("marker", marker)
    }

    private fun stats(values: List<Double>): JSONObject {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        val median = if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2 else sorted[middle]
        val p95 = sorted[ceil(sorted.size * .95).toInt() - 1]
        return JSONObject().put("n", sorted.size).put("median_ms", median).put("p95_ms", p95)
    }

    private data class SearchCase(val name: String, val request: JSONObject, val ids: List<String>)

    private class Fixture(context: Context) : AutoCloseable {
        private val input = File(context.cacheDir, "search-benchmark-input")
        private val manifest = JSONObject(File(input, "workload.json").readText())
        private val base = manifest.getString("base")
        private val owner = manifest.getString("owner")
        private val directory = Files.createTempDirectory(context.cacheDir.toPath(), "search-benchmark-").toFile()
        private val variables = listOf("PIKPAK_DRIVE_BASE_URL", "PIKPAK_AUTH_BASE_URL")
        private val previous = variables.associateWith(Os::getenv)
        @Volatile var lastQueryNanos = 0L
            private set
        val info: JSONObject
        val gateway = object : Gateway {
            override val supportsFilteredDriveSearch = true
            override val supportsDriveSearch = true
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
                "init" -> true
                "files" -> {
                    check(args.toMap()["parent"] == "")
                    JSONArray()
                }
                "drive_search_filtered" -> request(JSONObject().put("op", operation).apply {
                    args.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
                })
                else -> error("Unexpected fixture operation $operation")
            }
        }

        init {
            check(base == "http://127.0.0.1:9" && owner == "synthetic-search-benchmark-v1")
            check(manifest.getInt("count") == 100_000)
            val digest = MessageDigest.getInstance("SHA-256")
            for (part in listOf(base, base, owner)) {
                val bytes = part.encodeToByteArray()
                digest.update(ByteBuffer.allocate(8).putLong(bytes.size.toLong()).array())
                digest.update(bytes)
            }
            val fileName = digest.digest().joinToString("") { "%02x".format(it) } + ".sqlite3"
            val index = File(File(directory, "folder-index").apply { mkdirs() }, fileName)
            File(input, "search.sqlite3").copyTo(index)
            SQLiteDatabase.openDatabase(index.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("UPDATE checkpoint SET checked_at=?", arrayOf(System.currentTimeMillis() / 1_000))
            }
            variables.forEach { Os.setenv(it, base, true) }
            info = request(JSONObject().put("op", "core_info")) as JSONObject
            check(info.getJSONArray("capabilities").toString().contains("\"drive_search_filtered\""))
            val sha = checkNotNull(InstrumentationRegistry.getArguments().getString("coreActiveSha"))
            check(CoreRuntime.active.sha256 == sha)
            check(File("/proc/self/maps").useLines { lines -> lines.any { it.contains("/cores/$sha.so") } })
            switchOwner(owner)
            CoreRuntime.recordHealthy(context)
        }

        fun switchOwner(owner: String) {
            val session = File(directory, "$owner.json")
            session.writeText(JSONObject().put("access_token", "fixture").put("refresh_token", "fixture")
                .put("expires_at_unix", 4102444800L).put("user_id", owner).toString())
            check(request(JSONObject().put("op", "init").put("path", session.path)) == true)
        }

        fun case(name: String): SearchCase {
            val value = manifest.getJSONObject("cases").getJSONObject(name)
            val ids = value.getJSONArray("ids")
            return SearchCase(name, value.getJSONObject("request"), List(ids.length(), ids::getString))
        }

        fun request(data: JSONObject): Any? {
            val text = data.toString()
            val time = SystemClock.elapsedRealtimeNanos()
            val reply = NativeClient.request(text)
            val duration = SystemClock.elapsedRealtimeNanos() - time
            if (data.getString("op") == "drive_search_filtered") lastQueryNanos = duration
            val json = JSONObject(reply)
            check(!json.has("error")) { reply }
            return json.opt("value").takeUnless { it == JSONObject.NULL }
        }

        override fun close() {
            try {
                request(JSONObject().put("op", "init").put("path", File(directory, "empty-session.json").path))
            } finally {
                previous.forEach { (key, value) -> if (value == null) Os.unsetenv(key) else Os.setenv(key, value, true) }
                directory.deleteRecursively()
            }
        }
    }
}
