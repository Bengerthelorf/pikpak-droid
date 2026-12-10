package com.snaix.pikpak.about

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.ui.accentColor
import kotlin.math.roundToInt

internal class AboutButterflyBackdrop(private val frames: Bitmap, private val palette: Palette) {
    val poster: Bitmap by lazy {
        val source = IntArray(FRAME_WIDTH * FRAME_HEIGHT)
        frames.getPixels(source, 0, FRAME_WIDTH, 0, 0, FRAME_WIDTH, FRAME_HEIGHT)
        val tones = IntArray(256) { palette.shade(it / 255f) }
        val pixels = IntArray(source.size) { index ->
            val y = (index / FRAME_WIDTH + .5f) / FRAME_HEIGHT
            val veil = if (y < .42f) .86f - .12f * y / .42f else .74f + .12f * (y - .42f) / .58f
            ColorUtils.blendARGB(tones[Color.red(source[index])], palette.paper, veil)
        }
        val bitmap = Bitmap.createBitmap(FRAME_WIDTH * 4, FRAME_HEIGHT * 4, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            textSize = 13f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
        }
        val background = Bitmap.createBitmap(pixels, FRAME_WIDTH, FRAME_HEIGHT, Bitmap.Config.ARGB_8888)
        canvas.drawBitmap(background, null, Rect(0, 0, bitmap.width, bitmap.height), paint)
        background.recycle()
        val baseline = -(paint.ascent() + paint.descent()) * .5f
        for (y in 10 until bitmap.height step 20) {
            for (x in 6 until bitmap.width step 12) {
                val light = Color.red(source[y / 4 * FRAME_WIDTH + x / 4])
                val luma = .19f + .68f * light / 255f
                val scaled = ((.14f * (1f - luma) + .86f * ((.78f - luma) / .51f).coerceIn(0f, 1f) - .22f) /
                    .70f).coerceIn(0f, 1f)
                val weight = scaled * scaled * (3f - 2f * scaled)
                val glyph = GLYPHS[(weight * GLYPHS.lastIndex).roundToInt()]
                if (glyph == ' ') continue
                val ink = ColorUtils.blendARGB(tones[light], palette.paper, .17f + .14f * weight)
                paint.color = ColorUtils.setAlphaComponent(ink, ((.18f + .76f * weight) * 255f).roundToInt())
                canvas.drawText(glyph.toString(), x.toFloat(), y + baseline, paint)
            }
        }
        bitmap
    }

    @RequiresApi(33)
    class Animated(backdrop: AboutButterflyBackdrop, density: Float) {
        private val frames = bitmapShader(backdrop.frames)
        private val glyphs = bitmapShader(glyphAtlas())
        val shader = createShader(backdrop.palette, density, unfiltered = false)
        val glassBackdrop = createShader(backdrop.palette, density, unfiltered = true)
        private var currentFrame = -1

        private fun createShader(palette: Palette, density: Float, unfiltered: Boolean) = RuntimeShader(BUTTERFLY).apply {
            setInputBuffer("frames", frames)
            setInputBuffer("glyphs", glyphs)
            setFloatUniform("cell", 8.5f * density, 13.3f * density)
            setFloatUniform("unfiltered", if (unfiltered) 1f else 0f)
            setColorUniform("shadow", palette.shadow)
            setColorUniform("low", palette.low)
            setColorUniform("mid", palette.mid)
            setColorUniform("high", palette.high)
            setColorUniform("paper", palette.paper)
        }

        fun configure(width: Float, height: Float) {
            val scale = maxOf(width / FRAME_WIDTH, height / FRAME_HEIGHT)
            for (layer in listOf(shader, glassBackdrop)) {
                layer.setFloatUniform("sourceScale", scale)
                layer.setFloatUniform("sourceOffset", (width - FRAME_WIDTH * scale) * .30f, (height - FRAME_HEIGHT * scale) * .50f)
                layer.setFloatUniform("artHeight", height)
            }
            setTime(0)
        }

        fun setTime(milliseconds: Long): Boolean {
            val frame = frameAt(milliseconds)
            if (currentFrame == frame) return false
            currentFrame = frame
            val left = (frame % COLUMNS * FRAME_WIDTH).toFloat()
            val top = (frame / COLUMNS * FRAME_HEIGHT).toFloat()
            shader.setFloatUniform("frameOffset", left, top)
            glassBackdrop.setFloatUniform("frameOffset", left, top)
            return true
        }

        private fun bitmapShader(bitmap: Bitmap) = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        }

        private fun glyphAtlas(): Bitmap {
            val characters = GLYPHS
            val atlas = Bitmap.createBitmap(characters.length * 16, 24, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(atlas)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 22f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.MONOSPACE
            }
            val baseline = 12f - (paint.ascent() + paint.descent()) * .5f
            characters.forEachIndexed { index, char -> canvas.drawText(char.toString(), index * 16f + 8f, baseline, paint) }
            return atlas
        }
    }

    data class Palette(val shadow: Int, val low: Int, val mid: Int, val high: Int, val paper: Int) {
        fun shade(light: Float): Int = when {
            light < .38f -> ColorUtils.blendARGB(shadow, low, light / .38f)
            light < .72f -> ColorUtils.blendARGB(low, mid, (light - .38f) / .34f)
            else -> ColorUtils.blendARGB(mid, high, (light - .72f) / .28f)
        }

        companion object {
            fun from(context: Context): Palette {
                val accent = context.accentColor()
                return Palette(
                    ColorUtils.blendARGB(Color.BLACK, accent, .38f),
                    ColorUtils.blendARGB(Color.BLACK, accent, .78f),
                    ColorUtils.blendARGB(accent, Color.WHITE, .42f),
                    ColorUtils.blendARGB(accent, Color.WHITE, .81f),
                    ColorUtils.blendARGB(accent, Color.WHITE, .97f),
                )
            }
        }
    }

    companion object {
        private const val GLYPHS = "  .,:;-=+xX08S#&@"
        private const val COLUMNS = 8
        private const val FRAME_WIDTH = 160
        private const val FRAME_HEIGHT = 90
        private const val LAST_FRAME = 78

        // Every other frame of the demo's 30 fps excerpt, with the same ping-pong playback.
        fun frameAt(milliseconds: Long): Int {
            val step = (milliseconds * 15 / 1000 % (LAST_FRAME * 2)).toInt()
            return minOf(step, LAST_FRAME * 2 - step)
        }

        // The frame determines the glyph density. The system tones only recolor the scene.
        private const val BUTTERFLY = """
            uniform shader frames;
            uniform shader glyphs;
            uniform float2 frameOffset;
            uniform float2 sourceOffset;
            uniform float sourceScale;
            uniform float artHeight;
            uniform float unfiltered;
            uniform float2 cell;
            layout(color) uniform half4 shadow;
            layout(color) uniform half4 low;
            layout(color) uniform half4 mid;
            layout(color) uniform half4 high;
            layout(color) uniform half4 paper;

            float light(float2 point) {
                float2 source = (point - sourceOffset) / sourceScale;
                return frames.eval(frameOffset + clamp(source, float2(.5), float2(159.5, 89.5))).r;
            }

            half3 shade(float l) {
                if (l < .38) return mix(shadow.rgb, low.rgb, l / .38);
                if (l < .72) return mix(low.rgb, mid.rgb, (l - .38) / .34);
                return mix(mid.rgb, high.rgb, (l - .72) / .28);
            }

            half4 main(float2 point) {
                half3 photo = shade(light(point));
                if (unfiltered > .5) return half4(photo, 1.0);
                float y = clamp(point.y / artHeight, 0.0, 1.0);
                float veil = y < .42 ? mix(.86, .74, y / .42) : mix(.74, .86, (y - .42) / .58);
                half3 base = mix(photo, paper.rgb, veil);
                float2 grid = point / cell;
                float brightness = light((floor(grid) + .5) * cell);
                float l = .19 + .68 * brightness;
                float value = mix(1.0 - l, clamp((.78 - l) / .51, 0.0, 1.0), .86);
                float weight = smoothstep(.22, .92, value);
                float glyph = floor(weight * 16.0 + .5);
                float2 letter = clamp(fract(grid) * float2(16.0, 24.0), float2(.5), float2(15.5, 23.5));
                half alpha = glyphs.eval(float2(glyph * 16.0 + letter.x, letter.y)).a * (.18 + .76 * weight);
                half3 ink = mix(shade(brightness), paper.rgb, .17 + .14 * weight);
                return half4(mix(base, clamp(ink, 0.0, 1.0), alpha), 1.0);
            }
        """
    }
}
