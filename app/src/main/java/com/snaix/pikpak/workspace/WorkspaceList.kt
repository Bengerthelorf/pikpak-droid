package com.snaix.pikpak.workspace

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.library.LibraryBrowsePage
import com.snaix.pikpak.ui.dp

internal class WorkspaceList(context: Context, attrs: AttributeSet?) : RecyclerView(context, attrs) {
    private var minimumTileWidth = context.dp(135)

    fun configureGrid(location: WorkspaceLocation) {
        val width = context.dp(when {
            location.page != Page.Library -> 135
            location.libraryBrowse == LibraryBrowsePage.Genres -> 162
            else -> 112
        })
        if (width != minimumTileWidth) {
            minimumTileWidth = width
            requestLayout()
        }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // Set spans before RecyclerView measures any row, including on the very first frame.
        // A post-layout change leaves attached rows at their previous width until recycled.
        val grid = layoutManager as? GridLayoutManager
        val available = MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        if (grid != null && available > 0) {
            val columns = (available / minimumTileWidth).coerceIn(1, 6)
            if (grid.spanCount != columns) grid.spanCount = columns
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}
