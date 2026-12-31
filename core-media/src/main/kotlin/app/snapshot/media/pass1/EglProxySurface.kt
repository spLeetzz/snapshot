package app.snapshot.media.pass1

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import app.snapshot.model.BoxPx
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offscreen EGL + SurfaceTexture bridge for Pass 1.
 *
 * Hardware decoders render directly into [inputSurface] (VPU -> GPU, zero CPU pixel copies).
 * The external OES texture is sampled with the exact 4x4 matrix from
 * [SurfaceTexture.getTransformMatrix], which strips decoder stride/slice-height padding
 * (e.g. 1088 -> 1080) and applies the container rotation transform. Frames are rendered
 * into a compact 480x480 letterboxed proxy FBO (top-down RGBA readback) and an optional
 * 128x256 Re-ID crop FBO. Full-resolution frames never cross into CPU memory.
 */
class EglProxySurface(
    private val uprightWidth: Int,
    private val uprightHeight: Int,
    rotationDegrees: Int = 0,
    val proxySize: Int = PROXY_SIZE,
) : AutoCloseable {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurfaceInternal: Surface? = null
    private var frameCallbackThread: HandlerThread? = null

    private var program = 0
    private var externalTextureId = 0
    private var proxyTextureId = 0
    private var proxyFbo = 0
    private var reidTextureId = 0
    private var reidFbo = 0

    private var aPositionHandle = -1
    private var aTexCoordHandle = -1
    private var uTexMatrixHandle = -1
    private var uTexHandle = -1

    private var useEs3Shaders = false
    private var closed = false

    private val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val frameLock = ReentrantLock()
    private val frameCondition = frameLock.newCondition()
    private var frameAvailable = false

    private val proxyBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(proxySize * proxySize * 4).order(ByteOrder.nativeOrder())
    private val reidBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(REID_CROP_WIDTH * REID_CROP_HEIGHT * 4).order(ByteOrder.nativeOrder())
    private val quadPositions: FloatBuffer = createFloatBuffer(QUAD_POSITIONS)
    private val fullTexCoords: FloatBuffer = createFloatBuffer(FULL_TEX_COORDS)
    private val cropTexCoords: FloatBuffer =
        ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private val rawWidth: Int = if (isQuarterTurn(rotationDegrees)) uprightHeight else uprightWidth
    private val rawHeight: Int = if (isQuarterTurn(rotationDegrees)) uprightWidth else uprightHeight

    private val proxyViewportX: Int
    private val proxyViewportY: Int
    private val proxyViewportW: Int
    private val proxyViewportH: Int

    /** Exact float letterbox scale matching YoloDetector.LetterboxTransform.compute. */
    val letterboxScale: Float = min(
        proxySize.toFloat() / uprightWidth.toFloat(),
        proxySize.toFloat() / uprightHeight.toFloat(),
    )

    /** Exact float horizontal letterbox pad in proxy pixels. */
    val letterboxPadX: Float = (proxySize - uprightWidth * letterboxScale) / 2f

    /** Exact float vertical letterbox pad in proxy pixels. */
    val letterboxPadY: Float = (proxySize - uprightHeight * letterboxScale) / 2f

    val inputSurface: Surface
        get() = inputSurfaceInternal ?: throw IllegalStateException("EglProxySurface is closed")

    init {
        require(uprightWidth > 0) { "uprightWidth must be > 0, got $uprightWidth" }
        require(uprightHeight > 0) { "uprightHeight must be > 0, got $uprightHeight" }
        require(proxySize > 0) { "proxySize must be > 0, got $proxySize" }
        proxyViewportW = max(1, (uprightWidth * letterboxScale).roundToInt())
        proxyViewportH = max(1, (uprightHeight * letterboxScale).roundToInt())
        proxyViewportX = letterboxPadX.roundToInt()
        proxyViewportY = letterboxPadY.roundToInt()
        try {
            initEgl()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    /**
     * Waits for the next decoded frame rendered into [inputSurface], binds it to the
     * external OES texture and captures the exact SurfaceTexture transform matrix.
     */
    fun awaitFrame(timeoutMs: Long = FRAME_TIMEOUT_MS): Boolean {
        checkOpen()
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        frameLock.withLock {
            while (!frameAvailable) {
                if (remainingNanos <= 0L) return false
                remainingNanos = frameCondition.awaitNanos(remainingNanos)
            }
            frameAvailable = false
        }
        withEglCurrent {
            val texture = surfaceTexture ?: throw IllegalStateException("EglProxySurface is closed")
            texture.updateTexImage()
            texture.getTransformMatrix(stMatrix)
        }
        return true
    }

    /**
     * Renders the current external frame letterboxed into the 480x480 proxy FBO and returns
     * the reusable top-down RGBA8888 readback buffer (position 0). Valid until the next readback.
     */
    fun renderProxy(): ByteBuffer {
        checkOpen()
        withEglCurrent {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, proxyFbo)
            GLES20.glViewport(0, 0, proxySize, proxySize)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport(proxyViewportX, proxyViewportY, proxyViewportW, proxyViewportH)
            drawQuad(fullTexCoords)
            proxyBuffer.clear()
            GLES20.glReadPixels(
                0,
                0,
                proxySize,
                proxySize,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                proxyBuffer,
            )
            proxyBuffer.position(0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
        return proxyBuffer
    }

    /**
     * Renders [box] (upright source pixel coordinates) into the 128x256 Re-ID crop FBO and
     * returns the reusable top-down RGBA8888 readback buffer (position 0), or null when the
     * clamped box is degenerate. Valid until the next readback.
     */
    fun renderReidCrop(box: BoxPx): ByteBuffer? {
        checkOpen()
        val maxW = uprightWidth.toFloat()
        val maxH = uprightHeight.toFloat()
        val x1 = box.x1.coerceIn(0f, maxW)
        val y1 = box.y1.coerceIn(0f, maxH)
        val x2 = box.x2.coerceIn(x1, maxW)
        val y2 = box.y2.coerceIn(y1, maxH)
        if (x2 - x1 <= MIN_CROP_PX || y2 - y1 <= MIN_CROP_PX) return null

        val u0 = x1 / maxW
        val u1 = x2 / maxW
        val vTop = 1f - y1 / maxH
        val vBottom = 1f - y2 / maxH
        cropTexCoords.clear()
        cropTexCoords.put(u0).put(vBottom)
        cropTexCoords.put(u1).put(vBottom)
        cropTexCoords.put(u0).put(vTop)
        cropTexCoords.put(u1).put(vTop)
        cropTexCoords.position(0)

        withEglCurrent {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, reidFbo)
            GLES20.glViewport(0, 0, REID_CROP_WIDTH, REID_CROP_HEIGHT)
            drawQuad(cropTexCoords)
            reidBuffer.clear()
            GLES20.glReadPixels(
                0,
                0,
                REID_CROP_WIDTH,
                REID_CROP_HEIGHT,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                reidBuffer,
            )
            reidBuffer.position(0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
        return reidBuffer
    }

    override fun close() {
        if (closed) return
        closed = true

        val texture = surfaceTexture
        surfaceTexture = null
        val surface = inputSurfaceInternal
        inputSurfaceInternal = null
        val callbackThread = frameCallbackThread
        frameCallbackThread = null
        try {
            texture?.setOnFrameAvailableListener(null)
        } catch (_: Exception) {
        }
        try {
            callbackThread?.quitSafely()
        } catch (_: Exception) {
        }
        try {
            surface?.release()
        } catch (_: Exception) {
        }
        try {
            texture?.release()
        } catch (_: Exception) {
        }

        if (display != EGL14.EGL_NO_DISPLAY) {
            val prevDisplay = EGL14.eglGetCurrentDisplay()
            val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            val prevContext = EGL14.eglGetCurrentContext()
            val preservePrev = prevContext != EGL14.EGL_NO_CONTEXT &&
                prevContext != context &&
                prevDisplay != EGL14.EGL_NO_DISPLAY
            try {
                if (context != EGL14.EGL_NO_CONTEXT && pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    if (EGL14.eglMakeCurrent(display, pbufferSurface, pbufferSurface, context)) {
                        deleteGlObjects()
                        if (preservePrev) {
                            EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevContext)
                        } else {
                            EGL14.eglMakeCurrent(
                                display,
                                EGL14.EGL_NO_SURFACE,
                                EGL14.EGL_NO_SURFACE,
                                EGL14.EGL_NO_CONTEXT,
                            )
                        }
                    }
                }
            } catch (_: Exception) {
            }
            try {
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, pbufferSurface)
                }
            } catch (_: Exception) {
            }
            pbufferSurface = EGL14.EGL_NO_SURFACE
            try {
                if (context != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, context)
                }
            } catch (_: Exception) {
            }
            context = EGL14.EGL_NO_CONTEXT
            try {
                EGL14.eglTerminate(display)
            } catch (_: Exception) {
            }
            display = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun initEgl() {
        val prevDisplay = EGL14.eglGetCurrentDisplay()
        val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevContext = EGL14.eglGetCurrentContext()
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            throw IllegalStateException("eglGetDisplay failed")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            display = EGL14.EGL_NO_DISPLAY
            throw IllegalStateException(
                "eglInitialize failed: 0x${Integer.toHexString(EGL14.eglGetError())}",
            )
        }
        if (!createContextFor(3, EGL_OPENGL_ES3_BIT) && !createContextFor(2, EGL14.EGL_OPENGL_ES2_BIT)) {
            close()
            throw IllegalStateException(
                "Failed to create EGL context: 0x${Integer.toHexString(EGL14.eglGetError())}",
            )
        }
        try {
            setupGl()
            setupSurfaceTexture()
            setupFramebuffers()
        } finally {
            restoreEglContext(prevDisplay, prevDraw, prevRead, prevContext)
        }
    }

    private fun createContextFor(clientVersion: Int, renderableType: Int): Boolean {
        val config = chooseConfig(renderableType) ?: return false
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION,
            clientVersion,
            EGL14.EGL_NONE,
        )
        val createdContext = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            contextAttribs,
            0,
        )
        if (createdContext == null || createdContext == EGL14.EGL_NO_CONTEXT) {
            return false
        }
        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH,
            1,
            EGL14.EGL_HEIGHT,
            1,
            EGL14.EGL_NONE,
        )
        val createdSurface = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0)
        if (createdSurface == null || createdSurface == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, createdContext)
            return false
        }
        if (!EGL14.eglMakeCurrent(display, createdSurface, createdSurface, createdContext)) {
            EGL14.eglDestroySurface(display, createdSurface)
            EGL14.eglDestroyContext(display, createdContext)
            return false
        }
        context = createdContext
        pbufferSurface = createdSurface
        useEs3Shaders = clientVersion >= 3
        return true
    }

    private fun chooseConfig(renderableType: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE,
            renderableType,
            EGL14.EGL_SURFACE_TYPE,
            EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE,
            8,
            EGL14.EGL_GREEN_SIZE,
            8,
            EGL14.EGL_BLUE_SIZE,
            8,
            EGL14.EGL_ALPHA_SIZE,
            8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val chosen = EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)
        return if (chosen && numConfigs[0] > 0) configs[0] else null
    }

    private fun setupGl() {
        val vertexSource = if (useEs3Shaders) ES3_VERTEX_SHADER else ES2_VERTEX_SHADER
        val fragmentSource = if (useEs3Shaders) ES3_FRAGMENT_SHADER else ES2_FRAGMENT_SHADER
        program = createProgram(vertexSource.trimIndent(), fragmentSource.trimIndent())
        aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixHandle = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexHandle = GLES20.glGetUniformLocation(program, "uTex")
        check(
            aPositionHandle >= 0 &&
                aTexCoordHandle >= 0 &&
                uTexMatrixHandle >= 0 &&
                uTexHandle >= 0,
        ) { "Failed to resolve shader attribute/uniform locations" }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        externalTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
    }

    private fun setupSurfaceTexture() {
        val thread = HandlerThread("SnapshotProxyGl")
        thread.start()
        frameCallbackThread = thread
        val texture = SurfaceTexture(externalTextureId)
        texture.setDefaultBufferSize(rawWidth, rawHeight)
        texture.setOnFrameAvailableListener({ onFrameAvailable() }, Handler(thread.looper))
        surfaceTexture = texture
        inputSurfaceInternal = Surface(texture)
    }

    private fun setupFramebuffers() {
        proxyTextureId = createColorTexture(proxySize, proxySize)
        proxyFbo = createFramebuffer(proxyTextureId)
        reidTextureId = createColorTexture(REID_CROP_WIDTH, REID_CROP_HEIGHT)
        reidFbo = createFramebuffer(reidTextureId)
    }

    private fun createColorTexture(width: Int, height: Int): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val textureId = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            width,
            height,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return textureId
    }

    private fun createFramebuffer(colorTextureId: Int): Int {
        val framebuffers = IntArray(1)
        GLES20.glGenFramebuffers(1, framebuffers, 0)
        val framebufferId = framebuffers[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebufferId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            colorTextureId,
            0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw IllegalStateException("Incomplete FBO status: 0x${Integer.toHexString(status)}")
        }
        return framebufferId
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val createdProgram = GLES20.glCreateProgram()
        if (createdProgram == 0) {
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw IllegalStateException("glCreateProgram failed")
        }
        GLES20.glAttachShader(createdProgram, vertexShader)
        GLES20.glAttachShader(createdProgram, fragmentShader)
        GLES20.glLinkProgram(createdProgram)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(createdProgram, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(createdProgram)
            GLES20.glDeleteProgram(createdProgram)
            throw IllegalStateException("Shader link failed: $log")
        }
        return createdProgram
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) {
            throw IllegalStateException("glCreateShader failed for type $type")
        }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return shader
    }

    private fun drawQuad(texCoords: FloatBuffer) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTextureId)
        GLES20.glUniform1i(uTexHandle, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, stMatrix, 0)

        quadPositions.position(0)
        texCoords.position(0)
        GLES20.glEnableVertexAttribArray(aPositionHandle)
        GLES20.glVertexAttribPointer(aPositionHandle, 2, GLES20.GL_FLOAT, false, 0, quadPositions)
        GLES20.glEnableVertexAttribArray(aTexCoordHandle)
        GLES20.glVertexAttribPointer(aTexCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionHandle)
        GLES20.glDisableVertexAttribArray(aTexCoordHandle)
    }

    private fun deleteGlObjects() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (proxyFbo != 0 || reidFbo != 0) {
            GLES20.glDeleteFramebuffers(2, intArrayOf(proxyFbo, reidFbo), 0)
            proxyFbo = 0
            reidFbo = 0
        }
        if (proxyTextureId != 0 || reidTextureId != 0 || externalTextureId != 0) {
            GLES20.glDeleteTextures(
                3,
                intArrayOf(proxyTextureId, reidTextureId, externalTextureId),
                0,
            )
            proxyTextureId = 0
            reidTextureId = 0
            externalTextureId = 0
        }
    }

    private inline fun <T> withEglCurrent(block: () -> T): T {
        val prevDisplay = EGL14.eglGetCurrentDisplay()
        val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevContext = EGL14.eglGetCurrentContext()
        val needSwitch = prevContext != context ||
            prevDisplay != display ||
            prevDraw != pbufferSurface ||
            prevRead != pbufferSurface
        if (needSwitch) {
            check(EGL14.eglMakeCurrent(display, pbufferSurface, pbufferSurface, context)) {
                "eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
            }
        }
        return try {
            block()
        } finally {
            if (needSwitch) {
                restoreEglContext(prevDisplay, prevDraw, prevRead, prevContext)
            }
        }
    }

    private fun restoreEglContext(
        prevDisplay: EGLDisplay,
        prevDraw: EGLSurface,
        prevRead: EGLSurface,
        prevContext: EGLContext,
    ) {
        if (prevContext != EGL14.EGL_NO_CONTEXT && prevDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevContext)
        } else if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
        }
    }

    private fun checkOpen() {
        if (closed) throw IllegalStateException("EglProxySurface is closed")
    }

    private fun onFrameAvailable() {
        frameLock.withLock {
            frameAvailable = true
            frameCondition.signalAll()
        }
    }

    companion object {
        const val PROXY_SIZE = 320
        const val REID_CROP_WIDTH = 128
        const val REID_CROP_HEIGHT = 256

        private const val EGL_OPENGL_ES3_BIT = 0x0040
        private const val FRAME_TIMEOUT_MS = 5_000L
        private const val MIN_CROP_PX = 0.5f

        private val QUAD_POSITIONS = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val FULL_TEX_COORDS = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        private val ES2_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                // Flip NDC Y so uv v=1 (top of upright frame) lands on GL row y=0.
                // glReadPixels starts at y=0, so readback rows come out top-down.
                gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private val ES2_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform samplerExternalOES uTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                vec2 st = (uTexMatrix * vec4(vTexCoord, 0.0, 1.0)).xy;
                gl_FragColor = texture2D(uTex, st);
            }
        """

        private val ES3_VERTEX_SHADER = """
            #version 300 es
            in vec2 aPosition;
            in vec2 aTexCoord;
            out vec2 vTexCoord;
            void main() {
                // Flip NDC Y so uv v=1 (top of upright frame) lands on GL row y=0.
                // glReadPixels starts at y=0, so readback rows come out top-down.
                gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private val ES3_FRAGMENT_SHADER = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            uniform samplerExternalOES uTex;
            uniform mat4 uTexMatrix;
            in vec2 vTexCoord;
            out vec4 fragColor;
            void main() {
                vec2 st = (uTexMatrix * vec4(vTexCoord, 0.0, 1.0)).xy;
                fragColor = texture(uTex, st);
            }
        """

        private fun createFloatBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }

        private fun isQuarterTurn(rotationDegrees: Int): Boolean {
            val normalized = ((rotationDegrees % 360) + 360) % 360
            return normalized == 90 || normalized == 270
        }
    }
}
