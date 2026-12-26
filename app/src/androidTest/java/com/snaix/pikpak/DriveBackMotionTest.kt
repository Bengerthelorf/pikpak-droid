package com.snaix.pikpak

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.widget.ImageView
import androidx.appcompat.widget.SeslProgressBar
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.appbar.AppBarLayout
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.drive.DriveBreadcrumbs
import com.snaix.pikpak.drive.FolderPageLayout
import com.snaix.pikpak.drive.preview.CloudPreviews
import com.snaix.pikpak.workspace.Page
import com.snaix.pikpak.workspace.WorkspaceAdapter
import com.snaix.pikpak.workspace.WorkspaceRow
import com.snaix.pikpak.workspace.WorkspaceLocation
import com.snaix.pikpak.workspace.alignWithWorkspace
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real SESL views with isolated local rows. No cloud files or system
 * edge injection are needed for the animation and thumbnail position checks. */
class DriveBackMotionTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val parent = WorkspaceLocation(Page.Files)
    private val child = WorkspaceLocation(Page.Files, Folder("child", "Documents"), parent = parent)
    private lateinit var crumbs: DriveBreadcrumbs

    private fun onMain(block: () -> Unit) {
        var outcome: Result<Unit>? = null
        runner.runOnMainSync { outcome = runCatching(block) }
        checkNotNull(outcome).getOrThrow()
    }

    private fun settingsWindow(): SettingsActivity {
        // A device controller can open Test settings on its own visible surface. Do not
        // wake the phone, change the lock screen or skip the production visibility guard.
        if (InstrumentationRegistry.getArguments().getString("waitForSettings") == "true") {
            val entry = runner.addMonitor(SettingsActivity::class.java.name, null, false)
            try {
                runner.sendStatus(2, Bundle().apply { putString("stage", "waiting_for_settings") })
                return checkNotNull(runner.waitForMonitorWithTimeout(entry, 60_000) as? SettingsActivity) {
                    "Open Settings inside the Test app"
                }
            } finally {
                runner.removeMonitor(entry)
            }
        }
        return runner.startActivitySync(Intent(runner.targetContext, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SettingsActivity
    }

    @Test fun cancelAndCommitRestoreTheRightPageAndHeader() {
        val host = settingsWindow()
        try {
            lateinit var root: NavDrawerLayout
            val laidOut = CountDownLatch(1)
            onMain {
                root = host.layoutInflater.inflate(R.layout.workspace, null) as NavDrawerLayout
                root.isExpandable = true
                crumbs = DriveBreadcrumbs(root.findViewById(R.id.workspace_path), {}, {})
                crumbs.bind(child)
                val content = root.findViewById<View>(R.id.workspace_content)
                root.findViewById<SeslProgressBar>(R.id.workspace_drive_progress).apply {
                    alignWithWorkspace(content, drivePage = true, breadcrumbs = crumbs)
                    visibility = View.VISIBLE
                    isIndeterminate = false
                    max = 100
                    progress = 50
                }
                root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                    if (r > l && b > t) laidOut.countDown()
                }
                host.addContentView(root, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            assertTrue("Test window must be visible", laidOut.await(5, TimeUnit.SECONDS))
            runner.waitForIdleSync()
            onMain {
                val pages = root.findViewById<FolderPageLayout>(R.id.workspace_folder_pages)
                val list = root.findViewById<RecyclerView>(R.id.workspace_list)
                val path = root.findViewById<View>(R.id.workspace_path)
                verifyIndicator(root, path)
                val bar = root.appBarLayout
                val coordinator = bar.parent as CoordinatorLayout
                val behavior = (bar.layoutParams as CoordinatorLayout.LayoutParams).behavior as AppBarLayout.Behavior
                val range = bar.totalScrollRange
                val height = path.height
                val dimensions = "range=$range height=$height width=${pages.width} shown=${pages.isShown}"
                assertTrue(dimensions, pages.isShown && range > 0 && height > 0 && pages.width > 0)
                val preview = RecyclerView(host)
                val initialImportance = preview.importantForAccessibility
                val initialFocus = preview.descendantFocusability
                val trail = root.findViewById<ViewGroup>(R.id.workspace_path_scroll)
                val original = trail.getChildAt(0)
                val header = { crumbs.preview(parent) }
                for (direction in listOf(1f, -1f)) for (offset in listOf(0, -range / 2, -range)) {
                    behavior.topAndBottomOffset = offset
                    coordinator.dispatchDependentViewsChanged(bar)
                    pages.startBack(parent, direction, header) { preview }
                    assertEquals(dimensions, 2, pages.childCount)
                    for (step in listOf(.12f, .52f, .24f)) {
                        pages.progressBack(step)
                        val fraction = list.translationX / (direction * pages.width)
                        assertTrue(fraction > 0f && fraction < 1f)
                        assertEquals(offset, behavior.topAndBottomOffset)
                        assertEquals(height, path.height)
                        assertEquals(2, trail.childCount)
                        assertEquals((1f - fraction / .55f).coerceIn(0f, 1f), original.alpha, .001f)
                        assertEquals(-direction * pages.width * .28f * (1f - fraction), preview.translationX, 1f)
                    }
                    pages.cancelBack()
                    // A second gesture may interrupt the cancel animation before its last frame.
                    pages.settle()
                    assertEquals(1, pages.childCount)
                    assertSame(list, pages.getChildAt(0))
                    assertNull(preview.parent)
                    assertEquals(initialImportance, preview.importantForAccessibility)
                    assertEquals(initialFocus, preview.descendantFocusability)
                    assertEquals(offset, behavior.topAndBottomOffset)
                    assertEquals(0f, list.translationX, 0f)
                    assertEquals(0f, preview.translationX, 0f)
                    assertEquals(1f, path.alpha, 0f)
                    assertEquals(View.VISIBLE, path.visibility)
                    assertEquals(1, trail.childCount)
                    assertSame(original, trail.getChildAt(0))
                    assertEquals(1f, original.alpha, 0f)
                }
            }
            lateinit var childMark: Marker
            onMain {
                val childList = root.findViewById<RecyclerView>(R.id.workspace_list)
                childMark = populate(childList, host.lifecycleScope, 8, -15, Color.BLUE)
            }
            runner.waitForIdleSync()
            verifySettlement(root, host.lifecycleScope, childMark, commit = false, direction = -1f)
            verifySettlement(root, host.lifecycleScope, childMark, commit = true, direction = 1f)
        } finally {
            onMain { if (!host.isDestroyed) host.finish() }
        }
    }

    private fun verifyIndicator(root: NavDrawerLayout, path: View) {
        val indicator = root.findViewById<SeslProgressBar>(R.id.workspace_drive_progress)
        val content = root.findViewById<View>(R.id.workspace_content)
        fun top(view: View) = IntArray(2).also { view.getLocationInWindow(it) }[1]
        val image = Bitmap.createBitmap(indicator.width, indicator.height, Bitmap.Config.ARGB_8888)
        indicator.draw(Canvas(image))
        val painted = (0 until image.height).filter { y ->
            Color.alpha(image.getPixel(image.width / 4, y)) > 0
        }
        assertTrue("No visible progress track", painted.isNotEmpty())
        val start = top(indicator) + painted.first() - top(content)
        val end = top(indicator) + painted.last() + 1 - top(content)
        val strip = Bitmap.createBitmap(path.width, path.height, Bitmap.Config.ARGB_8888)
        path.background.draw(Canvas(strip))
        val fill = (0 until strip.height).filter { y -> Color.alpha(strip.getPixel(strip.width / 2, y)) > 0 }
        val gap = top(path) - top(content) + fill.first()
        runner.sendStatus(2, Bundle().apply {
            putString("geometry", "${root.appBarLayout.totalScrollRange}/${fill.size}/${path.height}/${content.paddingTop}")
        })
        val placement = "$start/$end/$gap"
        runner.sendStatus(2, Bundle().apply { putString("progress", placement) })
        assertTrue(placement, start > 0 && end < gap)
        indicator.visibility = View.GONE
    }

    private data class Frame(val fraction: Float, val offset: Int, val height: Int, val top: Int, val preview: Float)

    private class Marker(val index: Int, val offset: Int, val bitmap: Bitmap) {
        // Record failures for the test thread. Never throw from an Android draw callback.
        fun top(list: RecyclerView): Int? {
            val row = list.findViewHolderForAdapterPosition(index)?.itemView as? ViewGroup ?: return null
            if (row.top != offset) return null
            val image = row.descendants.filterIsInstance<ImageView>().firstOrNull {
                it.isShown && (it.drawable as? BitmapDrawable)?.bitmap === bitmap
            } ?: return null
            return IntArray(2).also { image.getLocationInWindow(it) }[1]
        }
    }

    private fun populate(list: RecyclerView, scope: CoroutineScope, index: Int, offset: Int, color: Int): Marker {
        val image = Bitmap.createBitmap(42, 42, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val layout = LinearLayoutManager(list.context)
        list.layoutManager = layout
        list.itemAnimator = null
        list.adapter = WorkspaceAdapter(scope, CloudPreviews { null }).apply {
            submit(List(48) { WorkspaceRow("Sample $it", fileId = "$it", thumbnailBitmap = image) })
        }
        layout.scrollToPositionWithOffset(index, offset)
        return Marker(index, offset, image)
    }

    private fun verifySettlement(
        root: NavDrawerLayout, scope: CoroutineScope, childMark: Marker, commit: Boolean, direction: Float,
    ) {
        val finished = CountDownLatch(1)
        val frames = mutableListOf<Frame>()
        val markers = mutableListOf<Pair<Int?, Int?>>()
        lateinit var parentMark: Marker
        lateinit var preview: RecyclerView
        lateinit var list: RecyclerView
        lateinit var pages: FolderPageLayout
        lateinit var path: View
        lateinit var behavior: AppBarLayout.Behavior
        var height = 0
        var offset = 0
        var startTop = 0
        lateinit var trail: ViewGroup
        lateinit var source: View
        lateinit var target: View
        fun top() = IntArray(2).also { pages.getLocationInWindow(it) }[1]
        onMain {
            pages = root.findViewById(R.id.workspace_folder_pages)
            list = root.findViewById(R.id.workspace_list)
            path = root.findViewById(R.id.workspace_path)
            height = path.height
            val bar = root.appBarLayout
            behavior = (bar.layoutParams as CoordinatorLayout.LayoutParams).behavior as AppBarLayout.Behavior
            offset = behavior.topAndBottomOffset
            startTop = top()
            trail = root.findViewById(R.id.workspace_path_scroll)
            source = trail.getChildAt(0)
            preview = RecyclerView(root.context)
            parentMark = populate(preview, scope, 17, -46, Color.RED)
            assertNotNull(childMark.top(list))
            pages.startBack(parent, direction, header = { crumbs.preview(parent) }) { preview }
            target = trail.getChildAt(0)
            assertNotSame(source, target)
            assertEquals(2, pages.childCount)
            pages.progressBack(.5f)
            pages.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (pages.childCount == 2) {
                        markers += childMark.top(list) to parentMark.top(preview)
                        frames += Frame(list.translationX / (direction * pages.width),
                            behavior.topAndBottomOffset, path.height, top(), preview.translationX)
                    } else {
                        pages.viewTreeObserver.removeOnPreDrawListener(this)
                        finished.countDown()
                    }
                    return true
                }
            })
            if (commit) {
                pages.navigate(child, parent, animate = true, replaceContent = true) { preview }
                crumbs.bind(parent)
            } else pages.cancelBack()
        }
        assertTrue("The transition did not settle", finished.await(5, TimeUnit.SECONDS))
        onMain {
            assertTrue("Expected intermediate positions", frames.map { it.fraction }.distinct().size >= 2)
            val width = pages.width
            val trace = frames.joinToString(" ") { "${it.offset}/${it.height}/${it.top}" }
            runner.sendStatus(2, Bundle().apply { putString(if (commit) "commit" else "cancel", trace) })
            for (frame in frames) {
                val visible = 1f - frame.fraction
                assertEquals(trace, offset, frame.offset)
                assertEquals(trace, height, frame.height)
                assertEquals(trace, startTop, frame.top)
                assertEquals(trace, -direction * width * .28f * visible, frame.preview, 1f)
            }
            assertTrue(trace, frames.zipWithNext().all { (a, b) ->
                if (commit) a.fraction <= b.fraction else a.fraction >= b.fraction
            })
            val anchors = markers.distinct()
            assertEquals("Thumbnail moved during the gesture: $anchors", 1, anchors.size)
            val (childTop, parentTop) = anchors.single()
            assertNotNull("Missing child image or scroll anchor", childTop)
            assertNotNull("Missing parent image or scroll anchor", parentTop)
            if (commit) assertEquals(parentTop, parentMark.top(preview))
            else assertEquals(childTop, childMark.top(list))
            runner.sendStatus(2, Bundle().apply {
                putString(if (commit) "images_commit" else "images_cancel", "$childTop/$parentTop/${markers.size}")
            })
            assertEquals(1, pages.childCount)
            assertSame(if (commit) preview else list, pages.getChildAt(0))
            assertEquals(0f, pages.getChildAt(0).translationX, 0f)
            assertEquals(offset, behavior.topAndBottomOffset)
            assertEquals(startTop, top())
            assertEquals(View.VISIBLE, path.visibility)
            assertEquals(1, trail.childCount)
            assertSame(if (commit) target else source, trail.getChildAt(0))
            assertEquals(1f, trail.getChildAt(0).alpha, 0f)
            assertEquals(1f, path.alpha, 0f)
        }
    }
}
