package com.snaix.pikpak

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AboutGlassSurface(context: Context) : Drawable() {
    private val resources = context.resources
    private val pageColor = context.raisedSurfaceColor()
    private val density = resources.displayMetrics.density
    private val radius = context.dp(28).toFloat()
    private val darkTheme = ColorUtils.calculateLuminance(pageColor) < .30
    private val palette = AboutButterflyBackdrop.Palette.from(context)
    private val bodyColor = ColorUtils.blendARGB(pageColor, if (darkTheme) palette.shadow else palette.paper, .48f)
    private val buttonColor = ColorUtils.blendARGB(palette.paper, palette.mid, .19f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sourceMatrix = Matrix()
    private val buttonBounds = RectF()
    private var fallbackBackdrop: BitmapShader? = null
    private var fallbackVeil: Shader? = null
    private var butterfly: AboutButterflyBackdrop? = null
    private var butterflyMotion: AboutButterflyBackdrop.Animated? = null
    private var artworkHeight = 0f
    private var opaque = false
    private val glass by lazy {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { GlassShader(density, bodyColor, buttonColor, darkTheme) }.onFailure {
                Log.w("AboutGlass", "Using the static glass surface", it)
            }.getOrNull()
        } else null
    }

    val supportsMotion: Boolean get() = butterflyMotion != null && glass != null
    val primaryInk = if (darkTheme) 0xfff3f3f7.toInt() else 0xff25252b.toInt()
    val secondaryInk = if (darkTheme) 0xffe3e8e5.toInt() else 0xff464950.toInt()
    val buttonInk = 0xff25252b.toInt()
    val buttonSecondaryInk = 0xff464950.toInt()
    private val cornerRadius get() = minOf(radius, bounds.width() * .5f, bounds.height() * .5f)
    var driftX = 0f
    var driftY = 0f
    var touchX = 0f
    var touchY = 0f
    var pressure = 0f

    suspend fun prepareButterfly() {
        if (butterfly != null) return
        val artwork = withContext(Dispatchers.Default) {
            AboutButterflyBackdrop(BitmapFactory.decodeResource(resources, R.drawable.about_butterfly_frames), palette)
                .also { it.poster }
        }
        butterfly = artwork
        if (Build.VERSION.SDK_INT >= 33) {
            butterflyMotion = runCatching { AboutButterflyBackdrop.Animated(artwork, density) }.onFailure {
                Log.w("AboutGlass", "Using butterfly poster", it)
            }.getOrNull()
        }
        updateBackdrop()
    }

    fun animateButterfly(timeMs: Long) {
        if (Build.VERSION.SDK_INT < 33) return
        val motion = butterflyMotion ?: return
        if (motion.setTime(timeMs)) glass?.setBackdrop(motion.shader, motion.glassBackdrop)
    }

    fun setArtworkHeight(height: Float) {
        if (artworkHeight == height) return
        artworkHeight = height
        updateBackdrop()
    }

    fun setButtonBounds(bounds: RectF) {
        if (buttonBounds == bounds) return
        buttonBounds.set(bounds)
        if (Build.VERSION.SDK_INT >= 33) glass?.setButtonBounds(buttonBounds)
        invalidateSelf()
    }

    fun setReduceTransparency(reduceTransparency: Boolean) {
        if (opaque == reduceTransparency) return
        opaque = reduceTransparency
        if (Build.VERSION.SDK_INT >= 33) glass?.setOpaque(opaque)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        updateBackdrop()
    }

    private fun updateBackdrop() {
        if (bounds.isEmpty) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val art = if (artworkHeight > 0f) artworkHeight else height * .50f
        fallbackBackdrop = butterfly?.poster?.let { image ->
            val scale = maxOf(width / image.width, art / image.height)
            sourceMatrix.setScale(scale, scale)
            sourceMatrix.postTranslate((width - image.width * scale) * .30f, (art - image.height * scale) * .50f)
            BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                if (Build.VERSION.SDK_INT >= 33) setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                setLocalMatrix(sourceMatrix)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val motion = butterflyMotion
            val artwork = if (motion != null) {
                motion.configure(width, art)
                motion.shader
            } else fallbackBackdrop ?: LinearGradient(0f, 0f, width, height, pageColor, pageColor, Shader.TileMode.CLAMP)
            glass?.configure(width, height, art, cornerRadius, artwork, motion?.glassBackdrop)
        }
        fallbackVeil = LinearGradient(0f, art - 12f * density, 0f, art + 16f * density,
            ColorUtils.setAlphaComponent(bodyColor, 0), bodyColor, Shader.TileMode.CLAMP)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val live = if (canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= 33) glass else null
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        paint.color = pageColor
        paint.shader = if (Build.VERSION.SDK_INT >= 33 && live != null) {
            live.frame(driftX, driftY, touchX, touchY, pressure)
        } else fallbackBackdrop
        val corner = cornerRadius
        canvas.drawRoundRect(0f, 0f, width, height, corner, corner, paint)
        if (live == null) {
            paint.shader = fallbackVeil
            canvas.drawRoundRect(0f, 0f, width, height, corner, corner, paint)
            if (!buttonBounds.isEmpty) {
                val buttonRadius = buttonBounds.height() * .5f
                paint.shader = null
                paint.color = buttonColor
                canvas.drawRoundRect(buttonBounds, buttonRadius, buttonRadius, paint)
            }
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
    private class GlassShader(density: Float, bodyColor: Int, buttonColor: Int, dark: Boolean) {
        private val lens = RuntimeShader(LIQUID_GLASS).apply {
            setFloatUniform("dp", density)
            setColorUniform("bodyColor", bodyColor)
            setColorUniform("buttonColor", buttonColor)
            setFloatUniform("dark", if (dark) 1f else 0f)
        }

        fun configure(width: Float, height: Float, artwork: Float, radius: Float, backdrop: Shader, rawScene: Shader?) {
            lens.setFloatUniform("frame", width, height)
            lens.setFloatUniform("radius", radius)
            lens.setFloatUniform("artwork", artwork)
            lens.setFloatUniform("foldScene", if (rawScene == null) 0f else 1f)
            setBackdrop(backdrop, rawScene ?: backdrop)
        }

        fun setButtonBounds(bounds: RectF) = lens.setFloatUniform("button", bounds.left, bounds.top, bounds.right, bounds.bottom)

        fun setOpaque(opaque: Boolean) {
            lens.setFloatUniform("opaque", if (opaque) 1f else 0f)
        }

        fun setBackdrop(backdrop: Shader, rawScene: Shader) {
            lens.setInputShader("backdrop", backdrop)
            lens.setInputShader("rawScene", rawScene)
        }

        fun frame(dx: Float, dy: Float, x: Float, y: Float, pressure: Float): RuntimeShader {
            lens.setFloatUniform("drift", dx, dy)
            lens.setFloatUniform("touch", x, y)
            lens.setFloatUniform("pressure", pressure)
            return lens
        }
    }

    private companion object {
        const val LIQUID_GLASS = """
            uniform shader backdrop;
            uniform shader rawScene;
            uniform float2 frame;
            uniform float2 drift;
            uniform float2 touch;
            uniform float4 button;
            uniform float dp;
            uniform float radius;
            uniform float artwork;
            uniform float foldScene;
            uniform float pressure;
            uniform float dark;
            uniform float opaque;
            layout(color) uniform half4 bodyColor;
            layout(color) uniform half4 buttonColor;

            float3 roundedEdge(float2 p, float2 halfSize, float r) {
                float2 q = abs(p) - halfSize + r;
                float2 corner = max(q, 0.0);
                float cornerLength = length(corner);
                float2 direction = cornerLength > .001 ? corner / cornerLength :
                    (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
                return float3(sign(p) * direction, cornerLength + min(max(q.x, q.y), 0.0) - r);
            }

            half3 scene(float2 point) {
                float y = max(point.y - artwork, 0.0);
                // The lower glass sees more of the source image as it bends in from the artwork.
                point.y -= foldScene * (y + artwork * .42 * (1.0 - exp(-y / (artwork * .56))));
                return rawScene.eval(point + drift).rgb;
            }

            float rimDepth(float depth, float width) {
                return pow(clamp(1.0 - depth / width, 0.0, 1.0), 2.6);
            }

            float touchLight(float2 point) {
                return max(pressure, 0.0) * exp(-length(point - touch) / (78.0 * dp));
            }

            half3 thinGlass(float2 point) {
                if (opaque > .5) return backdrop.eval(point + drift).rgb;
                float3 edge = roundedEdge(point - frame * .5, frame * .5, radius);
                float depth = max(-edge.z, 0.0);
                float rim = 12.0 * dp;
                float reach = rimDepth(depth, rim);
                float2 bend = -edge.xy * rim * reach * (.27 + .06 * touchLight(point));
                half3 sceneColor = backdrop.eval(point + drift + bend).rgb;
                float lightDir = dot(edge.xy, float2(-.56, -.83));
                float highlight = (1.0 - smoothstep(.16 * dp, 1.20 * dp, abs(depth - .68 * dp))) *
                    (.21 + .12 * lightDir);
                return mix(sceneColor, half3(1.0), .025 + highlight);
            }

            half3 glass(float2 point, float3 edge, float rim, half3 surface, float raised, float mode) {
                if (opaque > .5) return surface;
                float depth = max(-edge.z, 0.0);
                float reach = rimDepth(depth, rim);
                float hotspot = touchLight(point);
                float2 bend = -edge.xy * rim * reach * (1.1 + .17 * hotspot);
                float2 ray = point + bend;
                float2 tap = float2(2.0 * dp, 0.0);
                half3 center = scene(ray) * .44 + (scene(ray + tap) + scene(ray - tap) +
                    scene(ray + tap.yx) + scene(ray - tap.yx)) * .14;
                if (reach > .015) {
                    half3 split = half3(scene(ray + .09 * bend).r, center.g, scene(ray - .09 * bend).b);
                    center = mix(center, split, min(1.0, reach * 2.1));
                }
                half luma = dot(center, half3(.299, .587, .114));
                center = clamp(mix(half3(luma), center, mix(1.66, 1.60, mode)), 0.0, 1.0);
                center *= mix(1.01, .91, mode);
                float alpha = mix(.15, .16, mode);
                // Keep the live background visible below both surfaces, including under the button.
                center = mix(center, surface, alpha + .07 * raised);
                half luminance = dot(center, half3(.299, .587, .114));
                if (mode > .5) {
                    // Compress the highlights smoothly to retain the texture under the light text.
                    float ratio = luminance / (.405 + .016 * raised);
                    center *= pow(1.0 + ratio * ratio * ratio * ratio, -.25);
                } else {
                    half limit = .795 - .026 * raised;
                    center = mix(center, half3(1.0), clamp((limit - luminance) / max(.001, 1.0 - luminance), 0.0, 1.0));
                }
                float direction = dot(edge.xy, float2(-.56, -.83));
                float line = 1.0 - smoothstep(.14 * dp, 1.35 * dp, abs(depth - .75 * dp));
                float inner = exp(-depth / (5.6 * dp));
                float glint = (line * (.32 + .23 * direction) + inner * (.11 + .08 * direction)) * mix(1.0, .42, mode);
                center *= 1.0 - inner * (.05 + max(-direction, 0.0) * .13);
                return mix(center, half3(1.0), glint + .10 * hotspot * inner);
            }

            half4 main(float2 point) {
                float top = artwork - 18.0 * dp;
                float seam = artwork + 14.0 * dp;
                half3 color = point.y < seam ? thinGlass(point) : scene(point);
                if (point.y > top) {
                    // Both thicknesses refract at the card's perimeter. The seam has no rim of its own.
                    float2 halfSize = frame * .5;
                    float3 edge = roundedEdge(point - halfSize, halfSize, radius);
                    float rim = clamp((frame.y - top) / 3.5, 4.0 * dp, 44.0 * dp);
                    float blend = mix(smoothstep(top, seam, point.y), step(artwork, point.y), opaque);
                    color = mix(color, glass(point, edge, rim, bodyColor.rgb, 0.0, dark), blend);
                }
                float2 buttonHalf = (button.zw - button.xy) * .5;
                if (buttonHalf.y >= 16.0 * dp && point.x >= button.x - dp && point.x <= button.z + dp &&
                    point.y >= button.y - dp && point.y <= button.w + dp) {
                    float3 edge = roundedEdge(point - (button.xy + buttonHalf), buttonHalf, buttonHalf.y);
                    float edgeAlpha = 1.0 - smoothstep(-.55 * dp, .55 * dp, edge.z);
                    float rim = min(18.0 * dp, buttonHalf.y * (2.0 / 3.5));
                    half3 fill = glass(point, edge, rim, buttonColor.rgb, 1.0, 0.0);
                    float outline = 1.0 - smoothstep(-.8 * dp, .55 * dp, edge.z);
                    color *= 1.0 - .16 * outline;
                    color = mix(color, fill, edgeAlpha * .98);
                }
                return half4(color, 1.0);
            }
        """
    }
}
