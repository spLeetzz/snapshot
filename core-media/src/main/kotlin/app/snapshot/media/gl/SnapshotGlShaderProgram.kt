package app.snapshot.media.gl

import android.content.Context
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import app.snapshot.model.EdlPlan
import app.snapshot.model.MutableKeyframeSample

/**
 * Zero-copy Media3 GL shader program that renders the EDL crop, strict-solo pillarbox blur,
 * fallback hold frame, and inverse-redact target in a single fullscreen fragment pass.
 *
 * All per-frame state (keyframe sample, shader uniforms, blur targets, quad VAO/VBO) is
 * pre-allocated; [drawFrame] performs zero heap allocations.
 */
@UnstableApi
class SnapshotGlShaderProgram @Suppress("UNUSED_PARAMETER") constructor(
    context: Context,
    useHdr: Boolean,
    private val edlProvider: () -> EdlPlan,
    private val useSourcePts: Boolean,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 2) {
    constructor(
        context: Context,
        useHdr: Boolean,
        edlPlan: EdlPlan,
        useSourcePts: Boolean,
    ) : this(context, useHdr, { edlPlan }, useSourcePts)

    private val sample = MutableKeyframeSample()
    private val uniforms = MutableShaderUniforms()
    private val blurPass = DualKawaseBlurPass()
    private val quad = FullscreenQuad()

    private var srcW = 0
    private var srcH = 0
    private var outW = 0
    private var outH = 0
    private var redactFeatherNormX = 0f
    private var redactFeatherNormY = 0f

    private var programId = 0
    private var uInputTexLoc = -1
    private var uBlurTexLoc = -1
    private var uInputTexSizeLoc = -1
    private var uModeLoc = -1
    private var uDstRectLoc = -1
    private var uSrcRectLoc = -1
    private var uRedactRectLoc = -1
    private var uFeatherNormLoc = -1
    private var uRedactFeatherNormLoc = -1
    private var uUseBlurBgLoc = -1
    private var uBlurBgGainLoc = -1

    init {
        if (edlProvider().keyframes.isEmpty()) {
            throw VideoFrameProcessingException("SnapshotGlShaderProgram requires a non-empty EdlPlan")
        }
        try {
            clearGlErrors()
            programId = GlProgramCompiler.compileFullscreenProgram(
                MAIN_FRAGMENT_SHADER,
                "SnapshotGlShader",
            )
            uInputTexLoc = GlProgramCompiler.requireUniform(programId, "uInputTex")
            uBlurTexLoc = GlProgramCompiler.requireUniform(programId, "uBlurTex")
            uInputTexSizeLoc = GlProgramCompiler.requireUniform(programId, "uInputTexSize")
            uModeLoc = GlProgramCompiler.requireUniform(programId, "uMode")
            uDstRectLoc = GlProgramCompiler.requireUniform(programId, "uDstRect")
            uSrcRectLoc = GlProgramCompiler.requireUniform(programId, "uSrcRect")
            uRedactRectLoc = GlProgramCompiler.requireUniform(programId, "uRedactRect")
            uFeatherNormLoc = GlProgramCompiler.requireUniform(programId, "uFeatherNorm")
            uRedactFeatherNormLoc = GlProgramCompiler.requireUniform(programId, "uRedactFeatherNorm")
            uUseBlurBgLoc = GlProgramCompiler.requireUniform(programId, "uUseBlurBg")
            uBlurBgGainLoc = GlProgramCompiler.requireUniform(programId, "uBlurBgGain")
            quad.create()
        } catch (e: GlUtil.GlException) {
            deleteProgramQuietly()
            quad.release()
            throw VideoFrameProcessingException("Failed to initialize SnapshotGlShaderProgram", e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        if (inputWidth <= 0 || inputHeight <= 0) {
            throw VideoFrameProcessingException("Invalid input dimensions: ${inputWidth}x$inputHeight")
        }
        val outSpec = edlProvider().outputSpec
        val width = outSpec.width
        val height = outSpec.height
        if (width <= 0 || height <= 0) {
            throw VideoFrameProcessingException("Invalid output dimensions: ${width}x$height")
        }
        try {
            blurPass.configure(width, height)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException("Failed to configure DualKawaseBlurPass", e)
        }
        srcW = inputWidth
        srcH = inputHeight
        outW = width
        outH = height
        redactFeatherNormX = ShaderUniformMath.FEATHER_WIDTH_PX / width.toFloat()
        redactFeatherNormY = ShaderUniformMath.FEATHER_WIDTH_PX / height.toFloat()
        return Size(width, height)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        if (srcW <= 0 || srcH <= 0 || outW <= 0 || outH <= 0) {
            throw VideoFrameProcessingException(
                "SnapshotGlShaderProgram.configure() must be called before drawFrame()",
                presentationTimeUs,
            )
        }

        val activeEdl = edlProvider()
        if (activeEdl.keyframes.isEmpty()) return
        if (useSourcePts) {
            activeEdl.evaluateSourceInto(presentationTimeUs, sample)
        } else {
            activeEdl.evaluateOutputInto(presentationTimeUs, sample)
        }
        val coordW = if (activeEdl.sourceWidth > 0) activeEdl.sourceWidth else srcW
        val coordH = if (activeEdl.sourceHeight > 0) activeEdl.sourceHeight else srcH
        ShaderUniformMath.computeInto(
            sample,
            coordW,
            coordH,
            outW,
            outH,
            activeEdl.fallbackBackground,
            uniforms,
        )

        val modeInt = uniforms.modeInt
        val needsBlur = uniforms.useBlurBg || modeInt == ShaderUniformMath.MODE_REDACT_TARGET
        if (needsBlur) {
            val dimFactor = if (modeInt == ShaderUniformMath.MODE_REDACT_TARGET) {
                1.0f
            } else {
                ShaderUniformMath.FAINT_BLUR_DIM
            }
            try {
                blurPass.execute(inputTexId, dimFactor)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException("DualKawaseBlurPass failed", e, presentationTimeUs)
            }
        }

        GLES20.glUseProgram(programId)
        quad.bind()

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
        GLES20.glUniform1i(uInputTexLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(
            GLES20.GL_TEXTURE_2D,
            if (needsBlur) blurPass.blurTexId else inputTexId,
        )
        GLES20.glUniform1i(uBlurTexLoc, 1)

        GLES20.glUniform2f(uInputTexSizeLoc, srcW.toFloat(), srcH.toFloat())
        GLES20.glUniform1i(uModeLoc, modeInt)
        GLES20.glUniform4f(uDstRectLoc, uniforms.dstX0, uniforms.dstY0, uniforms.dstX1, uniforms.dstY1)
        GLES20.glUniform4f(uSrcRectLoc, uniforms.srcU0, uniforms.srcV0, uniforms.srcU1, uniforms.srcV1)
        GLES20.glUniform4f(uRedactRectLoc, uniforms.rX0, uniforms.rY0, uniforms.rX1, uniforms.rY1)
        GLES20.glUniform1f(uFeatherNormLoc, uniforms.featherNorm)
        GLES20.glUniform2f(uRedactFeatherNormLoc, redactFeatherNormX, redactFeatherNormY)
        GLES20.glUniform1i(uUseBlurBgLoc, if (uniforms.useBlurBg) 1 else 0)
        GLES20.glUniform1f(
            uBlurBgGainLoc,
            if (modeInt == ShaderUniformMath.MODE_REDACT_TARGET) {
                ShaderUniformMath.FAINT_BLUR_DIM
            } else {
                1.0f
            },
        )

        quad.draw()
        quad.unbind()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUseProgram(0)
    }

    override fun release() {
        val hasGlContext = EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT
        var failure: VideoFrameProcessingException? = null
        if (hasGlContext) {
            try {
                super.release()
            } catch (e: VideoFrameProcessingException) {
                failure = e
            }
            try {
                blurPass.release()
            } catch (e: GlUtil.GlException) {
                if (failure == null) {
                    failure = VideoFrameProcessingException("Failed to release DualKawaseBlurPass", e)
                }
            }
            deleteProgramQuietly()
            quad.release()
            failure?.let { throw it }
        } else {
            blurPass.resetHandlesWithoutGl()
            programId = 0
            deleteProgramQuietly()
        }
    }

    private fun deleteProgramQuietly() {
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        uInputTexLoc = -1
        uBlurTexLoc = -1
        uInputTexSizeLoc = -1
        uModeLoc = -1
        uDstRectLoc = -1
        uSrcRectLoc = -1
        uRedactRectLoc = -1
        uFeatherNormLoc = -1
        uRedactFeatherNormLoc = -1
        uUseBlurBgLoc = -1
        uBlurBgGainLoc = -1
        srcW = 0
        srcH = 0
        outW = 0
        outH = 0
        redactFeatherNormX = 0f
        redactFeatherNormY = 0f
    }

    private fun clearGlErrors() {
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            // Drain stale errors from earlier GL work before checking our own setup.
        }
    }

    companion object {
        private val MAIN_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            precision highp int;

            uniform sampler2D uInputTex;
            uniform sampler2D uBlurTex;
            uniform vec2 uInputTexSize;
            uniform int uMode;
            uniform vec4 uDstRect;
            uniform vec4 uSrcRect;
            uniform vec4 uRedactRect;
            uniform float uFeatherNorm;
            uniform vec2 uRedactFeatherNorm;
            uniform int uUseBlurBg;
            uniform float uBlurBgGain;

            in vec2 vTexCoord;
            out vec4 outColor;

            // Catmull-Rom bicubic sampling collapsed with hardware bilinear filtering.
            // The 1D Catmull-Rom kernel has 4 weights per axis; the two middle positive
            // weights merge into one bilinear tap, leaving 9 taps instead of 16.
            vec4 sampleCatmullRom(sampler2D tex, vec2 uv, vec2 texSize) {
                vec2 invTexSize = 1.0 / texSize;
                vec2 samplePos = uv * texSize;
                vec2 tc = floor(samplePos - 0.5) + 0.5;
                vec2 f = samplePos - tc;
                vec2 f2 = f * f;
                vec2 f3 = f2 * f;

                vec2 w0 = -0.5 * f3 + f2 - 0.5 * f;
                vec2 w1 = 1.5 * f3 - 2.5 * f2 + 1.0;
                vec2 w2 = -1.5 * f3 + 2.0 * f2 + 0.5 * f;
                vec2 w3 = 0.5 * f3 - 0.5 * f2;

                vec2 w12 = w1 + w2;
                vec2 offset12 = w2 / w12;

                vec2 tc0 = (tc - 1.0) * invTexSize;
                vec2 tc3 = (tc + 2.0) * invTexSize;
                vec2 tc12 = (tc + offset12) * invTexSize;

                vec4 sum = vec4(0.0);
                sum += texture(tex, vec2(tc12.x, tc0.y)) * (w12.x * w0.y);
                sum += texture(tex, vec2(tc0.x, tc12.y)) * (w0.x * w12.y);
                sum += texture(tex, vec2(tc12.x, tc12.y)) * (w12.x * w12.y);
                sum += texture(tex, vec2(tc3.x, tc12.y)) * (w3.x * w12.y);
                sum += texture(tex, vec2(tc12.x, tc3.y)) * (w12.x * w3.y);
                sum += texture(tex, vec2(tc0.x, tc0.y)) * (w0.x * w0.y);
                sum += texture(tex, vec2(tc3.x, tc0.y)) * (w3.x * w0.y);
                sum += texture(tex, vec2(tc0.x, tc3.y)) * (w0.x * w3.y);
                sum += texture(tex, vec2(tc3.x, tc3.y)) * (w3.x * w3.y);
                return sum;
            }

            vec4 resolveBackground(vec2 uv) {
                if (uUseBlurBg == 0) {
                    return vec4(0.0, 0.0, 0.0, 1.0);
                }
                vec4 blurred = texture(uBlurTex, uv);
                return vec4(blurred.rgb * uBlurBgGain, 1.0);
            }

            void main() {
                vec2 uv = vTexCoord;
                vec4 background = resolveBackground(uv);

                if (uMode == 2) {
                    outColor = background;
                    return;
                }

                vec2 dstMin = uDstRect.xy;
                vec2 dstSize = max(uDstRect.zw - uDstRect.xy, vec2(1e-6));
                vec2 local = (uv - dstMin) / dstSize;

                float horizontalCoverage;
                if (uFeatherNorm > 0.0) {
                    float featherLocal = clamp(uFeatherNorm / dstSize.x, 0.0, 0.49);
                    horizontalCoverage = (local.x >= 0.0 && local.x <= 1.0)
                        ? smoothstep(0.0, featherLocal, local.x) *
                            (1.0 - smoothstep(1.0 - featherLocal, 1.0, local.x))
                        : 0.0;
                } else {
                    horizontalCoverage = (local.x >= 0.0 && local.x <= 1.0) ? 1.0 : 0.0;
                }
                float verticalCoverage = (local.y >= 0.0 && local.y <= 1.0) ? 1.0 : 0.0;
                float coverage = horizontalCoverage * verticalCoverage;

                vec4 result = background;
                if (coverage > 0.0) {
                    vec2 clampedLocal = clamp(local, 0.0, 1.0);
                    vec2 srcUV = mix(uSrcRect.xy, uSrcRect.zw, clampedLocal);
                    vec4 foreground = sampleCatmullRom(uInputTex, srcUV, uInputTexSize);

                    if (uMode == 3 && uRedactRect.z > uRedactRect.x && uRedactRect.w > uRedactRect.y) {
                        vec2 redactFeather = max(uRedactFeatherNorm, vec2(1e-5));
                        float maskX =
                            smoothstep(uRedactRect.x - redactFeather.x, uRedactRect.x + redactFeather.x, uv.x) *
                            (1.0 - smoothstep(uRedactRect.z - redactFeather.x, uRedactRect.z + redactFeather.x, uv.x));
                        float maskY =
                            smoothstep(uRedactRect.y - redactFeather.y, uRedactRect.y + redactFeather.y, uv.y) *
                            (1.0 - smoothstep(uRedactRect.w - redactFeather.y, uRedactRect.w + redactFeather.y, uv.y));
                        float redactMask = maskX * maskY;
                        vec4 blurred = texture(uBlurTex, srcUV);
                        foreground = mix(foreground, vec4(blurred.rgb, foreground.a), redactMask);
                    }

                    result = mix(background, foreground, coverage);
                }
                outColor = result;
            }
        """.trimIndent()
    }
}

@UnstableApi
internal object GlProgramCompiler {
    private val FULLSCREEN_VERTEX_SHADER = """
        #version 300 es
        layout(location = 0) in vec2 aPosition;
        out vec2 vTexCoord;
        void main() {
            vTexCoord = aPosition * 0.5 + 0.5;
            gl_Position = vec4(aPosition, 0.0, 1.0);
        }
    """.trimIndent()

    fun compileFullscreenProgram(fragmentSource: String, label: String): Int =
        compileProgram(FULLSCREEN_VERTEX_SHADER, fragmentSource, label)

    fun compileProgram(vertexSource: String, fragmentSource: String, label: String): Int {
        clearGlErrors()
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource, "$label vertex")
        val fragmentShader = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource, "$label fragment")
        } catch (e: GlUtil.GlException) {
            GLES20.glDeleteShader(vertexShader)
            throw e
        }

        val program = GLES20.glCreateProgram()
        if (program == 0) {
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw GlUtil.GlException("$label: glCreateProgram returned 0")
        }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw GlUtil.GlException("$label: program link failed:\n$log")
        }
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) {
            GLES20.glDeleteProgram(program)
            throw GlUtil.GlException("$label: GL error 0x${Integer.toHexString(error)} after link")
        }
        return program
    }

    private fun compileShader(type: Int, source: String, label: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) {
            throw GlUtil.GlException("$label: glCreateShader returned 0")
        }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compileStatus = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw GlUtil.GlException("$label: shader compile failed:\n$log\nSource:\n$source")
        }
        return shader
    }

    fun requireUniform(programId: Int, name: String): Int {
        val location = GLES20.glGetUniformLocation(programId, name)
        if (location < 0) {
            throw GlUtil.GlException("Uniform '$name' is missing or inactive in GL program $programId")
        }
        return location
    }

    private fun clearGlErrors() {
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            // Drain stale errors before compiling.
        }
    }
}

@UnstableApi
internal class FullscreenQuad {
    private var vaoId = 0
    private var vboId = 0

    fun create() {
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            // Drain stale errors before creating quad state.
        }
        val vao = IntArray(1)
        GLES30.glGenVertexArrays(1, vao, 0)
        vaoId = vao[0]
        val vbo = IntArray(1)
        GLES20.glGenBuffers(1, vbo, 0)
        vboId = vbo[0]
        if (vaoId == 0 || vboId == 0) {
            throw GlUtil.GlException("Failed to allocate fullscreen quad (vao=$vaoId, vbo=$vboId)")
        }
        GLES30.glBindVertexArray(vaoId)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboId)
        val vertices = GlUtil.createBuffer(FULLSCREEN_QUAD_VERTICES)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            FULLSCREEN_QUAD_VERTICES.size * Float.SIZE_BYTES,
            vertices,
            GLES20.GL_STATIC_DRAW,
        )
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) {
            throw GlUtil.GlException("FullscreenQuad setup failed: glError 0x${Integer.toHexString(error)}")
        }
    }

    fun bind() {
        GLES30.glBindVertexArray(vaoId)
    }

    fun unbind() {
        GLES30.glBindVertexArray(0)
    }

    fun draw() {
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        if (vaoId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            vaoId = 0
        }
        if (vboId != 0) {
            GLES20.glDeleteBuffers(1, intArrayOf(vboId), 0)
            vboId = 0
        }
    }

    companion object {
        private val FULLSCREEN_QUAD_VERTICES = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    }
}
