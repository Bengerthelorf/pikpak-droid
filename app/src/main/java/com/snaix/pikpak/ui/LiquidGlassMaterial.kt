package com.snaix.pikpak.ui

import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.cos
import kotlin.math.sin

/** Refracts a backdrop in pane-local pixel coordinates. */
internal class LiquidGlassPane(density: Float) {
    private val lens by lazy {
        if (Build.VERSION.SDK_INT >= 33) runCatching { ThinLens(density) }.getOrNull() else null
    }

    fun shader(
        width: Float,
        height: Float,
        radius: Float,
        backdrop: Shader?,
        lightAngleDegrees: Float = 0f,
        tint: Int = Color.TRANSPARENT,
        highlightsEnabled: Boolean = true,
        highlightStrength: Float = 1f,
        edgeShadeStrength: Float = 0f,
    ): Shader? {
        if (Build.VERSION.SDK_INT < 33 || width <= 0f || height <= 0f) return null
        return runCatching {
            lens?.configure(width, height, radius.coerceIn(0f, minOf(width, height) * .5f), backdrop,
                lightAngleDegrees, tint, highlightsEnabled, highlightStrength, edgeShadeStrength)
        }.getOrNull()
    }

    @RequiresApi(33)
    private class ThinLens(density: Float) {
        private val clearBackdrop by lazy {
            LinearGradient(0f, 0f, 1f, 0f, Color.TRANSPARENT, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
        private val shader = RuntimeShader(THIN_PANE).apply {
            setFloatUniform("dp", density)
        }

        fun configure(
            width: Float, height: Float, radius: Float, backdrop: Shader?, lightAngleDegrees: Float,
            tint: Int, highlightsEnabled: Boolean, highlightStrength: Float, edgeShadeStrength: Float,
        ): Shader = shader.apply {
            setFloatUniform("frame", width, height)
            setFloatUniform("radius", radius)
            setGlassLightDirection(lightAngleDegrees)
            setGlassHighlights(highlightsEnabled, highlightStrength)
            setFloatUniform("edgeShadeStrength", if (edgeShadeStrength.isFinite()) edgeShadeStrength.coerceIn(0f, 1f) else 0f)
            setColorUniform("tint", tint or Color.BLACK)
            setFloatUniform("tintAlpha", Color.alpha(tint) / 255f)
            setInputShader("backdrop", backdrop ?: clearBackdrop)
        }
    }

    private companion object {
        const val THIN_PANE = """
            uniform shader backdrop;
            uniform float2 frame;
            uniform float2 lightDirection;
            uniform float dp;
            uniform float radius;
            uniform float tintAlpha;
            uniform float highlightStrength;
            uniform float edgeShadeStrength;
            layout(color) uniform half4 tint;

            $LIQUID_GLASS_OPTICS

            half4 main(float2 point) {
                float2 halfSize = frame * .5;
                float3 edge = roundedEdge(point - halfSize, halfSize, radius);
                float depth = max(-edge.z, 0.0);
                float2 bend = glassBend(edge.xy, depth, 12.0 * dp, .27);
                half4 refracted = backdrop.eval(point + bend);
                half alpha = tintAlpha + refracted.a * (1.0 - tintAlpha);
                half3 color = tint.rgb * tintAlpha + refracted.rgb * (1.0 - tintAlpha);
                color *= 1.0 - edgeShadeStrength * rimDepth(depth, 10.0 * dp);
                float reflection = thinGlassHighlight(edge.xy, depth) * .14;
                return half4(mix(color, half3(1.0), reflection), mix(alpha, 1.0, reflection));
            }
        """
    }
}

/** Rotation in Canvas coordinates, where 0° is above the pane and 90° is to its right. */
@RequiresApi(33)
internal fun RuntimeShader.setGlassLightDirection(angleDegrees: Float) {
    val angle = Math.toRadians(if (angleDegrees.isFinite()) angleDegrees.toDouble() % 360.0 else 0.0)
    setFloatUniform("lightDirection", sin(angle).toFloat(), -cos(angle).toFloat())
}

@RequiresApi(33)
internal fun RuntimeShader.setGlassHighlights(enabled: Boolean, strength: Float) {
    setFloatUniform("highlightStrength", if (enabled && strength.isFinite()) strength.coerceIn(0f, 1f) else 0f)
}

internal const val LIQUID_GLASS_OPTICS = """
    float3 roundedEdge(float2 p, float2 halfSize, float r) {
        float2 q = abs(p) - halfSize + r;
        float2 corner = max(q, 0.0);
        float cornerLength = length(corner);
        float2 direction = cornerLength > .001 ? corner / cornerLength :
            (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        return float3(sign(p) * direction, cornerLength + min(max(q.x, q.y), 0.0) - r);
    }

    float rimDepth(float depth, float width) {
        return pow(clamp(1.0 - depth / width, 0.0, 1.0), 2.6);
    }

    float2 glassBend(float2 normal, float depth, float width, float strength) {
        return -normal * width * rimDepth(depth, width) * strength;
    }

    float thinGlassHighlight(float2 normal, float depth) {
        float facingLight = max(dot(normal, lightDirection), 0.0);
        float line = 1.0 - smoothstep(.16 * dp, 1.20 * dp, abs(depth - .68 * dp));
        return highlightStrength * line * facingLight * facingLight;
    }
"""
