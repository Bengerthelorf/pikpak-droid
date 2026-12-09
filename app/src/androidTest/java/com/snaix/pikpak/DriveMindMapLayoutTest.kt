package com.snaix.pikpak

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DriveMindMapLayoutTest {
    @Test fun centersParentsBetweenTheirChildrenAndKeepsUnevenBranchesSeparated() {
        val outline = listOf(
            item(0, null),
            item(1, 0), item(2, 1), item(3, 1),
            item(4, 0),
            item(5, 0), item(6, 5), item(7, 6),
        )
        val layout = place(outline)
        assertEquals(outline, layout.map(DriveMindMapNode::item))
        val bounds = layout.map(DriveMindMapNode::bounds)
        assertEquals(0f, bounds[0].left, 0f)
        assertEquals(0f, bounds[0].centerY(), 0f)
        assertEquals(144f, bounds[1].left, 0f)
        assertEquals(288f, bounds[2].left, 0f)
        assertCentered(bounds[0], bounds[1], bounds[5])
        assertCentered(bounds[1], bounds[2], bounds[3])
        assertCentered(bounds[5], bounds[6], bounds[6])
        assertCentered(bounds[6], bounds[7], bounds[7])
        for (i in bounds.indices) for (j in i + 1 until bounds.size) {
            assertFalse(RectF.intersects(bounds[i], bounds[j]))
        }
    }

    @Test fun laysOutDeepPathsWithoutRecursion() {
        val length = 12_000
        val outline = List(length) { depth -> item(depth, (depth - 1).takeIf { it >= 0 }) }
        val layout = place(outline)
        assertEquals(length, layout.size)
        assertEquals((length - 1) * 144f, layout.last().bounds.left, 0f)
        assertEquals(0f, layout.last().bounds.centerY(), 0f)
    }

    private fun item(key: Int, parent: Int?) = DriveMindMapItem(key, parent, key.toString(), null)

    private fun place(items: List<DriveMindMapItem>) = layoutDriveMindMap(items, 120f, 36f, 24f, 12f)

    private fun assertCentered(parent: RectF, first: RectF, last: RectF) {
        assertEquals((first.centerY() + last.centerY()) / 2f, parent.centerY(), 0f)
    }
}
