package com.snaix.pikpak

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WorkspaceGridTest {
    @Test fun firstLayoutAndRecycledRowsUseTheSameWidth() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        instrument.runOnMainSync {
            val context = instrument.targetContext
            val list = LayoutInflater.from(context).inflate(R.layout.workspace_list, null) as WorkspaceList
            val grid = GridLayoutManager(context, 2)
            list.layoutManager = grid
            val side = context.dp(8)
            list.setPadding(side, 0, side, 0)
            list.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = 50
                override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
                    object : RecyclerView.ViewHolder(View(context).apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(160))
                    }) {}
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
            }
            fun checkGrid(widthDp: Int, columns: Int) {
                val width = context.dp(widthDp)
                val height = context.dp(480)
                list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                list.layout(0, 0, width, height)
                assertEquals(columns, grid.spanCount)
                for (dy in listOf(0, height, -height)) {
                    list.scrollBy(0, dy)
                    assertTrue(list.childCount >= columns)
                    repeat(list.childCount) { index ->
                        assertTrue(abs(list.getChildAt(index).width - (width - 2 * side).toFloat() / columns) <= 1f)
                    }
                }
            }
            list.configureGrid(WorkspaceLocation(Page.Library, libraryBrowse = LibraryBrowsePage.Category(LibraryCategory.Unclassified)))
            checkGrid(384, 3)
            checkGrid(320, 2)
            checkGrid(384, 3)
            list.configureGrid(WorkspaceLocation(Page.Library, libraryBrowse = LibraryBrowsePage.Genres))
            checkGrid(384, 2)
            list.configureGrid(WorkspaceLocation(Page.Library))
            checkGrid(384, 3)
            list.configureGrid(WorkspaceLocation(Page.Files))
            checkGrid(384, 2)
        }
    }
}
