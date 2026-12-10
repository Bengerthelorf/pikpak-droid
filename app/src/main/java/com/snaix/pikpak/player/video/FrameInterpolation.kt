package com.snaix.pikpak.player.video

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameCache
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.snaix.pikpak.R
import java.util.concurrent.Executor
import kotlin.math.floor
import kotlin.math.roundToInt

internal data class InterpolatedCadence(val inputFps: Int, val outputFps: Int)

@OptIn(UnstableApi::class)
internal data class FrameInterpolation(val multiplier: Int, val outputLimitHz: Float) : GlEffect {
    @Volatile
    var cadence: InterpolatedCadence? = null
        internal set

    companion object {
        fun supports(width: Int, height: Int): Boolean =
            maxOf(width, height) in 1..1920 && minOf(width, height) in 1..1080
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
        outputLimitHz <= 0f || !supports(inputWidth, inputHeight)

    fun outputsFor(gapUs: Long): Int {
        if (gapUs !in 8_000L..100_000L) return 1
        return floor(outputLimitHz * gapUs / 1_000_000f + 0.03f).toInt().coerceIn(1, multiplier)
    }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr) return FrameCache(1).toGlShaderProgram(context, true)
        return try {
            InterpolationProgram(context, this)
        } catch (e: Exception) {
            throw VideoFrameProcessingException.from(e)
        }
    }
}

@OptIn(UnstableApi::class)
internal fun createProcessingTexture(provider: GlObjectsProvider, width: Int, height: Int): GlTextureInfo {
    val texId = GlUtil.createTexture(width, height, false)
    return try {
        provider.createBuffersForTexture(texId, width, height)
    } catch (e: GlUtil.GlException) {
        GlUtil.deleteTexture(texId)
        throw e
    }
}

/** Keeps one previous frame and inserts motion-compensated frames at media timestamps. */
@OptIn(UnstableApi::class)
private class InterpolationProgram(context: Context, private val effect: FrameInterpolation) : GlShaderProgram {
    private val motion = GlProgram(context, R.raw.anime4k_vertex, R.raw.frame_motion)
    private val render = GlProgram(context, R.raw.anime4k_vertex, R.raw.frame_interpolate)
    private val free = ArrayDeque<GlTextureInfo>()
    private val used = mutableSetOf<GlTextureInfo>()
    private val capacity = effect.multiplier + 2
    private var previous: GlTextureInfo? = null
    private var forward: GlTextureInfo? = null
    private var backward: GlTextureInfo? = null
    private var previousTimeUs: Long? = null
    private var input: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
    private var output: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
    private var onError: (VideoFrameProcessingException) -> Unit = {}
    private var acceptingInput = false
    private var processingInput = false

    init {
        for (program in listOf(motion, render)) {
            program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
        }
    }

    override fun setInputListener(inputListener: GlShaderProgram.InputListener) {
        input = inputListener
        acceptingInput = false
        requestInput()
    }

    override fun setOutputListener(outputListener: GlShaderProgram.OutputListener) {
        output = outputListener
    }

    override fun setErrorListener(executor: Executor, errorListener: GlShaderProgram.ErrorListener) {
        onError = { error -> executor.execute { errorListener.onError(error) } }
    }

    private fun requestInput() {
        if (!processingInput && !acceptingInput && capacity - used.size >= effect.multiplier) {
            acceptingInput = true
            input.onReadyToAcceptInputFrame()
        }
    }

    private fun configure(provider: GlObjectsProvider, width: Int, height: Int) {
        if (previous?.width == width && previous?.height == height && forward != null && backward != null) return
        releaseHistory()
        previous = createProcessingTexture(provider, width, height)
        forward = createProcessingTexture(provider, (width + 19) / 20, (height + 19) / 20)
        backward = createProcessingTexture(provider, (width + 19) / 20, (height + 19) / 20)
        motion.setFloatsUniform("uTexel", floatArrayOf(1f / width, 1f / height))
        motion.setFloatUniform("uSearchStep", (maxOf(width, height) / 320f).coerceIn(3f, 6f))
        render.setFloatsUniform("uTexel", floatArrayOf(1f / width, 1f / height))
    }

    override fun queueInputFrame(provider: GlObjectsProvider, texture: GlTextureInfo, presentationTimeUs: Long) {
        acceptingInput = false
        processingInput = true
        try {
            configure(provider, texture.width, texture.height)
            val old = checkNotNull(previous)
            val ahead = checkNotNull(forward)
            val behind = checkNotNull(backward)
            val oldTime = previousTimeUs
            val gap = if (oldTime == null) 0 else presentationTimeUs - oldTime
            val count = effect.outputsFor(gap)
            if (oldTime != null && gap in 8_000L..100_000L) {
                val fps = 1_000_000f / gap
                val measured = InterpolatedCadence(fps.roundToInt(), (fps * count).roundToInt())
                if (effect.cadence != measured) effect.cadence = measured
            } else effect.cadence = null
            if (oldTime != null && count > 1) {
                estimate(old, texture, ahead)
                estimate(texture, old, behind)
                for (step in 1 until count) {
                    val frame = nextOutput(provider, texture.width, texture.height)
                    draw(frame, old.texId, texture.texId, ahead.texId, behind.texId, step.toFloat() / count)
                    output.onOutputFrameAvailable(frame, oldTime + gap * step / count)
                }
            }
            val frame = nextOutput(provider, texture.width, texture.height)
            draw(frame, texture.texId, texture.texId, ahead.texId, behind.texId, -1f)
            draw(old, texture.texId, texture.texId, ahead.texId, behind.texId, -1f)
            previousTimeUs = presentationTimeUs
            output.onOutputFrameAvailable(frame, presentationTimeUs)
        } catch (e: Exception) {
            onError(VideoFrameProcessingException.from(e, presentationTimeUs))
            return
        } finally {
            input.onInputFrameProcessed(texture)
            processingInput = false
        }
        requestInput()
    }

    private fun estimate(from: GlTextureInfo, to: GlTextureInfo, map: GlTextureInfo) {
        GlUtil.focusFramebufferUsingCurrentContext(map.fboId, map.width, map.height)
        motion.use()
        motion.setSamplerTexIdUniform("uFrom", from.texId, 0)
        motion.setSamplerTexIdUniform("uTo", to.texId, 1)
        drawQuad(motion)
    }

    private fun nextOutput(provider: GlObjectsProvider, width: Int, height: Int): GlTextureInfo {
        while (free.isNotEmpty()) {
            val frame = free.removeFirst()
            if (frame.width == width && frame.height == height) {
                used.add(frame)
                return frame
            }
            frame.release()
        }
        check(used.size < capacity)
        return createProcessingTexture(provider, width, height).also { used.add(it) }
    }

    private fun draw(target: GlTextureInfo, a: Int, b: Int, f: Int, r: Int, phase: Float) {
        GlUtil.focusFramebufferUsingCurrentContext(target.fboId, target.width, target.height)
        render.use()
        render.setSamplerTexIdUniform("uA", a, 0)
        render.setSamplerTexIdUniform("uB", b, 1)
        render.setSamplerTexIdUniform("uForward", f, 2)
        render.setSamplerTexIdUniform("uBackward", r, 3)
        render.setFloatUniform("uPhase", phase)
        drawQuad(render)
    }

    private fun drawQuad(program: GlProgram) {
        program.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
    }

    override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
        if (used.remove(outputTexture)) {
            free.addLast(outputTexture)
            requestInput()
        }
    }

    override fun signalEndOfCurrentInputStream() {
        previousTimeUs = null
        output.onCurrentOutputStreamEnded()
    }

    override fun flush() {
        previousTimeUs = null
        acceptingInput = false
        effect.cadence = null
        free.addAll(used)
        used.clear()
        input.onFlush()
        requestInput()
    }

    private fun releaseHistory() {
        previousTimeUs = null
        previous?.release()
        forward?.release()
        backward?.release()
        previous = null
        forward = null
        backward = null
    }

    override fun release() {
        try {
            releaseHistory()
            (free + used).forEach { it.release() }
            free.clear()
            used.clear()
            motion.delete()
            render.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(e)
        }
    }
}
