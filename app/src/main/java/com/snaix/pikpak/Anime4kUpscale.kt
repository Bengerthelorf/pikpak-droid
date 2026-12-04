package com.snaix.pikpak

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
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
import androidx.media3.common.ColorInfo

internal enum class VideoPreset(val label: Int) {
    Native(R.string.video_none), PowerSave(R.string.video_power), Auto(R.string.video_auto), Efficient(R.string.video_efficient),
    Balanced(R.string.video_balanced), Cinema(R.string.video_cinema), Animation(R.string.video_animation)
}

/** Bounding box is expressed in coded orientation. Fixed targets preserve the input aspect ratio. */
@OptIn(UnstableApi::class)
internal data class Anime4kUpscale(val preset: VideoPreset, val maxWidth: Int, val maxHeight: Int,
    val sourceSize: Boolean = false, val compact: Boolean = false) : GlEffect {
    companion object {
        fun supports(format: Format?) = format != null && format.width > 0 && format.height > 0 &&
            format.drmInitData == null && !ColorInfo.isTransferHdr(format.colorInfo)
    }

    fun output(w: Int, h: Int): Size {
        if (sourceSize || maxWidth <= 0 || maxHeight <= 0) return Size(w, h)
        val scale = minOf(maxWidth.toDouble()/w, maxHeight.toDouble()/h)
        return Size(kotlin.math.max(1, Math.round(w * scale).toInt()), kotlin.math.max(1, Math.round(h * scale).toInt()))
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int) = preset == VideoPreset.Native ||
        (compact && output(inputWidth, inputHeight).width <= inputWidth) ||
        (preset == VideoPreset.PowerSave && output(inputWidth, inputHeight) == Size(inputWidth, inputHeight))

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr) return FrameCache(1).toGlShaderProgram(context, true)
        return try {
            DogProgram(context, this)
        } catch (e: Exception) {
            throw VideoFrameProcessingException.from(e)
        }
    }
}

@OptIn(UnstableApi::class)
private class DogProgram(private val context: Context, private val effect: Anime4kUpscale) : BaseGlShaderProgram(false, 1) {
    private val shader = GlProgram(context, R.raw.anime4k_vertex, R.raw.anime4k_dog)
    private val destination = IntArray(1)
    private var horizontal: Target? = null
    private var vertical: Target? = null
    private val convolutions = mutableListOf<GlProgram>()
    private var inputWidth = 0
    private var inputHeight = 0
    private var output = Size(1, 1)
    private var singlePass = 0

    init {
        shader.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size = try {
        releaseTargets()
        this.inputWidth = inputWidth
        this.inputHeight = inputHeight
        val texel = floatArrayOf(1f / inputWidth, 1f / inputHeight)
        shader.setFloatsUniform("uTexel", texel)
        output = effect.output(inputWidth, inputHeight)
        singlePass = when {
            effect.isNoOp(inputWidth, inputHeight) -> 0
            effect.preset == VideoPreset.PowerSave -> 0
            effect.preset == VideoPreset.Efficient -> if (output.width > inputWidth) 4 else 0
            else -> -1
        }
        if (singlePass == -1) {
            val cnn = effect.preset == VideoPreset.Animation && output.width > inputWidth
            horizontal = Target.create(inputWidth, inputHeight, cnn)
            vertical = Target.create(inputWidth, inputHeight, cnn)
            if (cnn) {
                for (resource in listOf(R.raw.anime4k_cnn_0, R.raw.anime4k_cnn_1, R.raw.anime4k_cnn_2, R.raw.anime4k_cnn_3)) {
                    val convolution = GlProgram(context, R.raw.anime4k_vertex, resource)
                    convolutions.add(convolution)
                    convolution.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
                    convolution.setFloatsUniform("uTexel", texel)
                }
            }
        }
        shader.setFloatUniform("uStrength", if (effect.preset == VideoPreset.Cinema) 0.35f else 0.8f)
        output
    } catch (e: Exception) {
        releaseTargets()
        throw VideoFrameProcessingException.from(e)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            shader.use()
            val x = horizontal
            val y = vertical
            if (x == null || y == null) {
                draw(singlePass, inputTexId)
                return
            }
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, destination, 0)
            val stage = if (convolutions.isEmpty()) {
                focus(x.fbo, inputWidth, inputHeight)
                draw(1, inputTexId)
                focus(y.fbo, inputWidth, inputHeight)
                draw(2, x.texture)
                3
            } else {
                var previous = inputTexId
                convolutions.forEachIndexed { index, program ->
                    val target = if (index % 2 == 0) x else y
                    focus(target.fbo, inputWidth, inputHeight)
                    program.use()
                    program.setSamplerTexIdUniform("uInput", previous, 0)
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                    previous = target.texture
                }
                shader.use()
                5
            }
            focus(destination[0], output.width, output.height)
            draw(stage, inputTexId, y.texture)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(e, presentationTimeUs)
        }
    }

    private fun focus(fbo: Int, width: Int, height: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun draw(stage: Int, input: Int, kernel: Int = input) {
        shader.setIntUniform("uStage", stage)
        shader.setSamplerTexIdUniform("uInput", input, 0)
        shader.setSamplerTexIdUniform("uKernel", kernel, 1)
        shader.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
    }

    private fun releaseTargets() {
        convolutions.forEach { it.delete() }
        convolutions.clear()
        horizontal?.release()
        horizontal = null
        vertical?.release()
        vertical = null
    }

    override fun release() {
        try {
            releaseTargets()
            shader.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException.from(e)
        } finally {
            super.release()
        }
    }

    private class Target(val texture: Int, val fbo: Int) {
        fun release() {
            GlUtil.deleteFbo(fbo)
            GlUtil.deleteTexture(texture)
        }
        companion object {
            fun create(w: Int, h: Int, floatingPoint: Boolean): Target {
                val texture = GlUtil.createTexture(w, h, floatingPoint)
                return try {
                    Target(texture, GlUtil.createFboForTexture(texture))
                } catch (e: GlUtil.GlException) {
                    GlUtil.deleteTexture(texture)
                    throw e
                }
            }
        }
    }
}
