package com.snaix.pikpak.library.metadata

import android.graphics.Bitmap
import android.graphics.PointF
import android.media.FaceDetector
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Crop around the eyes on a single-performer cover. No face recognition or upload. */
internal fun coverPortrait(cover: Bitmap): ByteArray? {
    val width = cover.width and -2
    if (width < 48 || cover.height < 48) return null
    val input = Bitmap.createScaledBitmap(cover, width, cover.height, true).copy(Bitmap.Config.RGB_565, false)
    val faces = arrayOfNulls<FaceDetector.Face>(4)
    val count = FaceDetector(width, input.height, faces.size).findFaces(input, faces)
    val candidates = faces.take(count).filterNotNull().filter {
        it.confidence() >= FaceDetector.Face.CONFIDENCE_THRESHOLD && it.eyesDistance() >= 12f
    }.sortedByDescending { it.eyesDistance() }
    val main = candidates.firstOrNull() ?: return null
    if (candidates.size > 1 && candidates[1].eyesDistance() > main.eyesDistance() * .6f) return null
    val eyes = PointF().also(main::getMidPoint)
    val size = (main.eyesDistance() * 3.3f).roundToInt().coerceAtMost(minOf(width, cover.height))
    val x = (eyes.x - size * .5f).roundToInt().coerceIn(0, width - size)
    val y = (eyes.y - size * .43f).roundToInt().coerceIn(0, cover.height - size)
    val crop = Bitmap.createBitmap(cover, x, y, size, size)
    return ByteArrayOutputStream().use { if (crop.compress(Bitmap.CompressFormat.JPEG, 90, it)) it.toByteArray() else null }
}
