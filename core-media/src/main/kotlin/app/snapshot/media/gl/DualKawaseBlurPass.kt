package app.snapshot.media.gl

import android.opengl.EGL14
import android.opengl.GLES20
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import kotlin.math.max

/**
 * Reusable two-pass Dual-Kawase blur (downsample + upsample) at 1/8 output resolution.
 *
 * Both RGBA8 blur targets are allocated once in [configure] and reused for every frame.
 * The final blurred texture is exposed through [blurTexId] and has [dimFactor] baked into RGB.
 */
@UnstableApi
internal class DualKawaseBlurPass {
    private var outputWidth = 0
    private var outputHeight = 0
    private var blurWidth = 0
    private var blurHeight = 0

    private var downTexId = 0
    private var downFboId = 0
    private var upTexId = 0
    private var upFboId = 0
    private var downProgramId = 0
    private var upProgramId = 0

    private var downInputTexLoc = -1
    private var downDestTexelSizeLoc = -1
    private var upBlurTexLoc = -1
    private var upTexelSizeLoc = -1
    private var upDimFactorLoc = -1

    private var configured = false
    private val quad = FullscreenQuad()
    private val savedFboBinding = IntArray(1)
    private val savedViewport = IntArray(4)

    val blurTexId: Int get() = upTexId

    fun configure(outW: Int, outH: Int) {
        require(outW > 0 && outH > 0) { "Output dimensions must be positive: ${outW}x$outH" }
        if (configured && outW == outputWidth && outH == outputHeight) {
            return
        }
        if (configured) {
            release()
        }

        outputWidth = outW
        outputHeight = outH
        blurWidth = max(MIN_BLUR_SIZE, outW / DOWNSCALE_FACTOR)
        blurHeight = max(MIN_BLUR_SIZE, outH / DOWNSCALE_FACTOR)

        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, savedFboBinding, 0)
        try {
            clearGlErrors()
            quad.create()
            createBlurTargets()
            compilePrograms()
            configured = true
        } catch (e: GlUtil.GlException) {
            try {
                release()
            } catch (cleanup: GlUtil.GlException) {
                // Preserve the original configuration failure.
            }
            throw e
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFboBinding[0])
        }
    }

    fun execute(inputTexId: Int, dimFactor: Float) {
        check(configured) { "DualKawaseBlurPass.configure() must be called before execute()" }

        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, savedFboBinding, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, savedViewport, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, downFboId)
        GLES20.glViewport(0, 0, blurWidth, blurHeight)
        GLES20.glUseProgram(downProgramId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
        GLES20.glUniform1i(downInputTexLoc, 0)
        GLES20.glUniform2f(
            downDestTexelSizeLoc,
            1.0f / blurWidth.toFloat(),
            1.0f / blurHeight.toFloat(),
        )
        quad.bind()
        quad.draw()

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, upFboId)
        GLES20.glViewport(0, 0, blurWidth, blurHeight)
        GLES20.glUseProgram(upProgramId)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, downTexId)
        GLES20.glUniform1i(upBlurTexLoc, 0)
        GLES20.glUniform2f(upTexelSizeLoc, 1.0f / blurWidth.toFloat(), 1.0f / blurHeight.toFloat())
        GLES20.glUniform1f(upDimFactorLoc, dimFactor)
        quad.draw()

        quad.unbind()
        GLES20.glUseProgram(0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFboBinding[0])
        GLES20.glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    fun release() {
        if (EGL14.eglGetCurrentContext() == EGL14.EGL_NO_CONTEXT) {
            resetHandlesWithoutGl()
            return
        }
        var failure: GlUtil.GlException? = null
        fun deleteGl(block: () -> Unit) {
            try {
                block()
            } catch (e: GlUtil.GlException) {
                if (failure == null) {
                    failure = e
                }
            }
        }

        if (downFboId != 0) {
            val id = downFboId
            downFboId = 0
            deleteGl { GlUtil.deleteFbo(id) }
        }
        if (upFboId != 0) {
            val id = upFboId
            upFboId = 0
            deleteGl { GlUtil.deleteFbo(id) }
        }
        if (downTexId != 0) {
            val id = downTexId
            downTexId = 0
            deleteGl { GlUtil.deleteTexture(id) }
        }
        if (upTexId != 0) {
            val id = upTexId
            upTexId = 0
            deleteGl { GlUtil.deleteTexture(id) }
        }
        if (downProgramId != 0) {
            GLES20.glDeleteProgram(downProgramId)
            downProgramId = 0
        }
        if (upProgramId != 0) {
            GLES20.glDeleteProgram(upProgramId)
            upProgramId = 0
        }
        quad.release()

        downInputTexLoc = -1
        downDestTexelSizeLoc = -1
        upBlurTexLoc = -1
        upTexelSizeLoc = -1
        upDimFactorLoc = -1
        outputWidth = 0
        outputHeight = 0
        blurWidth = 0
        blurHeight = 0
        configured = false

        failure?.let { throw it }
    }

    fun resetHandlesWithoutGl() {
        downFboId = 0
        upFboId = 0
        downTexId = 0
        upTexId = 0
        downProgramId = 0
        upProgramId = 0
        downInputTexLoc = -1
        downDestTexelSizeLoc = -1
        upBlurTexLoc = -1
        upTexelSizeLoc = -1
        upDimFactorLoc = -1
        outputWidth = 0
        outputHeight = 0
        blurWidth = 0
        blurHeight = 0
        configured = false
    }

    private fun createBlurTargets() {
        downTexId = GlUtil.createTexture(blurWidth, blurHeight, false)
        downFboId = GlUtil.createFboForTexture(downTexId)
        upTexId = GlUtil.createTexture(blurWidth, blurHeight, false)
        upFboId = GlUtil.createFboForTexture(upTexId)
        checkFramebufferComplete(downFboId, "DualKawase downsample")
        checkFramebufferComplete(upFboId, "DualKawase upsample")
    }

    private fun checkFramebufferComplete(fboId: Int, label: String) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw GlUtil.GlException("$label framebuffer incomplete: 0x${Integer.toHexString(status)}")
        }
    }

    private fun compilePrograms() {
        downProgramId = GlProgramCompiler.compileFullscreenProgram(
            BLUR_DOWNSAMPLE_FRAGMENT_SHADER,
            "DualKawaseDownsample",
        )
        upProgramId = GlProgramCompiler.compileFullscreenProgram(
            BLUR_UPSAMPLE_FRAGMENT_SHADER,
            "DualKawaseUpsample",
        )
        downInputTexLoc = GlProgramCompiler.requireUniform(downProgramId, "uInputTex")
        downDestTexelSizeLoc = GlProgramCompiler.requireUniform(downProgramId, "uDestTexelSize")
        upBlurTexLoc = GlProgramCompiler.requireUniform(upProgramId, "uBlurTex")
        upTexelSizeLoc = GlProgramCompiler.requireUniform(upProgramId, "uBlurTexelSize")
        upDimFactorLoc = GlProgramCompiler.requireUniform(upProgramId, "uDimFactor")
    }

    private fun clearGlErrors() {
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            // Drain stale errors from earlier GL work before checking our own setup.
        }
    }

    companion object {
        private const val DOWNSCALE_FACTOR = 8
        private const val MIN_BLUR_SIZE = 8

        private val BLUR_DOWNSAMPLE_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            uniform sampler2D uInputTex;
            uniform vec2 uDestTexelSize;
            in vec2 vTexCoord;
            out vec4 outColor;
            void main() {
                vec2 halfPixel = uDestTexelSize * 0.5;
                vec4 sum = texture(uInputTex, vTexCoord) * 4.0;
                sum += texture(uInputTex, vTexCoord + vec2(-halfPixel.x, -halfPixel.y));
                sum += texture(uInputTex, vTexCoord + vec2( halfPixel.x, -halfPixel.y));
                sum += texture(uInputTex, vTexCoord + vec2(-halfPixel.x,  halfPixel.y));
                sum += texture(uInputTex, vTexCoord + vec2( halfPixel.x,  halfPixel.y));
                outColor = sum / 8.0;
            }
        """.trimIndent()

        private val BLUR_UPSAMPLE_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            uniform sampler2D uBlurTex;
            uniform vec2 uBlurTexelSize;
            uniform float uDimFactor;
            in vec2 vTexCoord;
            out vec4 outColor;
            void main() {
                vec2 halfPixel = uBlurTexelSize * 0.5;
                vec4 sum = texture(uBlurTex, vTexCoord + vec2(-halfPixel.x * 2.0, 0.0));
                sum += texture(uBlurTex, vTexCoord + vec2(-halfPixel.x, halfPixel.y)) * 2.0;
                sum += texture(uBlurTex, vTexCoord + vec2(0.0, halfPixel.y * 2.0));
                sum += texture(uBlurTex, vTexCoord + vec2(halfPixel.x, halfPixel.y)) * 2.0;
                sum += texture(uBlurTex, vTexCoord + vec2(halfPixel.x * 2.0, 0.0));
                sum += texture(uBlurTex, vTexCoord + vec2(halfPixel.x, -halfPixel.y)) * 2.0;
                sum += texture(uBlurTex, vTexCoord + vec2(0.0, -halfPixel.y * 2.0));
                sum += texture(uBlurTex, vTexCoord + vec2(-halfPixel.x, -halfPixel.y)) * 2.0;
                vec4 blurred = sum / 12.0;
                outColor = vec4(blurred.rgb * uDimFactor, 1.0);
            }
        """.trimIndent()
    }
}
