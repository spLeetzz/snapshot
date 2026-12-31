package app.snapshot.ml

import app.snapshot.model.BoxPx
import app.snapshot.model.EmbeddingTriplet
import app.snapshot.model.Float16
import app.snapshot.model.PtsUs
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.floor
import kotlin.math.roundToInt

/** The three body-region crops sampled for an OSNet embedding triplet. */
data class TripletCropRects(
    val upper: BoxPx,
    val head: BoxPx,
    val full: BoxPx,
)

/**
 * On-device OSNet re-identification embedder using LiteRT.
 *
 * Expects a `[1, 256, 128, 3]` RGB input (FLOAT32 ImageNet-normalized, or quantized
 * INT8/UINT8) and produces an L2-normalized FP16 triplet (upper body, head, full instance)
 * using [Float16.encodeNormalized]. All crop, input, output, and scratch buffers are
 * pre-allocated so [embedTripletRgbBuffers] and [embedTripletFromRgbaCrop] only allocate the
 * returned FP16 embedding arrays.
 */
class OsNetEmbedder(
    modelStore: ModelStore,
    assetName: String = ModelStore.ASSET_OSNET_EMBEDDER,
    preferGpu: Boolean = true,
) : AutoCloseable {

    private val handle: ModelStore.ModelHandle = requireNotNull(
        modelStore.openInterpreter(assetName, preferGpu),
    ) {
        "Unable to open OSNet model asset '$assetName'. " +
            "Place the .tflite file in app/src/main/assets/."
    }
    private val interpreter: Interpreter = handle.interpreter

    /** Output embedding dimensionality (typically 512 for OSNet). */
    val embeddingDim: Int

    private val inputBuffer: ByteBuffer
    private val inputFloatBuffer: FloatBuffer?
    private val inputQuantMin: Int
    private val inputQuantMax: Int
    private val rMul: Float
    private val rAdd: Float
    private val gMul: Float
    private val gAdd: Float
    private val bMul: Float
    private val bAdd: Float

    private val outputBuffer: ByteBuffer
    private val outputFloatBuffer: FloatBuffer?
    private val outputFloats: FloatArray
    private val outputIsInt8: Boolean
    private val outputQuantScale: Float
    private val outputQuantZeroPoint: Int

    private val interleavedRgbScratch: FloatArray
    private val rgbaCropScratch: ByteArray = ByteArray(RGBA_CROP_BYTES)
    private val rgbCropScratch: ByteArray = ByteArray(RGB_CROP_BYTES)
    private val inputFloatScratch: FloatArray?
    private val inputByteScratch: ByteArray?
    private val rFloatLut: FloatArray?
    private val gFloatLut: FloatArray?
    private val bFloatLut: FloatArray?
    private val rQuantLut: ByteArray?
    private val gQuantLut: ByteArray?
    private val bQuantLut: ByteArray?
    private var closed = false

    init {
        require(interpreter.inputTensorCount == 1 && interpreter.outputTensorCount == 1) {
            "OSNet model must have exactly 1 input and 1 output tensor"
        }

        val inputTensor = interpreter.getInputTensor(0)
        val outputTensor = interpreter.getOutputTensor(0)

        val inShape = inputTensor.shape()
        require(
            inShape.size == 4 && inShape[0] == 1 &&
                inShape[1] == INPUT_HEIGHT && inShape[2] == INPUT_WIDTH && inShape[3] == 3,
        ) {
            "OSNet input tensor must be [1, $INPUT_HEIGHT, $INPUT_WIDTH, 3], " +
                "got ${inShape.contentToString()}"
        }

        val inDtype = inputTensor.dataType()
        val inElementBytes = when (inDtype) {
            DataType.FLOAT32 -> 4
            DataType.INT8, DataType.UINT8 -> 1
            else -> throw IllegalArgumentException("Unsupported OSNet input dtype: $inDtype")
        }
        val inBuf = ByteBuffer.allocateDirect(INPUT_WIDTH * INPUT_HEIGHT * 3 * inElementBytes)
            .order(ByteOrder.nativeOrder())
        inputBuffer = inBuf
        if (inDtype == DataType.FLOAT32) {
            inputFloatBuffer = inBuf.asFloatBuffer()
            inputQuantMin = 0
            inputQuantMax = 0
            rMul = 1f / (255f * STD_R)
            rAdd = -MEAN_R / STD_R
            gMul = 1f / (255f * STD_G)
            gAdd = -MEAN_G / STD_G
            bMul = 1f / (255f * STD_B)
            bAdd = -MEAN_B / STD_B
            inputFloatScratch = FloatArray(RGB_CROP_BYTES)
            inputByteScratch = null
            rFloatLut = FloatArray(256) { it * rMul + rAdd }
            gFloatLut = FloatArray(256) { it * gMul + gAdd }
            bFloatLut = FloatArray(256) { it * bMul + bAdd }
            rQuantLut = null
            gQuantLut = null
            bQuantLut = null
        } else {
            inputFloatBuffer = null
            val qp = inputTensor.quantizationParams()
            val scale = qp.scale
            require(scale > 0f) { "OSNet quantized input tensor has invalid scale $scale" }
            val zp = qp.zeroPoint.toFloat()
            if (inDtype == DataType.INT8) {
                inputQuantMin = -128
                inputQuantMax = 127
            } else {
                inputQuantMin = 0
                inputQuantMax = 255
            }
            rMul = (1f / (255f * STD_R)) / scale
            rAdd = (-MEAN_R / STD_R) / scale + zp
            gMul = (1f / (255f * STD_G)) / scale
            gAdd = (-MEAN_G / STD_G) / scale + zp
            bMul = (1f / (255f * STD_B)) / scale
            bAdd = (-MEAN_B / STD_B) / scale + zp
            inputFloatScratch = null
            inputByteScratch = ByteArray(RGB_CROP_BYTES)
            rFloatLut = null
            gFloatLut = null
            bFloatLut = null
            rQuantLut = ByteArray(256) { (it * rMul + rAdd).roundToInt().coerceIn(inputQuantMin, inputQuantMax).toByte() }
            gQuantLut = ByteArray(256) { (it * gMul + gAdd).roundToInt().coerceIn(inputQuantMin, inputQuantMax).toByte() }
            bQuantLut = ByteArray(256) { (it * bMul + bAdd).roundToInt().coerceIn(inputQuantMin, inputQuantMax).toByte() }
        }

        val outDtype = outputTensor.dataType()
        val outElementBytes = when (outDtype) {
            DataType.FLOAT32 -> 4
            DataType.INT8, DataType.UINT8 -> 1
            else -> throw IllegalArgumentException("Unsupported OSNet output dtype: $outDtype")
        }
        val outElements = outputTensor.numElements()
        require(outElements > 0) { "OSNet output tensor has no elements" }
        embeddingDim = outElements
        val outBuf = ByteBuffer.allocateDirect(outElements * outElementBytes)
            .order(ByteOrder.nativeOrder())
        outputBuffer = outBuf
        outputFloats = FloatArray(outElements)
        if (outDtype == DataType.FLOAT32) {
            outputFloatBuffer = outBuf.asFloatBuffer()
            outputIsInt8 = false
            outputQuantScale = 1f
            outputQuantZeroPoint = 0
        } else {
            outputFloatBuffer = null
            outputIsInt8 = outDtype == DataType.INT8
            val qp = outputTensor.quantizationParams()
            val scale = qp.scale
            require(scale > 0f) { "OSNet quantized output tensor has invalid scale $scale" }
            outputQuantScale = scale
            outputQuantZeroPoint = qp.zeroPoint
        }

        interleavedRgbScratch = FloatArray(RGB_CROP_BYTES)
    }

    /**
     * Embeds three pre-resized `128x256` RGB888 crops (3 bytes per pixel at offset 0, no alpha).
     * The returned triplet is L2-normalized per crop and stored in FP16.
     */
    fun embedTripletRgbBuffers(
        upperRgb: ByteBuffer,
        headRgb: ByteBuffer,
        fullRgb: ByteBuffer,
    ): EmbeddingTriplet {
        check(!closed) { "OsNetEmbedder is closed" }
        requireRgbBuffer(upperRgb, "upperRgb")
        requireRgbBuffer(headRgb, "headRgb")
        requireRgbBuffer(fullRgb, "fullRgb")
        val upper = embedOneFromRgb(upperRgb)
        val head = embedOneFromRgb(headRgb)
        val full = embedOneFromRgb(fullRgb)
        return EmbeddingTriplet(embeddingDim, upper, head, full)
    }

    /**
     * Fast path for Pass 1 GPU-cropped re-ID buffers: embeds three `128x256` RGBA8888 crops
     * (4 bytes per pixel at offset 0, alpha ignored) directly into the pre-allocated model input
     * buffer without allocating or copying intermediate RGB buffers.
     */
    /**
     * Embeds one `128x256` RGBA8888 GPU-cropped buffer (4 bytes/pixel at offset 0) into an
     * L2-normalized FP16 vector. Safe with single reusable FBO readback buffers (e.g.
     * `EglProxySurface.renderReidCrop`) when upper/head/full crops are rendered sequentially.
     */
    fun embedSingleFromRgba128x256(rgba: ByteBuffer): ShortArray {
        check(!closed) { "OsNetEmbedder is closed" }
        requireRgba128x256Buffer(rgba, "rgba")
        return embedOneFromRgba128x256(rgba)
    }

    fun embedTripletFromRgba128x256(
        upperRgba: ByteBuffer,
        headRgba: ByteBuffer,
        fullRgba: ByteBuffer,
    ): EmbeddingTriplet {
        check(!closed) { "OsNetEmbedder is closed" }
        requireRgba128x256Buffer(upperRgba, "upperRgba")
        requireRgba128x256Buffer(headRgba, "headRgba")
        requireRgba128x256Buffer(fullRgba, "fullRgba")
        val upper = embedOneFromRgba128x256(upperRgba)
        val head = embedOneFromRgba128x256(headRgba)
        val full = embedOneFromRgba128x256(fullRgba)
        return EmbeddingTriplet(embeddingDim, upper, head, full)
    }

    /**
     * Computes adaptive upper/head/full crops for [box] and embeds them directly from an
     * RGBA8888 upright frame buffer (`frameWidth x frameHeight`, 4 bytes per pixel at offset 0).
     */
    fun embedTripletFromRgbaCrop(
        rgba: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        box: BoxPx,
    ): EmbeddingTriplet {
        val crops = computeTripletCrops(box, frameWidth, frameHeight)
        return embedTripletFromRgbaCrop(rgba, frameWidth, frameHeight, crops)
    }

    /**
     * Embeds pre-computed [crops] directly from an RGBA8888 upright frame buffer
     * (`frameWidth x frameHeight`, 4 bytes per pixel at offset 0).
     */
    fun embedTripletFromRgbaCrop(
        rgba: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        crops: TripletCropRects,
    ): EmbeddingTriplet {
        check(!closed) { "OsNetEmbedder is closed" }
        require(frameWidth > 0 && frameHeight > 0) {
            "Frame dimensions must be positive: ${frameWidth}x$frameHeight"
        }
        val requiredBytes = frameWidth.toLong() * frameHeight.toLong() * 4L
        require(rgba.capacity().toLong() >= requiredBytes) {
            "RGBA buffer too small: capacity=${rgba.capacity()}, required=$requiredBytes"
        }
        val upper = embedOneFromRgba(rgba, frameWidth, frameHeight, crops.upper)
        val head = embedOneFromRgba(rgba, frameWidth, frameHeight, crops.head)
        val full = embedOneFromRgba(rgba, frameWidth, frameHeight, crops.full)
        return EmbeddingTriplet(embeddingDim, upper, head, full)
    }

    private fun requireRgbBuffer(buffer: ByteBuffer, name: String) {
        require(buffer.capacity() >= RGB_CROP_BYTES) {
            "$name buffer too small: capacity=${buffer.capacity()}, required=$RGB_CROP_BYTES " +
                "(${INPUT_WIDTH}x${INPUT_HEIGHT}x3 RGB)"
        }
    }

    private fun requireRgba128x256Buffer(buffer: ByteBuffer, name: String) {
        require(buffer.capacity() >= RGBA_CROP_BYTES) {
            "$name buffer too small: capacity=${buffer.capacity()}, required=$RGBA_CROP_BYTES " +
                "(${INPUT_WIDTH}x${INPUT_HEIGHT}x4 RGBA)"
        }
    }

    private fun embedOneFromRgb(rgb: ByteBuffer): ShortArray {
        fillInputFromRgb(rgb)
        return runInferenceEncoded()
    }

    private fun embedOneFromRgba128x256(rgba: ByteBuffer): ShortArray {
        fillInputFromRgba128x256(rgba)
        return runInferenceEncoded()
    }

    private fun embedOneFromRgba(
        rgba: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        crop: BoxPx,
    ): ShortArray {
        fillInputFromRgbaCrop(rgba, frameWidth, frameHeight, crop)
        return runInferenceEncoded()
    }

    private fun runInferenceEncoded(): ShortArray {
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
        readOutput()
        return Float16.encodeNormalized(outputFloats)
    }

    private fun readOutput() {
        val fb = outputFloatBuffer
        if (fb != null) {
            fb.position(0)
            fb.get(outputFloats, 0, embeddingDim)
            return
        }
        val scale = outputQuantScale
        val zp = outputQuantZeroPoint
        if (outputIsInt8) {
            for (i in 0 until embeddingDim) {
                outputFloats[i] = (outputBuffer.get(i).toInt() - zp) * scale
            }
        } else {
            for (i in 0 until embeddingDim) {
                outputFloats[i] = ((outputBuffer.get(i).toInt() and 0xFF) - zp) * scale
            }
        }
    }

    private fun fillInputFromRgb(rgb: ByteBuffer) {
        val prevPos = rgb.position()
        rgb.position(0)
        rgb.get(rgbCropScratch, 0, RGB_CROP_BYTES)
        rgb.position(prevPos)

        val fb = inputFloatBuffer
        if (fb != null) {
            val dst = inputFloatScratch!!
            val rl = rFloatLut!!
            val gl = gFloatLut!!
            val bl = bFloatLut!!
            var i = 0
            val limit = RGB_CROP_BYTES
            while (i < limit) {
                dst[i] = rl[rgbCropScratch[i].toInt() and 0xFF]
                dst[i + 1] = gl[rgbCropScratch[i + 1].toInt() and 0xFF]
                dst[i + 2] = bl[rgbCropScratch[i + 2].toInt() and 0xFF]
                i += 3
            }
            fb.position(0)
            fb.put(dst, 0, limit)
            inputBuffer.clear()
        } else {
            val dst = inputByteScratch!!
            val rl = rQuantLut!!
            val gl = gQuantLut!!
            val bl = bQuantLut!!
            var i = 0
            val limit = RGB_CROP_BYTES
            while (i < limit) {
                dst[i] = rl[rgbCropScratch[i].toInt() and 0xFF]
                dst[i + 1] = gl[rgbCropScratch[i + 1].toInt() and 0xFF]
                dst[i + 2] = bl[rgbCropScratch[i + 2].toInt() and 0xFF]
                i += 3
            }
            inputBuffer.position(0)
            inputBuffer.put(dst, 0, limit)
            inputBuffer.clear()
        }
    }

    private fun fillInputFromRgba128x256(rgba: ByteBuffer) {
        val prevPos = rgba.position()
        rgba.position(0)
        rgba.get(rgbaCropScratch, 0, RGBA_CROP_BYTES)
        rgba.position(prevPos)

        val fb = inputFloatBuffer
        if (fb != null) {
            val dst = inputFloatScratch!!
            val rl = rFloatLut!!
            val gl = gFloatLut!!
            val bl = bFloatLut!!
            var src = 0
            var out = 0
            val limit = RGBA_CROP_BYTES
            while (src < limit) {
                dst[out] = rl[rgbaCropScratch[src].toInt() and 0xFF]
                dst[out + 1] = gl[rgbaCropScratch[src + 1].toInt() and 0xFF]
                dst[out + 2] = bl[rgbaCropScratch[src + 2].toInt() and 0xFF]
                src += 4
                out += 3
            }
            fb.position(0)
            fb.put(dst, 0, out)
            inputBuffer.clear()
        } else {
            val dst = inputByteScratch!!
            val rl = rQuantLut!!
            val gl = gQuantLut!!
            val bl = bQuantLut!!
            var src = 0
            var out = 0
            val limit = RGBA_CROP_BYTES
            while (src < limit) {
                dst[out] = rl[rgbaCropScratch[src].toInt() and 0xFF]
                dst[out + 1] = gl[rgbaCropScratch[src + 1].toInt() and 0xFF]
                dst[out + 2] = bl[rgbaCropScratch[src + 2].toInt() and 0xFF]
                src += 4
                out += 3
            }
            inputBuffer.position(0)
            inputBuffer.put(dst, 0, out)
            inputBuffer.clear()
        }
    }

    private fun fillInputFromRgbaCrop(
        rgba: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        crop: BoxPx,
    ) {
        val maxX = frameWidth - 1
        val maxY = frameHeight - 1
        val x0 = crop.x1
        val y0 = crop.y1
        val stepX = crop.width / INPUT_WIDTH
        val stepY = crop.height / INPUT_HEIGHT
        val scratch = interleavedRgbScratch
        var dst = 0
        for (oy in 0 until INPUT_HEIGHT) {
            val fy = (y0 + (oy + 0.5f) * stepY - 0.5f).coerceIn(-1f, maxY + 1f)
            val iy0 = floor(fy).toInt()
            val ty = fy - iy0
            val row0 = iy0.coerceIn(0, maxY) * frameWidth
            val row1 = (iy0 + 1).coerceIn(0, maxY) * frameWidth
            val w0y = 1f - ty
            val w1y = ty
            for (ox in 0 until INPUT_WIDTH) {
                val fx = (x0 + (ox + 0.5f) * stepX - 0.5f).coerceIn(-1f, maxX + 1f)
                val ix0 = floor(fx).toInt()
                val tx = fx - ix0
                val cx0 = ix0.coerceIn(0, maxX)
                val cx1 = (ix0 + 1).coerceIn(0, maxX)
                val p00 = (row0 + cx0) * 4
                val p10 = (row0 + cx1) * 4
                val p01 = (row1 + cx0) * 4
                val p11 = (row1 + cx1) * 4
                val w0x = 1f - tx
                val w1x = tx
                val w00 = w0x * w0y
                val w10 = w1x * w0y
                val w01 = w0x * w1y
                val w11 = w1x * w1y
                scratch[dst++] = (rgba.get(p00).toInt() and 0xFF) * w00 +
                    (rgba.get(p10).toInt() and 0xFF) * w10 +
                    (rgba.get(p01).toInt() and 0xFF) * w01 +
                    (rgba.get(p11).toInt() and 0xFF) * w11
                scratch[dst++] = (rgba.get(p00 + 1).toInt() and 0xFF) * w00 +
                    (rgba.get(p10 + 1).toInt() and 0xFF) * w10 +
                    (rgba.get(p01 + 1).toInt() and 0xFF) * w01 +
                    (rgba.get(p11 + 1).toInt() and 0xFF) * w11
                scratch[dst++] = (rgba.get(p00 + 2).toInt() and 0xFF) * w00 +
                    (rgba.get(p10 + 2).toInt() and 0xFF) * w10 +
                    (rgba.get(p01 + 2).toInt() and 0xFF) * w01 +
                    (rgba.get(p11 + 2).toInt() and 0xFF) * w11
            }
        }
        writeScratchToInput()
    }

    private fun writeScratchToInput() {
        val scratch = interleavedRgbScratch
        val fb = inputFloatBuffer
        if (fb != null) {
            fb.position(0)
            var i = 0
            while (i < scratch.size) {
                fb.put(scratch[i] * rMul + rAdd)
                fb.put(scratch[i + 1] * gMul + gAdd)
                fb.put(scratch[i + 2] * bMul + bAdd)
                i += 3
            }
            inputBuffer.clear()
        } else {
            inputBuffer.position(0)
            val minQ = inputQuantMin
            val maxQ = inputQuantMax
            var i = 0
            while (i < scratch.size) {
                inputBuffer.put((scratch[i] * rMul + rAdd).roundToInt().coerceIn(minQ, maxQ).toByte())
                inputBuffer.put((scratch[i + 1] * gMul + gAdd).roundToInt().coerceIn(minQ, maxQ).toByte())
                inputBuffer.put((scratch[i + 2] * bMul + bAdd).roundToInt().coerceIn(minQ, maxQ).toByte())
                i += 3
            }
            inputBuffer.clear()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handle.close()
    }

    companion object {
        const val INPUT_WIDTH: Int = 128
        const val INPUT_HEIGHT: Int = 256

        /** Minimum microsecond spacing between periodic re-embeddings of a track. */
        const val EMBED_INTERVAL_US: Long = 150_000L

        /** Smart cruise cadence when a track is solo/unambiguous (1.0 s). */
        const val SMART_SOLO_INTERVAL_US: Long = 1_000_000L

        /** Smart cadence when multiple subjects are present in the frame (400 ms). */
        const val SMART_CROWD_INTERVAL_US: Long = 400_000L

        private const val EARLY_EMBED_APPEARANCES: Int = 3
        private const val EARLY_SMART_APPEARANCES: Int = 2
        private const val RGB_CROP_BYTES: Int = INPUT_WIDTH * INPUT_HEIGHT * 3
        private const val RGBA_CROP_BYTES: Int = INPUT_WIDTH * INPUT_HEIGHT * 4

        private const val MEAN_R: Float = 0.485f
        private const val MEAN_G: Float = 0.456f
        private const val MEAN_B: Float = 0.406f
        private const val STD_R: Float = 0.229f
        private const val STD_G: Float = 0.224f
        private const val STD_B: Float = 0.225f

        private const val INNER_INSET_FRACTION: Float = 0.12f
        private const val MIN_INNER_WIDTH_PX: Float = 4f
        private const val SEATED_ASPECT_THRESHOLD: Float = 0.48f
        private const val STANDING_UPPER_FRAC: Float = 0.56f
        private const val STANDING_HEAD_FRAC: Float = 0.28f
        private const val SEATED_UPPER_FRAC: Float = 0.85f
        private const val SEATED_HEAD_FRAC: Float = 0.42f

        /**
         * Computes adaptive upper-body / head / full crops for [box] clamped to the frame.
         *
         * Upper and head crops inset horizontally by 12% of box width per side (falling back to
         * the full box width when the resulting inner width is < 4 px). Standing boxes
         * (`aspectRatio <= 0.48`) use 56% / 28% of box height; seated/partial boxes use
         * 85% / 42% of box height.
         */
        fun computeTripletCrops(box: BoxPx, frameW: Int, frameH: Int): TripletCropRects {
            require(frameW > 0 && frameH > 0) {
                "Frame dimensions must be positive: ${frameW}x$frameH"
            }
            val boxW = box.width
            val inset = boxW * INNER_INSET_FRACTION
            val innerW = boxW - 2f * inset
            val innerX1: Float
            val innerX2: Float
            if (innerW < MIN_INNER_WIDTH_PX) {
                innerX1 = box.x1
                innerX2 = box.x2
            } else {
                innerX1 = box.x1 + inset
                innerX2 = box.x2 - inset
            }
            val boxH = box.height
            val seated = box.aspectRatio > SEATED_ASPECT_THRESHOLD
            val upperFrac = if (seated) SEATED_UPPER_FRAC else STANDING_UPPER_FRAC
            val headFrac = if (seated) SEATED_HEAD_FRAC else STANDING_HEAD_FRAC
            val full = box.clampTo(frameW, frameH)
            val upper = BoxPx(innerX1, box.y1, innerX2, box.y1 + boxH * upperFrac)
                .clampTo(frameW, frameH)
            val head = BoxPx(innerX1, box.y1, innerX2, box.y1 + boxH * headFrac)
                .clampTo(frameW, frameH)
            return TripletCropRects(upper = upper, head = head, full = full)
        }

        /**
         * Embedding cadence policy: always embed the first 3 appearances of a track, then at
         * most once every [EMBED_INTERVAL_US] microseconds strictly in `ptsUs`.
         */
        fun shouldEmbed(
            trackId: Int,
            ptsUs: PtsUs,
            lastEmbedPtsUs: Long?,
            embedCount: Int,
        ): Boolean {
            if (embedCount < EARLY_EMBED_APPEARANCES) return true
            if (lastEmbedPtsUs == null) return true
            return ptsUs - lastEmbedPtsUs >= EMBED_INTERVAL_US
        }

        /**
         * Adaptive Re-ID cadence: embeds the first 2 appearances of a track immediately so
         * the gallery forms rapidly, then refreshes every 400 ms in multi-subject scenes and
         * every 1.0 s when a single subject is tracked without competitors.
         */
        fun shouldEmbedSmart(
            trackId: Int,
            ptsUs: PtsUs,
            lastEmbedPtsUs: Long?,
            embedCount: Int,
            hasCompetingTracks: Boolean,
        ): Boolean {
            if (embedCount < EARLY_SMART_APPEARANCES) return true
            if (lastEmbedPtsUs == null) return true
            val interval = if (hasCompetingTracks) SMART_CROWD_INTERVAL_US else SMART_SOLO_INTERVAL_US
            return ptsUs - lastEmbedPtsUs >= interval
        }
    }
}
