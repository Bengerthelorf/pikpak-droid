package com.snaix.pikpak

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.BackEventCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.RecyclerView
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.ceil

class WorkspaceFrameBaselineTest {
    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun warmedFolderScrollAndPredictiveBack() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("workspaceFrameBaseline") == "true")
        val context = instrumentation.targetContext
        fun entry(id: String, name: String, kind: String) =
            JSONObject().put("id", id).put("name", name).put("kind", kind)

        val folder = CloudFile("baseline-folder", "Baseline folder", folder = true)
        val root = JSONArray().put(entry(folder.id, folder.name, "Folder"))
        val children = JSONArray().apply {
            for (index in 0 until 500) {
                put(entry("file-$index", "Baseline file ${index.toString().padStart(3, '0')}.txt", "File"))
            }
        }
        val cloud = object : Gateway {
            override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
                "init" -> true
                "files" -> if (args.toMap()["parent"] == folder.id) children else root
                "account" -> JSONObject()
                else -> JSONArray()
            }
        }
        WorkspaceFixtureApplication(context).use { app ->
            app.appearancePreferences().edit()
                .putBoolean(DRIVE_FOLDER_STATS, false)
                .putBoolean(APPEARANCE_PREVIEW_CACHE, false)
                .putBoolean(APPEARANCE_THUMBNAILS, false)
                .commit()
            val history = TransferHistory(app)
            history.authenticate("baseline@example.invalid") {}
            val intent = Intent(context, MainActivity::class.java)
            launchFixtureActivity(MainActivity::class.java, intent).use { screen ->
                val model = screen.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(app, cloud, transferHistory = history) }
                    })["workspace-frame-baseline", CloudModel::class.java].also { activity.showFixture(it) }
                }
                val window = screen.onActivity { it.window }
                val refreshRate = screen.onActivity { checkNotNull(it.display).refreshRate }
                val scroll = Frames()
                val back = Frames()
                fun awaitFolder(id: String, count: Int) {
                    val timeout = SystemClock.elapsedRealtime() + 10_000
                    do {
                        if (screen.onActivity {
                                val pages = it.findViewById<FolderPageLayout>(R.id.workspace_folder_pages)
                                val list = pages?.findViewById<RecyclerView>(R.id.workspace_list)
                                model.folder.id == id && !model.loading && model.entries.size == count &&
                                    pages?.childCount == 1 && (list?.childCount ?: 0) > 0
                            }) return
                        SystemClock.sleep(24)
                    } while (SystemClock.elapsedRealtime() < timeout)
                    error("Folder $id did not become visible with $count items")
                }
                fun measure(frames: Frames, action: () -> Unit) {
                    screen.onActivity {
                        window.addOnFrameMetricsAvailableListener(frames, Handler(Looper.getMainLooper()))
                    }
                    try {
                        action()
                        SystemClock.sleep(160)
                    } finally {
                        screen.onActivity { window.removeOnFrameMetricsAvailableListener(frames) }
                    }
                }
                awaitFolder("", 1)
                // Prime the fixture and parent preview before sampling.
                screen.onActivity { model.openFolder(folder) }
                awaitFolder(folder.id, children.length())
                screen.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                awaitFolder("", 1)

                repeat(10) {
                    screen.onActivity { model.openFolder(folder) }
                    awaitFolder(folder.id, children.length())
                    measure(scroll) {
                        screen.onActivity {
                            val list = it.findViewById<RecyclerView>(R.id.workspace_list)
                            list.smoothScrollBy(0, context.dp(1200), null, 350)
                        }
                        SystemClock.sleep(420)
                    }
                    measure(back) {
                        repeat(12) { index ->
                            val event = BackEventCompat(8f, 120f, index / 12f, BackEventCompat.EDGE_LEFT)
                            screen.onActivity { activity ->
                                val dispatcher = activity.onBackPressedDispatcher
                                if (index == 0) dispatcher.dispatchOnBackStarted(event)
                                else dispatcher.dispatchOnBackProgressed(event)
                            }
                            SystemClock.sleep(16)
                        }
                        screen.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                        awaitFolder("", 1)
                    }
                }
                assertTrue("Scroll frame metrics were empty", scroll.durations.isNotEmpty())
                assertTrue("Back frame metrics were empty", back.durations.isNotEmpty())
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("workspaceRefreshHz", refreshRate.toString())
                    putString("workspaceScroll", scroll.summary())
                    putString("workspacePredictiveBack", back.summary())
                })
            }
        }
    }

    private class Frames : Window.OnFrameMetricsAvailableListener {
        val durations = mutableListOf<Long>()
        private var late = 0
        private var withDeadline = 0
        private var droppedReports = 0

        override fun onFrameMetricsAvailable(window: Window, metrics: FrameMetrics, dropCountSinceLastInvocation: Int) {
            droppedReports += dropCountSinceLastInvocation
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration <= 0 || metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return
            durations += duration
            val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
            if (deadline > 0) {
                withDeadline++
                if (duration > deadline) late++
            }
        }

        fun summary(): String {
            val ordered = durations.sorted()
            fun percentile(p: Double) = ordered[ceil(ordered.size * p).toInt() - 1] / 1_000_000.0
            return "frames=${ordered.size} p50_ms=${percentile(0.5)} p95_ms=${percentile(0.95)} " +
                "late=$late deadlines=$withDeadline dropped_reports=$droppedReports"
        }
    }
}
