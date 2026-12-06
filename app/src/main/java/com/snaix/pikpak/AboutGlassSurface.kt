package com.snaix.pikpak

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils

internal class AboutGlassSurface(context: Context) : Drawable() {
    private val surface = context.raisedSurfaceColor()
    private val accent = context.accentColor()
    private val density = context.resources.displayMetrics.density
    private val radius = context.dp(28).toFloat()
    private val isDark = ColorUtils.calculateLuminance(surface) < .30
    private val defaultPhoto by lazy { BitmapFactory.decodeResource(context.resources, R.drawable.about_glass_backdrop) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var fallbackTint: Shader? = null
    private var photo: Bitmap? = null
    private var backdrop: Shader? = null
    private var artworkHeight = 0f
    private val glass by lazy {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                GlassShader(surface, accent, density, isDark)
            } catch (error: RuntimeException) {
                Log.w("AboutGlass", "Using static backdrop", error)
                null
            }
        } else null
    }
    val supportsMotion: Boolean get() = glass != null
    private val cornerRadius get() = minOf(radius, bounds.width() * .5f, bounds.height() * .5f)

    var driftX = 0f
    var driftY = 0f
    var touchX = 0f
    var pressure = 0f

    fun setArtworkHeight(height: Float) {
        if (artworkHeight == height) return
        artworkHeight = height
        updateBackdrop()
    }

    fun setPhoto(image: Bitmap?) {
        photo = image
        updateBackdrop()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        updateBackdrop()
    }

    private fun updateBackdrop() {
        if (bounds.isEmpty) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val custom = photo
        val image = custom ?: defaultPhoto
        val sceneHeight = if (custom == null) maxOf(artworkHeight * 2.2f, height * .56f) else height
        val scale = maxOf(width / image.width, sceneHeight / image.height) * 1.12f
        val top = if (custom == null) -image.height * scale * .11f else (height - image.height * scale) * .5f
        backdrop = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            if (Build.VERSION.SDK_INT >= 33) setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate((width - image.width * scale) * .5f, top)
            })
        }
        fallbackTint = LinearGradient(
            0f, artworkHeight * .73f, 0f, artworkHeight + 28f * density,
            ColorUtils.setAlphaComponent(surface, if (isDark) 34 else 10),
            ColorUtils.setAlphaComponent(surface, if (isDark) 227 else 212),
            Shader.TileMode.CLAMP,
        )
        if (Build.VERSION.SDK_INT >= 33) glass?.configure(
            width, height, artworkHeight, cornerRadius, checkNotNull(backdrop), custom == null,
        )
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val live = if (canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= 33) glass else null
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        paint.shader = if (Build.VERSION.SDK_INT >= 33 && live != null) {
            live.frame(driftX, driftY, touchX, pressure)
        } else backdrop
        val corner = cornerRadius
        canvas.drawRoundRect(0f, 0f, width, height, corner, corner, paint)
        if (live == null) {
            paint.shader = fallbackTint
            canvas.drawRoundRect(0f, 0f, width, height, corner, corner, paint)
        }
        canvas.restoreToCount(save)
    }

    override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, cornerRadius)

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Required by Drawable")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    @RequiresApi(33)
    private class GlassShader(surface: Int, accent: Int, density: Float, dark: Boolean) {
        private val lens = RuntimeShader(FLUTES).apply {
            setColorUniform("surface", surface)
            setColorUniform("accent", accent)
            setFloatUniform("dp", density)
            setFloatUniform("pitch", 8.5f * density)
            setFloatUniform("contentTransmission", if (dark) .112f else .178f)
        }

        fun configure(
            width: Float, height: Float, artwork: Float, radius: Float,
            backdrop: Shader, isDefaultPhoto: Boolean,
        ) {
            lens.setFloatUniform("frame", width, height)
            lens.setFloatUniform("radius", radius)
            lens.setFloatUniform("artwork", artwork)
            lens.setFloatUniform("themeTint", if (isDefaultPhoto) .15f else 0f)
            lens.setInputShader("backdrop", backdrop)
        }

        fun frame(dx: Float, dy: Float, x: Float, pressure: Float): RuntimeShader {
            lens.setFloatUniform("drift", dx, dy)
            lens.setFloatUniform("touchX", x)
            lens.setFloatUniform("pressure", pressure)
            return lens
        }
    }

    private companion object {
        // Adapted from Paper Shaders' Fluted Glass "lines / prism" under Apache-2.0.
        // Android pixel coordinates, rounded perimeter, and one-dimensional touch compression are local changes.
        // https://github.com/paper-design/shaders/blob/main/packages/shaders/src/shaders/fluted-glass.ts
        const val FLUTES = """
            uniform shader backdrop;
            uniform float2 frame;
            uniform float2 drift;
            uniform float dp;
            uniform float pitch;
            uniform float radius;
            uniform float artwork;
            uniform float touchX;
            uniform float pressure;
            uniform float contentTransmission;
            uniform float themeTint;
            layout(color) uniform half4 surface;
            layout(color) uniform half4 accent;

            half3 scene(float2 point) {
                half3 image = backdrop.eval(point + drift).rgb;
                return mix(image, image * (half3(.68) + .32 * accent.rgb) + accent.rgb * .06, themeTint);
            }

            half4 main(float2 point) {
                float2 halfSize = .5 * frame;
                float2 relative = point - halfSize;
                float2 edges = abs(relative) - halfSize + radius;
                float2 corner = max(edges, float2(0.0));
                float distance = length(corner) + min(max(edges.x, edges.y), 0.0) - radius;
                float art = 1.0 - smoothstep(artwork * .84, artwork + 28.0 * dp, point.y);

                // A flute's x position is identical at every y, including during a drag.
                float span = 53.0 * dp;
                float offset = (point.x - touchX) / span;
                float falloff = inversesqrt(1.0 + offset * offset);
                float compression = 4.2 * pressure;
                float phase = point.x / pitch + compression * offset * falloff;
                float localPitch = pitch / (1.0 + (pitch / span) * compression * falloff * falloff * falloff);
                float lane = fract(phase);

                // Paper's prism warps the image across the channel and eases back at each seam.
                float wedge = lane * 1.5;
                float fade = smoothstep(0.0, .28, lane) * (1.0 - smoothstep(.72, 1.0, lane));
                float refractX = localPitch * 1.58 * (.5 - wedge * wedge * wedge * fade);
                float2 normal = sign(relative) * corner / max(.001, length(corner));
                float bevel = 1.0 - smoothstep(0.0, 6.0 * dp, -distance);
                float2 ray = point + float2(refractX, 0.0) - normal * (bevel * bevel * 5.0 * dp);
                half3 transmitted = scene(ray);
                float ridgeWidth = max(.045, 1.65 / localPitch);
                float glint = 1.0 - smoothstep(.0, ridgeWidth, min(lane, 1.0 - lane));
                float shade = pow(lane, 1.3) * .083;
                transmitted *= 1.0 - shade * (1.0 - glint);
                transmitted = mix(transmitted, half3(1.0), glint * .13);
                float transmission = mix(contentTransmission, .99, art);
                half3 color = mix(surface.rgb, transmitted, transmission);

                float light = clamp(dot(normal, float2(-.52, -.85)), -.85, .98);
                float highlight = 1.0 - smoothstep(.3 * dp, 1.9 * dp, abs(distance + 1.05 * dp));
                color = mix(color, half3(1.0), highlight * (.24 + .22 * light));
                color *= 1.0 - bevel * (1.0 - highlight) * (.10 - .09 * light);
                return half4(color, 1.0);
            }
        """
    }
}
