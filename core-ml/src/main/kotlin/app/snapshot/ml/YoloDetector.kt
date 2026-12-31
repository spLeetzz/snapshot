package app.snapshot.ml

import app.snapshot.model.BoxPx
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Letterbox mapping between the model input square and the upright source frame.
 * Forward mapping: `input = source * scale + pad`. Inverse: `source = (input - pad) / scale`.
 */
data class LetterboxTransform(
    val inputSize: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val scale: Float,
    val padX: Float,
    val padY: Float,
) {
    companion object {
        fun compute(srcW: Int, srcH: Int, inputSize: Int): LetterboxTransform {
            require(srcW > 0 && srcH > 0 && inputSize > 0) {
                "LetterboxTransform requires positive dimensions: src=${srcW}x$srcH input=$inputSize"
            }
            val scale = min(
                inputSize.toFloat() / srcW.toFloat(),
                inputSize.toFloat() / srcH.toFloat(),
            )
            val padX = (inputSize - srcW * scale) * 0.5f
            val padY = (inputSize - srcH * scale) * 0.5f
            return LetterboxTransform(inputSize, srcW, srcH, scale, padX, padY)
        }
    }
}

/** One class-filtered detection in upright source pixel coordinates. */
data class RawDetection(
    val classId: Int,
    val box: BoxPx,
    val confidence: Float,
)

/**
 * On-device YOLO11n/s detector using LiteRT.
 *
 * Expects an NHWC `[1, inputSize, inputSize, 3]` input (FLOAT32 normalized `[0..1]`, or
 * quantized INT8/UINT8) and either `[1, 84, N]` (Ultralytics default, channels-first) or
 * `[1, N, 84]` (channels-last) output. The RGBA proxy passed to [detect] is the letterboxed
 * `inputSize x inputSize` proxy rendered on the GPU; detections are un-letterboxed into upright
 * source pixel coordinates.
 *
 * All input/output/scratch buffers are pre-allocated once so [detect] performs no per-frame
 * pixel or tensor buffer allocation.
 */
class YoloDetector(
    modelStore: ModelStore,
    assetName: String = ModelStore.ASSET_YOLO_DETECTOR,
    requestedInputSize: Int = AUTO_INPUT_SIZE,
    val confThreshold: Float = DEFAULT_CONF_THRESHOLD,
    val iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
    val classFilter: Int? = null,
    preferGpu: Boolean = true,
) : AutoCloseable {

    private val handle: ModelStore.ModelHandle = requireNotNull(
        modelStore.openInterpreter(assetName, preferGpu),
    ) {
        "Unable to open YOLO model asset '$assetName'. " +
            "Place the .tflite file in app/src/main/assets/."
    }
    private val interpreter: Interpreter = handle.interpreter

    /** Resolved square input dimension read from the loaded model tensor (e.g. 320 or 480). */
    val inputSize: Int

    private val channelsFirst: Boolean
    private val numChannels: Int
    private val numBoxes: Int

    private val inputBuffer: ByteBuffer
    private val inputFloatBuffer: FloatBuffer?
    private val rgbaScratch: ByteArray
    private val inputFloatScratch: FloatArray?
    private val inputByteScratch: ByteArray?
    private val floatLut: FloatArray?
    private val quantLut: ByteArray?

    private val outputBuffer: ByteBuffer
    private val outputFloatBuffer: FloatBuffer?
    private val outputFloats: FloatArray
    private val outputElements: Int
    private val outputIsInt8: Boolean
    private val outputQuantScale: Float
    private val outputQuantZeroPoint: Int

    private val scratch: YoloParseScratch
    private val rgbaBytes: Int
    private var closed = false

    init {
        require(requestedInputSize >= 0) { "requestedInputSize must be >= 0, got $requestedInputSize" }
        require(confThreshold in 0f..1f) { "confThreshold must be in [0, 1], got $confThreshold" }
        require(iouThreshold in 0f..1f) { "iouThreshold must be in [0, 1], got $iouThreshold" }
        require(interpreter.inputTensorCount == 1 && interpreter.outputTensorCount == 1) {
            "YOLO model must have exactly 1 input and 1 output tensor"
        }

        val inputTensor = interpreter.getInputTensor(0)
        val outputTensor = interpreter.getOutputTensor(0)

        val inShape = inputTensor.shape()
        require(inShape.size == 4 && inShape[0] == 1 && inShape[1] > 0 && inShape[1] == inShape[2] && inShape[3] == 3) {
            "YOLO input tensor must be square [1, S, S, 3], got ${inShape.contentToString()}"
        }
        val resolvedSize = inShape[1]
        if (requestedInputSize > 0) {
            require(resolvedSize == requestedInputSize) {
                "YOLO input tensor must be [1, $requestedInputSize, $requestedInputSize, 3], got ${inShape.contentToString()}"
            }
        }
        inputSize = resolvedSize

        val inDtype = inputTensor.dataType()
        val inElementBytes = when (inDtype) {
            DataType.FLOAT32 -> 4
            DataType.INT8, DataType.UINT8 -> 1
            else -> throw IllegalArgumentException("Unsupported YOLO input dtype: $inDtype")
        }
        val pixels = resolvedSize * resolvedSize
        rgbaBytes = pixels * 4
        rgbaScratch = ByteArray(rgbaBytes)
        val inBuf = ByteBuffer.allocateDirect(pixels * 3 * inElementBytes)
            .order(ByteOrder.nativeOrder())
        inputBuffer = inBuf
        if (inDtype == DataType.FLOAT32) {
            inputFloatBuffer = inBuf.asFloatBuffer()
            inputFloatScratch = FloatArray(pixels * 3)
            inputByteScratch = null
            floatLut = FloatArray(256) { it * (1f / 255f) }
            quantLut = null
        } else {
            inputFloatBuffer = null
            inputFloatScratch = null
            inputByteScratch = ByteArray(pixels * 3)
            floatLut = null
            val qp = inputTensor.quantizationParams()
            val scale = qp.scale
            require(scale > 0f) { "YOLO quantized input tensor has invalid scale $scale" }
            val mul = (1f / 255f) / scale
            val add = qp.zeroPoint.toFloat()
            val minQ = if (inDtype == DataType.INT8) -128 else 0
            val maxQ = if (inDtype == DataType.INT8) 127 else 255
            quantLut = ByteArray(256) { v ->
                (v * mul + add).roundToInt().coerceIn(minQ, maxQ).toByte()
            }
        }

        val outShape = outputTensor.shape()
        require(outShape.size == 3 && outShape[0] == 1) {
            "YOLO output tensor must be [1, C, N] or [1, N, C], got ${outShape.contentToString()}"
        }
        val dimA = outShape[1]
        val dimB = outShape[2]
        val channelsFirstLocal: Boolean
        val numChannelsLocal: Int
        val numBoxesLocal: Int
        when {
            dimA == COCO_OUTPUT_CHANNELS && dimB != COCO_OUTPUT_CHANNELS -> {
                channelsFirstLocal = true
                numChannelsLocal = dimA
                numBoxesLocal = dimB
            }
            dimB == COCO_OUTPUT_CHANNELS && dimA != COCO_OUTPUT_CHANNELS -> {
                channelsFirstLocal = false
                numChannelsLocal = dimB
                numBoxesLocal = dimA
            }
            dimA <= dimB -> {
                channelsFirstLocal = true
                numChannelsLocal = dimA
                numBoxesLocal = dimB
            }
            else -> {
                channelsFirstLocal = false
                numChannelsLocal = dimB
                numBoxesLocal = dimA
            }
        }
        require(numChannelsLocal >= 5 && numBoxesLocal > 0) {
            "Invalid YOLO output shape: ${outShape.contentToString()}"
        }
        channelsFirst = channelsFirstLocal
        numChannels = numChannelsLocal
        numBoxes = numBoxesLocal

        val outDtype = outputTensor.dataType()
        val outElementBytes = when (outDtype) {
            DataType.FLOAT32 -> 4
            DataType.INT8, DataType.UINT8 -> 1
            else -> throw IllegalArgumentException("Unsupported YOLO output dtype: $outDtype")
        }
        val outElements = outputTensor.numElements()
        require(outElements == numChannelsLocal * numBoxesLocal) {
            "YOLO output element count $outElements does not match ${numChannelsLocal}x$numBoxesLocal"
        }
        val outBuf = ByteBuffer.allocateDirect(outElements * outElementBytes)
            .order(ByteOrder.nativeOrder())
        outputBuffer = outBuf
        outputElements = outElements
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
            require(scale > 0f) { "YOLO quantized output tensor has invalid scale $scale" }
            outputQuantScale = scale
            outputQuantZeroPoint = qp.zeroPoint
        }

        scratch = YoloParseScratch(numBoxesLocal)
    }

    /**
     * Runs detection on a letterboxed RGBA8888 proxy of size `inputSize x inputSize` (bytes
     * starting at offset 0) and returns detections in upright source pixel coordinates.
     */
    fun detect(
        rgbaProxy: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        confThresholdOverride: Float = confThreshold,
    ): List<RawDetection> {
        check(!closed) { "YoloDetector is closed" }
        require(srcWidth > 0 && srcHeight > 0) {
            "Source dimensions must be positive: ${srcWidth}x$srcHeight"
        }
        require(rgbaProxy.capacity() >= rgbaBytes) {
            "RGBA proxy buffer too small: capacity=${rgbaProxy.capacity()}, required=$rgbaBytes"
        }

        fillInput(rgbaProxy)
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
        readOutput()

        val scale = min(
            inputSize.toFloat() / srcWidth.toFloat(),
            inputSize.toFloat() / srcHeight.toFloat(),
        )
        val padX = (inputSize - srcWidth * scale) * 0.5f
        val padY = (inputSize - srcHeight * scale) * 0.5f
        val result = ArrayList<RawDetection>()
        parseInto(
            raw = outputFloats,
            numChannels = numChannels,
            numBoxes = numBoxes,
            channelsFirst = channelsFirst,
            inputSize = inputSize,
            scale = scale,
            padX = padX,
            padY = padY,
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            confThreshold = confThresholdOverride.coerceIn(0f, 1f),
            iouThreshold = iouThreshold,
            classFilter = classFilter,
            scratch = scratch,
            out = result,
        )
        return result
    }

    private fun fillInput(rgbaProxy: ByteBuffer) {
        val prevPos = rgbaProxy.position()
        rgbaProxy.position(0)
        rgbaProxy.get(rgbaScratch, 0, rgbaBytes)
        rgbaProxy.position(prevPos)

        val fb = inputFloatBuffer
        if (fb != null) {
            val dst = inputFloatScratch!!
            val lut = floatLut!!
            var src = 0
            var out = 0
            val limit = rgbaBytes
            while (src < limit) {
                dst[out] = lut[rgbaScratch[src].toInt() and 0xFF]
                dst[out + 1] = lut[rgbaScratch[src + 1].toInt() and 0xFF]
                dst[out + 2] = lut[rgbaScratch[src + 2].toInt() and 0xFF]
                src += 4
                out += 3
            }
            fb.position(0)
            fb.put(dst, 0, out)
            inputBuffer.clear()
        } else {
            val dst = inputByteScratch!!
            val lut = quantLut!!
            var src = 0
            var out = 0
            val limit = rgbaBytes
            while (src < limit) {
                dst[out] = lut[rgbaScratch[src].toInt() and 0xFF]
                dst[out + 1] = lut[rgbaScratch[src + 1].toInt() and 0xFF]
                dst[out + 2] = lut[rgbaScratch[src + 2].toInt() and 0xFF]
                src += 4
                out += 3
            }
            inputBuffer.position(0)
            inputBuffer.put(dst, 0, out)
            inputBuffer.clear()
        }
    }

    private fun readOutput() {
        val fb = outputFloatBuffer
        if (fb != null) {
            fb.position(0)
            fb.get(outputFloats, 0, outputElements)
            return
        }
        val scale = outputQuantScale
        val zp = outputQuantZeroPoint
        if (outputIsInt8) {
            for (i in 0 until outputElements) {
                outputFloats[i] = (outputBuffer.get(i).toInt() - zp) * scale
            }
        } else {
            for (i in 0 until outputElements) {
                outputFloats[i] = ((outputBuffer.get(i).toInt() and 0xFF) - zp) * scale
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handle.close()
    }

    companion object {
        const val AUTO_INPUT_SIZE: Int = 0
        const val DEFAULT_INPUT_SIZE: Int = 320
        const val DEFAULT_CONF_THRESHOLD: Float = 0.35f
        const val DEFAULT_IOU_THRESHOLD: Float = 0.45f

        private const val COCO_OUTPUT_CHANNELS: Int = 84
        private const val NORMALIZED_COORD_MAX: Float = 2.0f

        /**
         * Pure-Kotlin YOLO post-processing shared by [detect] and unit tests.
         *
         * Handles both `[1, numChannels, numBoxes]` (`channelsFirst = true`) and
         * `[1, numBoxes, numChannels]` (`channelsFirst = false`) layouts, auto-detects normalized
         * `[0..1]` versus input-pixel coordinates, un-letterboxes into upright source pixels,
         * clamps to the source frame, and applies per-class greedy NMS.
         *
         * @param classFilter null selects the argmax class across all classes (tap-anything);
         *   a non-null value scores only that class ID and emits only that class.
         */
        fun parseYoloOutput(
            raw: FloatArray,
            numChannels: Int,
            numBoxes: Int,
            channelsFirst: Boolean,
            letterbox: LetterboxTransform,
            confThreshold: Float,
            iouThreshold: Float = 0.45f,
            classFilter: Int? = null,
        ): List<RawDetection> {
            require(numChannels >= 5) { "numChannels must be >= 5, got $numChannels" }
            require(numBoxes > 0) { "numBoxes must be > 0, got $numBoxes" }
            require(raw.size.toLong() >= numChannels.toLong() * numBoxes.toLong()) {
                "raw tensor too small: size=${raw.size}, required=${numChannels.toLong() * numBoxes.toLong()}"
            }
            require(
                letterbox.inputSize > 0 && letterbox.srcWidth > 0 && letterbox.srcHeight > 0 &&
                    letterbox.scale > 0f,
            ) {
                "Invalid LetterboxTransform: $letterbox"
            }
            require(confThreshold in 0f..1f) {
                "confThreshold must be in [0, 1], got $confThreshold"
            }
            require(iouThreshold in 0f..1f) {
                "iouThreshold must be in [0, 1], got $iouThreshold"
            }

            val out = ArrayList<RawDetection>()
            val scratch = YoloParseScratch(numBoxes)
            parseInto(
                raw = raw,
                numChannels = numChannels,
                numBoxes = numBoxes,
                channelsFirst = channelsFirst,
                inputSize = letterbox.inputSize,
                scale = letterbox.scale,
                padX = letterbox.padX,
                padY = letterbox.padY,
                srcWidth = letterbox.srcWidth,
                srcHeight = letterbox.srcHeight,
                confThreshold = confThreshold,
                iouThreshold = iouThreshold,
                classFilter = classFilter,
                scratch = scratch,
                out = out,
            )
            return out
        }

        private fun parseInto(
            raw: FloatArray,
            numChannels: Int,
            numBoxes: Int,
            channelsFirst: Boolean,
            inputSize: Int,
            scale: Float,
            padX: Float,
            padY: Float,
            srcWidth: Int,
            srcHeight: Int,
            confThreshold: Float,
            iouThreshold: Float,
            classFilter: Int?,
            scratch: YoloParseScratch,
            out: MutableList<RawDetection>,
        ) {
            val numClasses = numChannels - 4
            if (classFilter != null && (classFilter < 0 || classFilter >= numClasses)) return

            val boxes = scratch.boxes
            val scores = scratch.scores
            val classes = scratch.classes
            val channelStride = if (channelsFirst) numBoxes else 1
            var count = 0
            var maxCoord = 0f

            for (b in 0 until numBoxes) {
                val boxBase = if (channelsFirst) b else b * numChannels
                val cx = raw[boxBase]
                val cy = raw[boxBase + channelStride]
                val w = raw[boxBase + 2 * channelStride]
                val h = raw[boxBase + 3 * channelStride]

                val m = maxOf(maxOf(abs(cx), abs(cy)), maxOf(abs(w), abs(h)))
                if (m.isFinite() && m > maxCoord) maxCoord = m

                val scoreBase = boxBase + 4 * channelStride
                val classId: Int
                val score: Float
                if (classFilter != null) {
                    classId = classFilter
                    score = raw[scoreBase + classFilter * channelStride]
                } else {
                    var bestScore = -Float.MAX_VALUE
                    var bestClass = -1
                    var idx = scoreBase
                    for (c in 0 until numClasses) {
                        val s = raw[idx]
                        if (s.isFinite() && s > bestScore) {
                            bestScore = s
                            bestClass = c
                        }
                        idx += channelStride
                    }
                    if (bestClass < 0) continue
                    classId = bestClass
                    score = bestScore
                }
                if (!score.isFinite() || score < confThreshold) continue

                val o = count * 4
                boxes[o] = cx
                boxes[o + 1] = cy
                boxes[o + 2] = w
                boxes[o + 3] = h
                scores[count] = score
                classes[count] = classId
                count++
            }
            if (count == 0) return

            val coordScale = if (maxCoord <= NORMALIZED_COORD_MAX) inputSize.toFloat() else 1f
            val srcW = srcWidth.toFloat()
            val srcH = srcHeight.toFloat()
            var write = 0
            for (i in 0 until count) {
                val o = i * 4
                val cx = boxes[o] * coordScale
                val cy = boxes[o + 1] * coordScale
                val w = boxes[o + 2] * coordScale
                val h = boxes[o + 3] * coordScale
                val x1 = (cx - w * 0.5f - padX) / scale
                val y1 = (cy - h * 0.5f - padY) / scale
                val x2 = (cx + w * 0.5f - padX) / scale
                val y2 = (cy + h * 0.5f - padY) / scale
                val nx1 = x1.coerceIn(0f, srcW)
                val ny1 = y1.coerceIn(0f, srcH)
                val nx2 = x2.coerceIn(nx1, srcW)
                val ny2 = y2.coerceIn(ny1, srcH)
                if (nx2 <= nx1 || ny2 <= ny1) continue

                val wo = write * 4
                boxes[wo] = nx1
                boxes[wo + 1] = ny1
                boxes[wo + 2] = nx2
                boxes[wo + 3] = ny2
                scores[write] = scores[i]
                classes[write] = classes[i]
                write++
            }
            if (write == 0) return

            val order = scratch.order
            val suppressed = scratch.suppressed
            for (i in 0 until write) {
                order[i] = i
                suppressed[i] = false
            }
            sortDescending(order, write, scores)

            for (i in 0 until write) {
                val idx = order[i]
                if (suppressed[idx]) continue
                val o = idx * 4
                out.add(
                    RawDetection(
                        classId = classes[idx],
                        box = BoxPx(boxes[o], boxes[o + 1], boxes[o + 2], boxes[o + 3]),
                        confidence = scores[idx],
                    ),
                )
                for (j in i + 1 until write) {
                    val jdx = order[j]
                    if (suppressed[jdx] || classes[jdx] != classes[idx]) continue
                    if (iouScratch(boxes, idx, jdx) > iouThreshold) {
                        suppressed[jdx] = true
                    }
                }
            }
        }

        private fun sortDescending(order: IntArray, count: Int, scores: FloatArray) {
            if (count <= 1) return
            for (i in count / 2 - 1 downTo 0) {
                siftDown(order, i, count, scores)
            }
            for (end in count - 1 downTo 1) {
                val tmp = order[0]
                order[0] = order[end]
                order[end] = tmp
                siftDown(order, 0, end, scores)
            }
        }

        private fun siftDown(order: IntArray, root: Int, count: Int, scores: FloatArray) {
            var r = root
            while (true) {
                val left = r * 2 + 1
                if (left >= count) break
                var smallest = r
                if (lowerPriority(order[left], order[smallest], scores)) smallest = left
                val right = left + 1
                if (right < count && lowerPriority(order[right], order[smallest], scores)) {
                    smallest = right
                }
                if (smallest == r) break
                val tmp = order[r]
                order[r] = order[smallest]
                order[smallest] = tmp
                r = smallest
            }
        }

        private fun lowerPriority(a: Int, b: Int, scores: FloatArray): Boolean {
            val sa = scores[a]
            val sb = scores[b]
            return sa < sb || (sa == sb && a > b)
        }

        private fun iouScratch(boxes: FloatArray, a: Int, b: Int): Float {
            val ai = a * 4
            val bi = b * 4
            val ax1 = boxes[ai]
            val ay1 = boxes[ai + 1]
            val ax2 = boxes[ai + 2]
            val ay2 = boxes[ai + 3]
            val bx1 = boxes[bi]
            val by1 = boxes[bi + 1]
            val bx2 = boxes[bi + 2]
            val by2 = boxes[bi + 3]
            val ix1 = if (ax1 > bx1) ax1 else bx1
            val iy1 = if (ay1 > by1) ay1 else by1
            val ix2 = if (ax2 < bx2) ax2 else bx2
            val iy2 = if (ay2 < by2) ay2 else by2
            val iw = ix2 - ix1
            val ih = iy2 - iy1
            if (iw <= 0f || ih <= 0f) return 0f
            val inter = iw * ih
            val areaA = (ax2 - ax1) * (ay2 - ay1)
            val areaB = (bx2 - bx1) * (by2 - by1)
            val union = areaA + areaB - inter
            return if (union > 1e-6f) inter / union else 0f
        }
    }
}

private class YoloParseScratch(capacity: Int) {
    val boxes: FloatArray = FloatArray(capacity * 4)
    val scores: FloatArray = FloatArray(capacity)
    val classes: IntArray = IntArray(capacity)
    val order: IntArray = IntArray(capacity)
    val suppressed: BooleanArray = BooleanArray(capacity)
}
