package com.snaix.pikpak.drive.tree

import android.graphics.RectF
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.symbol

internal data class DriveMindMapItem(
    val key: Int,
    val parentKey: Int?,
    val title: String,
    val symbol: Symbol?,
    val folder: Boolean = false,
    val expanded: Boolean = false,
)

internal data class DriveMindMapNode(val item: DriveMindMapItem, val bounds: RectF)

/** Lays out visible items in pre-order and keeps the root anchored at left 0, center Y 0. */
internal fun layoutDriveMindMap(
    items: List<DriveMindMapItem>,
    nodeWidth: Float,
    nodeHeight: Float,
    horizontalGap: Float,
    verticalGap: Float,
): List<DriveMindMapNode> {
    if (items.isEmpty()) return emptyList()
    require(nodeWidth > 0 && nodeHeight > 0 && horizontalGap >= 0 && verticalGap >= 0)

    val depths = IntArray(items.size)
    val firstChildren = IntArray(items.size) { -1 }
    val lastChildren = IntArray(items.size)
    val path = IntArray(items.size)
    var pathSize = 0
    for ((index, item) in items.withIndex()) {
        val parentKey = item.parentKey
        if (parentKey == null) {
            require(index == 0) { "Expected one root" }
        } else {
            while (pathSize > 0 && items[path[pathSize - 1]].key != parentKey) pathSize--
            require(pathSize > 0) { "Expected a visible parent in pre-order" }
            val parent = path[pathSize - 1]
            if (firstChildren[parent] == -1) firstChildren[parent] = index
            lastChildren[parent] = index
        }
        depths[index] = pathSize
        path[pathSize++] = index
    }

    // Leaves occupy one row each. A parent sits halfway between its first and last child.
    val centers = FloatArray(items.size)
    val rowSpacing = nodeHeight + verticalGap
    var nextLeafCenter = 0f
    for (index in items.indices.reversed()) {
        val first = firstChildren[index]
        if (first == -1) {
            centers[index] = nextLeafCenter
            nextLeafCenter -= rowSpacing
        } else {
            centers[index] = (centers[first] + centers[lastChildren[index]]) * 0.5f
        }
    }

    val columnSpacing = nodeWidth + horizontalGap
    val topOffset = centers[0] + nodeHeight * 0.5f
    return items.mapIndexed { index, item ->
        val left = depths[index] * columnSpacing
        val top = centers[index] - topOffset
        DriveMindMapNode(item, RectF(left, top, left + nodeWidth, top + nodeHeight))
    }
}
