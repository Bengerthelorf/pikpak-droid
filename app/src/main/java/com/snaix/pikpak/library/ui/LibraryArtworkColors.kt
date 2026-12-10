package com.snaix.pikpak.library.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.contentTextColors
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.ui.themeColor
import java.util.WeakHashMap
import kotlin.math.roundToInt

internal data class LibraryDetailColors(val surface: Int, val bottom: Int, val header: Int)

internal class LibraryArtworkColors private constructor(
    val softArtwork: Bitmap,
    private val hue: Float,
    private val saturation: Float,
) {
    fun forTheme(context: Context): LibraryDetailColors {
        val neutral = context.themeColor(android.R.attr.colorBackground)
        val text = context.contentTextColors()?.defaultColor ?: context.themeColor(android.R.attr.textColorPrimary)
        val secondary = context.contentTextColors(secondary = true)?.defaultColor ?: text
        val dark = ColorUtils.calculateLuminance(text) > ColorUtils.calculateLuminance(neutral)
        val strength = saturation.coerceAtMost(.82f)
        fun tone(lightness: Float, chroma: Float = strength) =
            ColorUtils.HSLToColor(floatArrayOf(hue, chroma, lightness))
        fun readable(lightness: Float): Int {
            for (step in 0..8) {
                val adjusted = (lightness + step * if (dark) -.025f else .025f).coerceIn(0f, 1f)
                val color = tone(adjusted, if (dark) strength else strength * .52f)
                if (ColorUtils.calculateContrast(text, color) >= 4.5 &&
                    ColorUtils.calculateContrast(secondary, color) >= 4.5) return color
            }
            return neutral
        }
        return LibraryDetailColors(readable(if (dark) .28f else .82f), readable(if (dark) .17f else .91f), tone(.17f))
    }

    companion object {
        private val cache = WeakHashMap<Bitmap, LibraryArtworkColors>()

        fun cached(bitmap: Bitmap): LibraryArtworkColors? = synchronized(cache) { cache[bitmap] }

        fun from(bitmap: Bitmap): LibraryArtworkColors {
            cached(bitmap)?.let { return it }
            val scale = 32f / maxOf(bitmap.width, bitmap.height)
            val width = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val height = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            val sample = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Canvas(sample).drawBitmap(bitmap, null, android.graphics.Rect(0, 0, width, height),
                Paint(Paint.FILTER_BITMAP_FLAG))
            val pixels = IntArray(width * height)
            sample.getPixels(pixels, 0, width, 0, 0, width, height)
            val weights = FloatArray(24)
            val hues = IntArray(pixels.size) { -1 }
            val contributions = FloatArray(pixels.size)
            val hsl = FloatArray(3)
            pixels.forEachIndexed { index, color ->
                if (Color.alpha(color) < 224) return@forEachIndexed
                ColorUtils.colorToHSL(color, hsl)
                if (hsl[1] < .12f || hsl[2] !in .14f.. .86f) return@forEachIndexed
                val bucket = (hsl[0] / 15f).toInt().coerceIn(weights.indices)
                val y = index / width / height.toFloat()
                val weight = (.35f + hsl[1]) * (.55f + hsl[2]) * (.65f + y * y * 2.2f)
                hues[index] = bucket
                contributions[index] = weight
                weights[bucket] += weight
            }
            val dominant = weights.indices.maxBy { bucket ->
                weights[bucket] + weights[(bucket + 23) % 24] * .7f + weights[(bucket + 1) % 24] * .7f
            }
            var red = 0f
            var green = 0f
            var blue = 0f
            var total = 0f
            pixels.forEachIndexed { index, color ->
                val bucket = hues[index]
                if (bucket < 0 || (bucket - dominant + 25) % 24 > 2) return@forEachIndexed
                val weight = contributions[index]
                red += Color.red(color) * weight
                green += Color.green(color) * weight
                blue += Color.blue(color) * weight
                total += weight
            }
            if (total > 0f) ColorUtils.RGBToHSL((red / total).roundToInt(), (green / total).roundToInt(),
                (blue / total).roundToInt(), hsl) else hsl.fill(0f)
            // Expand the blurred texture with filtering before the shader samples it. This also
            // keeps the composite smooth on renderers that ignore Paint filtering for ComposeShader.
            val soft = Bitmap.createScaledBitmap(sample, width * 4, height * 4, true)
            sample.recycle()
            return LibraryArtworkColors(soft, hsl[0], hsl[1]).also { synchronized(cache) { cache.put(bitmap, it) } }
        }
    }
}

/** Blends a downsampled copy of the same crop into the detail surface. */
internal class LibraryArtworkFade(context: Context) : View(context) {
    private val fill = Paint()
    private val blur = Paint(Paint.FILTER_BITMAP_FLAG)
    private var sample: Bitmap? = null
    private var topAligned = false
    private var color = Color.BLACK
    private var imageHeight = 0
    private var captionY = 0

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun setArtwork(bitmap: Bitmap?, aligned: Boolean, surface: Int) {
        sample = bitmap
        topAligned = aligned
        color = surface
        updateShaders()
    }

    fun position(artHeight: Int, titleTop: Int) {
        if (imageHeight == artHeight && captionY == titleTop && fill.shader != null) return
        imageHeight = artHeight
        captionY = titleTop
        updateShaders()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = updateShaders()

    private fun updateShaders() {
        if (width <= 0 || height <= 0 || imageHeight <= 0) return
        val end = minOf(imageHeight.toFloat(), maxOf(2f, captionY + context.dp(7).toFloat()))
        val start = maxOf(0f, end - context.dp(132))
        fill.shader = LinearGradient(0f, start, 0f, end,
            intArrayOf(ColorUtils.setAlphaComponent(color, 0), ColorUtils.setAlphaComponent(color, 37),
                ColorUtils.setAlphaComponent(color, 162), color, color),
            floatArrayOf(0f, .32f, .63f, .92f, 1f), Shader.TileMode.CLAMP)
        blur.shader = sample?.let { bitmap ->
            val scale = maxOf(width.toFloat() / bitmap.width, imageHeight.toFloat() / bitmap.height)
            val image = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            if (Build.VERSION.SDK_INT >= 33) image.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            image.setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate((width - bitmap.width * scale) / 2f,
                    if (topAligned) 0f else (imageHeight - bitmap.height * scale) / 2f)
            })
            val mask = LinearGradient(0f, start, 0f, end, intArrayOf(Color.TRANSPARENT, 0x40000000,
                0xb0000000.toInt(), Color.BLACK), floatArrayOf(0f, .34f, .65f, 1f), Shader.TileMode.CLAMP)
            ComposeShader(image, mask, PorterDuff.Mode.DST_IN)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (blur.shader != null) canvas.drawRect(0f, 0f, width.toFloat(), imageHeight.toFloat(), blur)
        if (fill.shader != null) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
    }
}
