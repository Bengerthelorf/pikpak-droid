package com.snaix.pikpak.player.video

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.FrameCache
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.snaix.pikpak.R
import java.nio.ByteBuffer

internal enum class VideoPreset(val label: Int) {
    Native(R.string.video_none), PowerSave(R.string.video_power), Auto(R.string.video_auto),
    Balanced(R.string.video_balanced), Cinema(R.string.video_cinema), Animation(R.string.video_animation)
}

@OptIn(UnstableApi::class)
internal data class EnhancedFrame(
    val input: Size,
    val output: Size,
    val modelInput: Size = input,
    val modelOutput: Size = output,
)

/** The output bounds are expressed in coded orientation and preserve the input aspect ratio. */
@OptIn(UnstableApi::class)
internal data class Anime4kUpscale(val preset: VideoPreset, val maxWidth: Int, val maxHeight: Int,
    val sourceSize: Boolean = false) : GlEffect {
    companion object {
        fun supports(format: Format?) = format != null && format.width > 0 && format.height > 0 &&
            format.drmInitData == null && !ColorInfo.isTransferHdr(format.colorInfo)
    }

    @Volatile
    var lastRenderedFrame: EnhancedFrame? = null
        internal set

    val modelName get() = if (preset == VideoPreset.Animation) "Anime4K CNN" else "MuLUT"

    fun output(w: Int, h: Int): Size {
        if (sourceSize || maxWidth <= 0 || maxHeight <= 0) return Size(w, h)
        val scale = minOf(maxWidth.toDouble() / w, maxHeight.toDouble() / h)
        return Size(Math.round(w * scale).toInt().coerceAtLeast(1), Math.round(h * scale).toInt().coerceAtLeast(1))
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int) = preset == VideoPreset.Native

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr || preset == VideoPreset.Native) return FrameCache(1).toGlShaderProgram(context, useHdr)
        return try {
            if (preset == VideoPreset.Animation) AnimationProgram(context, this)
            else NaturalVideoProgram(context, this)
        } catch (e: Exception) {
            throw VideoFrameProcessingException.from(e)
        }
    }
}

@OptIn(UnstableApi::class)
private class UpscaleTarget(val texture: Int, val framebuffer: Int) {
    fun release() {
        GlUtil.deleteFbo(framebuffer)
        GlUtil.deleteTexture(texture)
    }

    companion object {
        fun create(width: Int, height: Int, floatingPoint: Boolean): UpscaleTarget {
            val texture = GlUtil.createTexture(width, height, floatingPoint)
            return try {
                UpscaleTarget(texture, GlUtil.createFboForTexture(texture))
            } catch (e: GlUtil.GlException) {
                GlUtil.deleteTexture(texture)
                throw e
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun bindQuad(program: GlProgram) {
    program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
}

@OptIn(UnstableApi::class)
private fun renderQuad(program: GlProgram) {
    program.bindAttributesAndUniforms()
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    GlUtil.checkGlError()
}

@OptIn(UnstableApi::class)
internal object VideoSharpen : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr) return FrameCache(1).toGlShaderProgram(context, true)
        return try {
            VideoSharpenProgram(context)
        } catch (error: Exception) {
            throw VideoFrameProcessingException.from(error)
        }
    }
}

@OptIn(UnstableApi::class)
private class VideoSharpenProgram(context: Context) : BaseGlShaderProgram(false, 1) {
    private val shader = GlProgram(context, R.raw.anime4k_vertex, R.raw.video_sharpen).also(::bindQuad)

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        shader.setFloatsUniform("uTexel", floatArrayOf(1f / inputWidth, 1f / inputHeight))
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            shader.use()
            shader.setSamplerTexIdUniform("uInput", inputTexId, 0)
            renderQuad(shader)
        } catch (error: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(error, presentationTimeUs)
        }
    }

    override fun release() {
        try {
            shader.delete()
        } finally {
            super.release()
        }
    }
}

@OptIn(UnstableApi::class)
private class NaturalVideoProgram(context: Context, private val effect: Anime4kUpscale) : BaseGlShaderProgram(false, 1) {
    private val shader = GlProgram(context, R.raw.anime4k_vertex, R.raw.mulut)
    private val framebuffer = IntArray(1)
    private var features: UpscaleTarget? = null
    private var details: UpscaleTarget? = null
    private var stage1 = 0
    private var stage2 = 0
    private lateinit var frame: EnhancedFrame
    private lateinit var modelInput: Size
    private lateinit var modelOutput: Size

    init {
        try {
            bindQuad(shader)
            shader.setIntUniform("uHighChroma", if (effect.preset == VideoPreset.Cinema) 1 else 0)
            stage1 = loadTable(context, 1, 289, 289)
            stage2 = loadTable(context, 2, 1156, 867)
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    private fun loadTable(context: Context, stage: Int, width: Int, height: Int): Int {
        val bytes = context.assets.open("models/mulut-stage-$stage.rgba").use { it.readBytes() }
        check(bytes.size == width * height * 4) { "MuLUT table has an unexpected size" }
        val data = ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); position(0) }
        val target = GlUtil.createTexture(width, height, false)
        try {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, data)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            GlUtil.deleteTexture(target)
            throw e
        }
        return target
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        features?.release()
        details?.release()
        features = null
        details = null
        frame = EnhancedFrame(Size(inputWidth, inputHeight), effect.output(inputWidth, inputHeight))
        val inputLimit = when (effect.preset) {
            VideoPreset.PowerSave -> 360
            VideoPreset.Balanced, VideoPreset.Auto -> 720
            else -> Int.MAX_VALUE
        }
        modelInput = frame.input.atMostShortEdge(inputLimit)
        modelOutput = frame.output.atMostShortEdge(if (inputLimit == Int.MAX_VALUE) Int.MAX_VALUE else 2 * inputLimit)
        frame = frame.copy(modelInput = modelInput, modelOutput = modelOutput)
        features = UpscaleTarget.create(modelInput.width, modelInput.height, false)
        if (modelInput != frame.input || modelOutput != frame.output) {
            details = UpscaleTarget.create(modelOutput.width, modelOutput.height, false)
        }
        shader.setFloatsUniform("uTexel", floatArrayOf(1f / modelInput.width, 1f / modelInput.height))
        shader.setIntUniform("uDetailOnly", if (details == null) 0 else 1)
        return frame.output
    }

    private fun Size.atMostShortEdge(limit: Int): Size {
        val short = minOf(width, height)
        if (short <= limit) return this
        val scale = limit.toDouble() / short
        return Size(Math.round(width * scale).toInt().coerceAtLeast(1), Math.round(height * scale).toInt().coerceAtLeast(1))
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val intermediate = checkNotNull(features)
        try {
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, framebuffer, 0)
            GlUtil.focusFramebufferUsingCurrentContext(intermediate.framebuffer, modelInput.width, modelInput.height)
            draw(1, inputTexId, inputTexId, stage1)
            val learnedDetail = details
            if (learnedDetail == null) {
                GlUtil.focusFramebufferUsingCurrentContext(framebuffer[0], frame.output.width, frame.output.height)
                draw(2, inputTexId, intermediate.texture, stage2)
            } else {
                GlUtil.focusFramebufferUsingCurrentContext(learnedDetail.framebuffer, modelOutput.width, modelOutput.height)
                draw(2, inputTexId, intermediate.texture, stage2)
                GlUtil.focusFramebufferUsingCurrentContext(framebuffer[0], frame.output.width, frame.output.height)
                draw(3, inputTexId, learnedDetail.texture, stage2)
            }
            effect.lastRenderedFrame = frame
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(e, presentationTimeUs)
        }
    }

    private fun draw(stage: Int, original: Int, intermediate: Int, lut: Int) {
        shader.use()
        shader.setIntUniform("uStage", stage)
        shader.setSamplerTexIdUniform("uOriginal", original, 0)
        shader.setSamplerTexIdUniform("uFeatures", intermediate, 1)
        shader.setSamplerTexIdUniform("uLut", lut, 2)
        renderQuad(shader)
    }

    override fun release() {
        try {
            features?.release()
            details?.release()
            if (stage1 != 0) GlUtil.deleteTexture(stage1)
            if (stage2 != 0) GlUtil.deleteTexture(stage2)
            shader.delete()
        } finally {
            super.release()
        }
    }
}

@OptIn(UnstableApi::class)
private class AnimationProgram(context: Context, private val effect: Anime4kUpscale) : BaseGlShaderProgram(false, 1) {
    private val destination = IntArray(1)
    private val conv = mutableListOf<GlProgram>()
    private val outputShader = GlProgram(context, R.raw.anime4k_vertex, R.raw.anime4k_output)
    private var first: UpscaleTarget? = null
    private var second: UpscaleTarget? = null
    private lateinit var frame: EnhancedFrame

    init {
        try {
            bindQuad(outputShader)
            for (resource in listOf(R.raw.anime4k_cnn_0, R.raw.anime4k_cnn_1, R.raw.anime4k_cnn_2, R.raw.anime4k_cnn_3)) {
                conv.add(GlProgram(context, R.raw.anime4k_vertex, resource).also(::bindQuad))
            }
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        first?.release()
        second?.release()
        first = null
        second = null
        first = UpscaleTarget.create(inputWidth, inputHeight, true)
        second = UpscaleTarget.create(inputWidth, inputHeight, true)
        val texel = floatArrayOf(1f / inputWidth, 1f / inputHeight)
        conv.forEach { it.setFloatsUniform("uTexel", texel) }
        outputShader.setFloatsUniform("uTexel", texel)
        frame = EnhancedFrame(Size(inputWidth, inputHeight), effect.output(inputWidth, inputHeight))
        return frame.output
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val a = checkNotNull(first)
        val b = checkNotNull(second)
        try {
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, destination, 0)
            var input = inputTexId
            for ((index, program) in conv.withIndex()) {
                val target = if (index % 2 == 0) a else b
                GlUtil.focusFramebufferUsingCurrentContext(target.framebuffer, frame.input.width, frame.input.height)
                program.use()
                program.setSamplerTexIdUniform("uInput", input, 0)
                renderQuad(program)
                input = target.texture
            }
            GlUtil.focusFramebufferUsingCurrentContext(destination[0], frame.output.width, frame.output.height)
            outputShader.use()
            outputShader.setSamplerTexIdUniform("uInput", inputTexId, 0)
            outputShader.setSamplerTexIdUniform("uKernel", input, 1)
            renderQuad(outputShader)
            effect.lastRenderedFrame = frame
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(e, presentationTimeUs)
        }
    }

    override fun release() {
        try {
            first?.release()
            second?.release()
            conv.forEach { it.delete() }
            outputShader.delete()
        } finally {
            super.release()
        }
    }
}
