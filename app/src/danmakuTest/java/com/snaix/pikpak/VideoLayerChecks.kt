package com.snaix.pikpak

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.view.allViews
import androidx.media3.ui.PlayerView
import org.junit.Assert.assertTrue

internal fun loadTestDanmaku(activity: PlaybackActivity): DanmakuOverlay {
    val layer = activity.videoLayer!!.view as DanmakuOverlay
    layer.display((0L until 80_000 step 3_500).map { time ->
        DanmakuComment(time, 5, if (time / 3_500 % 2 == 0L) Color.RED else Color.GREEN, "Test")
    })
    return layer
}

internal fun assertDanmaku(surface: PlayerView, layer: android.view.View?, expectedColor: Int) {
    requireNotNull(layer)
    val attached = surface.allViews.filterIsInstance<DanmakuOverlay>().single()
    assertTrue("the visible video owns the same timed comments", attached === layer && layer.isAttachedToWindow && layer.isShown)
    val width = minOf(layer.width, 250)
    val height = minOf(layer.height, 120)
    assertTrue("video overlay was laid out", width > 0 && height > 0)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.translate((width - layer.width) / 2f, 0f)
        layer.draw(canvas)
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        assertTrue("rendered the comment at the media clock position", expectedColor in pixels)
    } finally {
        bitmap.recycle()
    }
}
