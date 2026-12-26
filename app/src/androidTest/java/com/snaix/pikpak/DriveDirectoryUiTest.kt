package com.snaix.pikpak

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.graphics.ColorUtils
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.drive.*
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.drive.preview.CloudPreviews
import com.snaix.pikpak.drive.preview.FileThumbnailView
import com.snaix.pikpak.workspace.WorkspaceAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import com.snaix.pikpak.ui.controlTouchSize
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.workspace.Page
import com.snaix.pikpak.workspace.WorkspaceLocation
import com.snaix.pikpak.workspace.WorkspaceRow
import com.snaix.pikpak.workspace.alignWithWorkspace
import org.junit.Assert.*
import org.junit.Test

class DriveDirectoryUiTest {
    private val root = WorkspaceLocation(Page.Files)
    private val folder = WorkspaceLocation(Page.Files, Folder("one", "Pictures"), parent = root)

    @Test fun ordinaryFoldersShareTheBarInBothDirectionsButNotAcrossSearchOrTabs() {
        val nested = WorkspaceLocation(Page.Files, Folder("two", "Trip"), parent = folder)
        assertTrue(folder.sharesDriveToolbar(root))
        assertTrue(folder.sharesDriveToolbar(nested))
        assertTrue(root.sharesDriveToolbar(nested))
        assertFalse(root.sharesDriveToolbar(null))
        assertFalse(root.sharesDriveToolbar(WorkspaceLocation(Page.Library)))
        assertFalse(folder.sharesDriveToolbar(root.copy(workspaceTabId = "other")))
        assertTrue(folder.copy(workspaceTabId = "one").sharesDriveToolbar(root.copy(workspaceTabId = "one")))
        val search = WorkspaceLocation(Page.Files, search = DriveSearch(Folder("", ""), "test"))
        assertFalse(folder.sharesDriveToolbar(search))
        assertFalse(search.sharesDriveToolbar(folder))
    }

    private fun onMain(scale: Float = 1f, block: (Context) -> Unit) {
        val runner = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        runner.runOnMainSync {
            result = runCatching {
                val base = runner.targetContext.createConfigurationContext(Configuration().apply { fontScale = scale })
                block(ContextThemeWrapper(base, R.style.AppTheme))
            }
        }
        checkNotNull(result).getOrThrow()
    }

    private fun layout(view: View, dp: Int = 320) {
        repeat(2) {
            view.measure(View.MeasureSpec.makeMeasureSpec(view.context.dp(dp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
    }

    private fun bar(context: Context): LinearLayout =
        LayoutInflater.from(context).inflate(R.layout.drive_breadcrumbs, null) as LinearLayout

    private fun paintedStrip(view: View): List<Int> {
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        // Detached fixtures have had layout, but no window draw to size the background yet.
        view.background.setBounds(0, 0, view.width, view.height)
        view.background.draw(Canvas(image))
        return (0 until image.height).map { y -> image.getPixel(image.width / 2, y) }
            .filter { Color.alpha(it) > 0 }
    }

    @Test fun compactStripKeepsFullTargetsAndSharesTheRefreshGap() = onMain { context ->
        val view = bar(context)
        val paths = DriveBreadcrumbs(view, {}, {})
        val indicator = LayoutInflater.from(context)
            .inflate(R.layout.workspace_drive_progress, FrameLayout(context), false) as SeslProgressBar
        val content = LinearLayout(context)
        for (location in listOf(root, folder, folder.copy(workspaceTabId = "tab"))) {
            paths.bind(location)
            indicator.alignWithWorkspace(content, drivePage = true, breadcrumbs = paths)
            layout(view)
            assertEquals(context.dp(36), paintedStrip(view).size)
            assertEquals(context.controlTouchSize, view.height)
            assertTrue(content.paddingTop <= 1)
            assertTrue(view.getChildAt(0).width >= context.controlTouchSize)
            assertTrue(view.getChildAt(0).height >= context.controlTouchSize)
        }
        paths.bind(WorkspaceLocation(Page.Favorites))
        indicator.alignWithWorkspace(content, drivePage = true, breadcrumbs = paths)
        assertEquals(context.dp(6), content.paddingTop)
        indicator.alignWithWorkspace(content, drivePage = false, breadcrumbs = paths)
        assertEquals(0, content.paddingTop)
        assertEquals(0f, indicator.translationY, 0f)
    }

    @Test fun rootAndAncestorsRemainReachableAndNavigationDoesNotResizeTheStrip() = onMain { context ->
        val view = bar(context)
        var visited: WorkspaceLocation? = null
        val paths = DriveBreadcrumbs(view, { visited = it }, {})
        paths.bind(root)
        layout(view)
        assertEquals(View.VISIBLE, view.visibility)
        val height = view.height
        assertTrue(height >= context.controlTouchSize)
        val home = view.getChildAt(0)
        assertFalse(home.isClickable)
        val child = WorkspaceLocation(Page.Files, Folder("two", "Year"), parent = folder)
        paths.bind(child)
        layout(view)
        assertEquals(height, view.height)
        assertTrue(home.performClick())
        assertSame(root, visited)
        val texts = view.descendants.filterIsInstance<TextView>().toList()
        assertTrue(texts.first { it.text == folder.title }.performClick())
        assertSame(folder, visited)
        assertFalse(texts.first { it.text == child.title }.isClickable)
        paths.bind(WorkspaceLocation(Page.Library))
        assertEquals(View.GONE, view.visibility)
        assertEquals(0, view.findViewById<ViewGroup>(R.id.workspace_path_scroll).childCount)
    }

    @Test fun deepPathsShowTheCurrentFolderAndKeepTabAndHomeActionsAtLargeFont() = onMain(1.5f) { context ->
        val view = bar(context)
        var tabs = 0
        var up: WorkspaceLocation? = null
        val crumbs = DriveBreadcrumbs(view, { up = it }, { tabs++ })
        val deep = (1..8).fold(folder) { previous, i ->
            WorkspaceLocation(Page.Files, Folder("dir$i", "A long folder name $i ".repeat(6)),
                parent = previous, workspaceTabId = "first")
        }
        crumbs.bind(deep)
        layout(view)
        val trail = view.descendants.filterIsInstance<HorizontalScrollView>().single()
        val names = trail.descendants.filterIsInstance<TextView>().toList()
        val last = names.last()
        val parent = names[names.lastIndex - 1]
        assertTrue(trail.scrollX > 0)
        assertTrue("Parent tap target must stay fully in the viewport", parent.left >= trail.scrollX)
        assertTrue(parent.width >= context.controlTouchSize)
        assertTrue(parent.height >= context.controlTouchSize)
        assertTrue(last.layout.height <= paintedStrip(view).size)
        assertTrue(parent.performClick())
        assertSame(deep.parent, up)
        assertTrue(last.width > 0 && last.width <= trail.width)
        assertTrue(last.right <= trail.scrollX + trail.width)
        assertEquals(context.getString(R.string.drive_current_location, deep.title), last.contentDescription)
        assertTrue(view.getChildAt(0).performClick())
        assertSame(root, up)
        assertTrue(view.getChildAt(view.childCount - 1).performClick())
        assertEquals(1, tabs)
        val offset = trail.scrollX
        val preview = checkNotNull(crumbs.preview(checkNotNull(deep.parent)))
        preview.moveTo(.75f)
        preview.finish(false)
        layout(view)
        assertSame(trail, view.descendants.filterIsInstance<HorizontalScrollView>().single())
        assertEquals(offset, trail.scrollX)
    }

    @Test fun currentPathMeetsTextContrastInLightDarkAndFallbackThemes() = onMain { base ->
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val configuration = Configuration(base.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            }
            for (style in listOf(R.style.AppTheme, R.style.AppTheme_Blue)) {
                val context = ContextThemeWrapper(base.createConfigurationContext(configuration), style)
                val view = bar(context)
                DriveBreadcrumbs(view, {}, {}).bind(folder)
                layout(view)
                val label = view.descendants.filterIsInstance<TextView>().first { it.text == folder.title }
                val fill = paintedStrip(view).first { Color.alpha(it) == 255 }
                val contrast = ColorUtils.calculateContrast(label.currentTextColor, fill)
                assertTrue("style=$style mode=$mode contrast=$contrast", contrast >= 4.5)
            }
        }
    }

    @Test fun layoutAndOrderStayAlignedAcrossListAndGrid() = onMain { context ->
        val header = DriveHeader(context)
        fun positions(view: DriveView): List<Int> {
            val outside = if (view == DriveView.List) 0 else 8
            header.bind(WorkspaceRow("8", driveHeader = DrivePresentation(view = view)))
            layout(header.itemView, 384 - 2 * outside)
            return (header.itemView as ViewGroup).descendants.filterIsInstance<ImageButton>().map {
                it.left + context.dp(outside)
            }.toList()
        }
        val controls = positions(DriveView.List)
        assertEquals(2, controls.size)
        assertEquals(controls, positions(DriveView.Icons))
        assertEquals(controls, positions(DriveView.List))
    }

    @Test fun folderSymbolDoesNotChangeRecycledFileIconsOrThumbnailSize() = onMain { context ->
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            val holder = WorkspaceAdapter.Holder(context)
            val previews = CloudPreviews { null }
            val folderRow = WorkspaceRow("Documents", icon = Symbol.Folder,
                driveMetadata = { DriveRowMetadata("2026-12-12", "14 MB") })
            fun iconWidth(row: WorkspaceRow): Int {
                holder.bind(row, true, scope, previews)
                layout(holder.itemView)
                val frame = (holder.itemView as ViewGroup).descendants.filterIsInstance<FileThumbnailView>().single()
                return frame.descendants.filterIsInstance<ImageView>().first { it.visibility == View.VISIBLE }.width
            }
            assertEquals(context.dp(44), iconWidth(folderRow))
            assertEquals(context.dp(25), iconWidth(folderRow.copy(title = "Note", icon = Symbol.Text)))
            val picture = android.graphics.Bitmap.createBitmap(64, 32, android.graphics.Bitmap.Config.ARGB_8888)
            assertEquals(context.dp(42), iconWidth(folderRow.copy(icon = Symbol.Image, thumbnailBitmap = picture)))
            assertEquals(context.dp(44), iconWidth(folderRow))
            holder.recycle()
        } finally {
            scope.cancel()
        }
    }

    @Test fun sortDirectionSortFieldAndLayoutHaveSeparateTappableTargets() = onMain(1.5f) { context ->
        val header = DriveHeader(context)
        val actions = mutableListOf<String>()
        fun bind(descending: Boolean) {
            header.bind(WorkspaceRow("8", driveHeader = DrivePresentation(sort = FileSort.ContentModified,
                descending = descending), action = { actions += "field" }, reverseSort = { actions += "direction" },
                overflow = { actions += "layout" }))
            layout(header.itemView)
        }
        bind(false)
        val views = (header.itemView as ViewGroup).descendants.toList()
        val buttons = views.filterIsInstance<ImageButton>()
        assertEquals(2, buttons.size)
        val sort = views.filterIsInstance<TextView>().single { it.isClickable }
        val order = buttons.last()
        val firstLabel = order.contentDescription
        for (control in listOf(buttons.first(), sort, order)) {
            assertTrue(control.width >= context.controlTouchSize)
            assertTrue(control.height >= context.controlTouchSize)
            assertTrue(control.right <= header.itemView.width)
            assertTrue(control.performClick())
        }
        assertEquals(listOf("layout", "field", "direction"), actions)
        bind(true)
        assertNotEquals(firstLabel, order.contentDescription)
        assertTrue(order.performClick())
        assertEquals(4, actions.size)
    }
}
