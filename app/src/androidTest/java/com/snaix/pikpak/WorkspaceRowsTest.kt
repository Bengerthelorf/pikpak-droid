package com.snaix.pikpak

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.view.descendants
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.drive.DriveRowMetadata
import com.snaix.pikpak.drive.FileNameLabel
import com.snaix.pikpak.drive.preview.CloudPreviews
import com.snaix.pikpak.drive.preview.FileThumbnailView
import com.snaix.pikpak.transfer.LocalTransfer
import com.snaix.pikpak.transfer.TaskTab
import com.snaix.pikpak.transfer.TransferProgress
import com.snaix.pikpak.transfer.TransferStage
import com.snaix.pikpak.transfer.rateText
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.ui.icon
import com.snaix.pikpak.workspace.WorkspaceAdapter
import com.snaix.pikpak.workspace.WorkspaceRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class WorkspaceRowsTest {
    private fun withList(scale: Float? = null, test: (RecyclerView, WorkspaceAdapter) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync {
            result = runCatching {
                val scope = CoroutineScope(Dispatchers.Main)
                val adapter = WorkspaceAdapter(scope, CloudPreviews { null })
                val app = instrumentation.targetContext
                val context = if (scale == null) app else app.createConfigurationContext(Configuration().apply { fontScale = scale })
                val list = RecyclerView(ContextThemeWrapper(context, R.style.AppTheme))
                list.layoutManager = LinearLayoutManager(list.context)
                list.adapter = adapter
                list.itemAnimator = null
                try {
                    test(list, adapter)
                } finally {
                    list.adapter = null
                    scope.cancel()
                }
            }
        }
        checkNotNull(result).getOrThrow()
    }

    private fun layout(list: RecyclerView, width: Int = 1000) {
        list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, width, 1400)
    }

    @Test fun gridSymbolsUseTheirSlotAfterRecyclingAPhoto() = withList { list, _ ->
        val context = list.context
        val slot = FileThumbnailView(context, previewSize = 72, symbolSize = 47)
        val icon = checkNotNull(context.icon(Symbol.Video))
        val previews = CloudPreviews { null }
        val scope = CoroutineScope(Dispatchers.Main)
        val photo = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        val measure = View.MeasureSpec.makeMeasureSpec(context.dp(100), View.MeasureSpec.EXACTLY)
        fun bind(bitmap: Bitmap?): ImageView {
            slot.bind(null, previews, scope, icon, readyBitmap = bitmap)
            slot.measure(measure, measure)
            slot.layout(0, 0, slot.measuredWidth, slot.measuredHeight)
            return slot.descendants.filterIsInstance<ImageView>().first { it.visibility == View.VISIBLE }
        }
        try {
            val image = bind(photo)
            assertEquals(context.dp(72), image.width)
            assertEquals(ImageView.ScaleType.CENTER_CROP, image.scaleType)
            val symbol = bind(null)
            val bounds = RectF(symbol.drawable.bounds)
            symbol.imageMatrix.mapRect(bounds)
            assertEquals(context.dp(47).toFloat(), maxOf(bounds.width(), bounds.height()), 1f)
            assertEquals(symbol.width / 2f, bounds.centerX(), 1f)
            assertEquals(symbol.height / 2f, bounds.centerY(), 1f)
        } finally {
            slot.recycle()
            scope.cancel()
            photo.recycle()
        }
    }

    @Test fun narrowLargeTypeKeepsTheEtaAndFileMetadataReadable() = withList(1.8f) { list, adapter ->
        val transfer = LocalTransfer("job", TaskTab.Download, "Winter.mp4", 0,
            TransferProgress(TransferStage.Downloading, bytes = 340_000_000, byteTotal = 1_000_000_000),
            bytesPerSecond = 4_000_000)
        val rate = checkNotNull(transfer.rateText("\n"))
        assertEquals(2, rate.lines().size)
        val text = "Downloading · 34%\n340 MB / 1,000 MB\n$rate"
        val task = WorkspaceRow(transfer.title, text, Symbol.Download, taskId = transfer.id, progress = 34) {}
        val width = list.context.dp(320)
        adapter.submit(listOf(task))
        layout(list, width)
        fun assertVisible(label: String) {
            val row = list.findViewHolderForAdapterPosition(0)!!.itemView as ViewGroup
            val view = row.descendants.filterIsInstance<TextView>().single { it.text.toString() == label }
            assertEquals(View.VISIBLE, view.visibility)
            assertTrue((0 until view.lineCount).all { view.layout.getEllipsisCount(it) == 0 })
        }
        assertVisible(text)
        val file = WorkspaceRow("Winter.mp4", icon = Symbol.Video,
            driveMetadata = { DriveRowMetadata("2026-08-25", "8.8 MB") })
        adapter.submit(listOf(file))
        layout(list, width)
        assertVisible("8.8 MB\n2026-08-25")
    }

    @Test fun progressBindsOnlyOneRowAndClickUsesTheLatestTask() = withList { list, adapter ->
        var clicked = ""
        fun rows(index: Int, percent: Int) = List(100) { id ->
            val value = if (id == 0) percent else 15
            WorkspaceRow("Same name", "$value%", Symbol.Download, taskId = "$id", progress = value) {
                clicked = "$id-$index"
            }
        }
        adapter.submit(rows(0, 10))
        layout(list)
        var resets = 0
        val changes = mutableListOf<Pair<Int, Any?>>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() { resets++ }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                repeat(itemCount) { changes.add(positionStart + it to payload) }
            }
        })
        adapter.submit(rows(1, 13), incremental = true)
        layout(list)
        adapter.submit(rows(2, 13), incremental = true)
        layout(list)
        assertEquals(0, resets)
        assertEquals(0, changes.single().first)
        assertNotNull(changes.single().second)
        val row = list.findViewHolderForAdapterPosition(0)!!.itemView as ViewGroup
        assertEquals(13, row.descendants.filterIsInstance<SeslProgressBar>().single { !it.isIndeterminate }.progress)
        assertTrue(row.getChildAt(0).performClick())
        assertEquals("0-2", clicked)
    }

    @Test fun longNameKeepsExtensionAndResetsWhenTheRowIsReused() = withList { list, _ ->
        val title = FileNameLabel(list.context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            maxLines = 2
            textSize = 16f
        }
        val original = "旅行 📂 北海道の冬景色 ".repeat(10) + "part2.mkv"
        title.bindName(original, fileName = true, starred = true)
        fun measure(width: Int) {
            title.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        }
        measure(512)
        assertTrue(title.text.toString().endsWith(".mkv"))
        assertTrue(title.text.contains('…'))
        assertEquals(0, title.layout.getEllipsisCount(1))
        assertTrue(title.contentDescription.toString().contains(original))
        measure(12000)
        assertEquals(original, title.text.toString())
        title.bindName("New folder", fileName = false)
        measure(512)
        assertEquals("New folder", title.text.toString())
        assertNull(title.compoundDrawablesRelative[0])
        assertNull(title.contentDescription)
    }

    @Test fun recycledPreviewGivesTheWholeTargetBackToTheFolder() = withList { list, adapter ->
        val folder = WorkspaceRow("Folder", icon = Symbol.Folder, action = {})
        val holder = adapter.createViewHolder(list, 0)
        adapter.submit(listOf(folder.copy(previewThumbnail = {}, onLongClick = {})))
        adapter.onBindViewHolder(holder, 0)
        val row = holder.itemView as ViewGroup
        val icon = row.descendants.filterIsInstance<FileThumbnailView>().single()
        assertTrue(icon.isClickable && icon.isLongClickable)
        adapter.submit(listOf(folder))
        adapter.onBindViewHolder(holder, 0)
        assertFalse(icon.isClickable || icon.isLongClickable || icon.isFocusable)
        val target = row.getChildAt(0)
        assertTrue(target.isClickable)
        assertFalse(target.isLongClickable)
        adapter.submit(listOf(WorkspaceRow("Heading", section = true)))
        adapter.onBindViewHolder(holder, 0)
        assertFalse(target.isClickable || target.isLongClickable)
        adapter.onViewRecycled(holder)
    }
}
