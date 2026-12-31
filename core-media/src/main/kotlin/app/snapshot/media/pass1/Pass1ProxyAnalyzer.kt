package app.snapshot.media.pass1

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import app.snapshot.media.io.VideoMetadataProber
import app.snapshot.model.BoxPx
import app.snapshot.model.Detection
import app.snapshot.model.FrameDetections
import app.snapshot.model.PipelineConfig
import app.snapshot.model.ProxyAnalyzer
import app.snapshot.model.PtsUs
import app.snapshot.model.Timebase
import app.snapshot.model.TrackCacheCodec
import app.snapshot.model.VideoMetadata
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * Bridge between Pass 1 and the LiteRT models in :core-ml.
 * The proxy buffer is 480x480 RGBA8888 (top-down, upright frame letterboxed and centered).
 * [cropExtractor] returns a reusable 128x256 RGBA8888 top-down Re-ID crop for the given
 * upright source box, or null when the box is degenerate. Both buffers are reused across
 * frames and must be consumed before the next call.
 */
interface FrameMlEngine : AutoCloseable {
    val inputSize: Int
    val embeddingDim: Int

    fun detectAndTrack(
        ptsUs: PtsUs,
        proxyRgba: ByteBuffer,
        srcW: Int,
        srcH: Int,
        confThresh: Float,
        cropExtractor: (BoxPx) -> ByteBuffer?,
    ): List<Detection>

    override fun close()
}

/**
 * Pure-Kotlin frame pacing policy: enforces a minimum microsecond gap between processed
 * frames so thermal throttling drops frames before they ever reach the GPU or ML engine.
 * Rejects duplicate and non-monotonic timestamps without advancing state.
 */
class Pass1StridePolicy(
    thermalStrideMultiplier: Float = 1.0f,
    private val baseStepUs: Long = BASE_STEP_US,
    private val boostStepUs: Long = baseStepUs,
) {
    @Volatile
    private var multiplier: Float = sanitizeMultiplier(thermalStrideMultiplier)

    var thermalStrideMultiplier: Float
        get() = multiplier
        set(value) {
            multiplier = sanitizeMultiplier(value)
        }

    @Volatile
    private var boostFramesRemaining: Int = 0

    val isMotionBoosted: Boolean get() = boostFramesRemaining > 0 && boostStepUs < baseStepUs

    val minStepUs: Long
        get() {
            val activeBase = if (boostFramesRemaining > 0) boostStepUs else baseStepUs
            return (activeBase * multiplier).toLong()
        }

    private var lastProcessedPtsUs: PtsUs = Timebase.UNSET_PTS
    private var prevDetCount: Int = -1
    private var prevCentersByTrack = HashMap<Int, Float>()

    fun shouldProcess(ptsUs: PtsUs): Boolean {
        if (ptsUs <= lastProcessedPtsUs) return false
        if (lastProcessedPtsUs != Timebase.UNSET_PTS && ptsUs - lastProcessedPtsUs < minStepUs) {
            return false
        }
        lastProcessedPtsUs = ptsUs
        return true
    }

    /**
     * Feeds back frame detections so steady solo clips cruise at [baseStepUs] (~10 FPS) while
     * fast motion, subject entry/exit, or multi-subject interaction temporarily boost to
     * [boostStepUs] (~20 FPS).
     */
    fun observeDetections(detections: List<Detection>, srcW: Int, srcH: Int) {
        if (boostStepUs >= baseStepUs) return
        val diag = max(srcW, srcH).coerceAtLeast(1).toFloat()
        var triggered = detections.size > 1 ||
            (prevDetCount > 0 && detections.isEmpty()) ||
            (prevDetCount == 0 && detections.isNotEmpty())
        if (!triggered && prevCentersByTrack.isNotEmpty()) {
            for (det in detections) {
                val prev = prevCentersByTrack[det.trackId] ?: continue
                val cur = det.box.cx + det.box.cy
                if (abs(cur - prev) / diag >= MOTION_BOOST_THRESHOLD) {
                    triggered = true
                    break
                }
            }
        }
        prevDetCount = detections.size
        prevCentersByTrack.clear()
        for (det in detections) {
            prevCentersByTrack[det.trackId] = det.box.cx + det.box.cy
        }
        if (triggered) {
            boostFramesRemaining = BOOST_HOLD_FRAMES
        } else if (boostFramesRemaining > 0) {
            boostFramesRemaining--
        }
    }

    fun reset() {
        lastProcessedPtsUs = Timebase.UNSET_PTS
        boostFramesRemaining = 0
        prevDetCount = -1
        prevCentersByTrack.clear()
    }

    companion object {
        const val BASE_STEP_US = 33_000L
        const val ADAPTIVE_CRUISE_STEP_US = 95_000L
        const val ADAPTIVE_BOOST_STEP_US = 48_000L
        private const val MOTION_BOOST_THRESHOLD = 0.045f
        private const val BOOST_HOLD_FRAMES = 3

        fun adaptive(thermalStrideMultiplier: Float = 1.0f): Pass1StridePolicy =
            Pass1StridePolicy(
                thermalStrideMultiplier = thermalStrideMultiplier,
                baseStepUs = ADAPTIVE_CRUISE_STEP_US,
                boostStepUs = ADAPTIVE_BOOST_STEP_US,
            )

        fun sanitizeMultiplier(value: Float): Float =
            if (value.isNaN() || value < 1f) 1f else value
    }
}

/**
 * Zero-copy Pass 1 analyzer: hardware MediaCodec decodes directly into [EglProxySurface.inputSurface],
 * only the compact 480x480 proxy and 128x256 Re-ID crop ever cross to CPU memory, and the TrackCache
 * checkpoint is written atomically via a .tmp file. All native/ML resources are released before
 * returning so peak RAM drops ahead of Pass 3.
 */
class Pass1ProxyAnalyzer(
    private val context: Context,
    private val mlEngineFactory: () -> FrameMlEngine,
    val stridePolicy: Pass1StridePolicy = Pass1StridePolicy.adaptive(),
) : ProxyAnalyzer {

    override suspend fun analyze(
        sourceUri: String,
        cacheFile: File,
        config: PipelineConfig,
        onProgress: (processedPtsUs: PtsUs, durationUs: PtsUs) -> Unit,
    ): VideoMetadata {
        // Pin Pass 1 to a single dedicated OS thread: both EglProxySurface's EGLContext and
        // LiteRT's GpuDelegate require init, per-frame execution, and close on the exact same thread.
        val pass1Dispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "SnapshotPass1").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        return try {
            withContext(pass1Dispatcher) {
                analyzePinned(sourceUri, cacheFile, config, onProgress)
            }
        } finally {
            pass1Dispatcher.close()
        }
    }

    private suspend fun analyzePinned(
        sourceUri: String,
        cacheFile: File,
        config: PipelineConfig,
        onProgress: (processedPtsUs: PtsUs, durationUs: PtsUs) -> Unit,
    ): VideoMetadata {
        val metadata = VideoMetadataProber.probe(context, sourceUri)
        val targetFile = cacheFile.absoluteFile
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        if (tmpFile.exists()) tmpFile.delete()

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var eglSurface: EglProxySurface? = null
        var mlEngine: FrameMlEngine? = null
        var writer: TrackCacheCodec.StreamWriter? = null
        try {
            currentCoroutineContext().ensureActive()
            val engine = mlEngineFactory()
            mlEngine = engine
            val egl = EglProxySurface(
                uprightWidth = metadata.uprightWidth,
                uprightHeight = metadata.uprightHeight,
                rotationDegrees = metadata.rotationDegrees,
                proxySize = engine.inputSize,
            )
            eglSurface = egl

            val mediaExtractor = MediaExtractor()
            extractor = mediaExtractor
            VideoMetadataProber.configureExtractorDataSource(context, mediaExtractor, sourceUri)
            val videoTrackIndex = findVideoTrackIndex(mediaExtractor)
            if (videoTrackIndex < 0) {
                throw IllegalStateException("No video track found in $sourceUri")
            }
            mediaExtractor.selectTrack(videoTrackIndex)
            val format = mediaExtractor.getTrackFormat(videoTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Video track has no MIME type in $sourceUri")

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            if (!format.containsKey(MediaFormat.KEY_ROTATION) && metadata.rotationDegrees != 0) {
                format.setInteger(MediaFormat.KEY_ROTATION, metadata.rotationDegrees)
            }
            if (metadata.isHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                format.setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                    MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                )
            }
            configureForOfflineDecode(codec, format, egl.inputSurface)
            codec.start()

            stridePolicy.reset()
            val fileOutput = FileOutputStream(tmpFile)
            val streamWriter = try {
                TrackCacheCodec.StreamWriter(fileOutput, metadata, engine.embeddingDim)
            } catch (t: Throwable) {
                fileOutput.close()
                throw t
            }
            writer = streamWriter
            try {
                decodeAndAnalyze(
                    codec = codec,
                    extractor = mediaExtractor,
                    egl = egl,
                    engine = engine,
                    writer = streamWriter,
                    metadata = metadata,
                    config = config,
                    onProgress = onProgress,
                )
            } finally {
                streamWriter.close()
                writer = null
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            return metadata
        } catch (t: Throwable) {
            try {
                writer?.close()
            } catch (_: Exception) {
            }
            tmpFile.delete()
            throw t
        } finally {
            // CRITICAL INVARIANT: release codec, extractor, EGL surface, and ML engine before returning.
            try {
                decoder?.stop()
            } catch (_: Exception) {
            }
            try {
                decoder?.release()
            } catch (_: Exception) {
            }
            try {
                extractor?.release()
            } catch (_: Exception) {
            }
            try {
                eglSurface?.close()
            } catch (_: Exception) {
            }
            try {
                mlEngine?.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun decodeAndAnalyze(
        codec: MediaCodec,
        extractor: MediaExtractor,
        egl: EglProxySurface,
        engine: FrameMlEngine,
        writer: TrackCacheCodec.StreamWriter,
        metadata: VideoMetadata,
        config: PipelineConfig,
        onProgress: (processedPtsUs: PtsUs, durationUs: PtsUs) -> Unit,
    ) {
        var inputDone = false
        var outputDone = false
        var lastWrittenPtsUs: PtsUs = Timebase.UNSET_PTS
        var stallLoops = 0
        val bufferInfo = MediaCodec.BufferInfo()
        val durationUs = metadata.durationUs
        val startWallMs = SystemClock.elapsedRealtime()
        var analyzedFrames = 0
        var decodedFrames = 0

        while (!outputDone) {
            currentCoroutineContext().ensureActive()
            var queuedInputs = 0
            while (!inputDone && queuedInputs < MAX_INPUT_BATCH) {
                val inIndex = codec.dequeueInputBuffer(if (queuedInputs == 0) INPUT_DEQUEUE_US else 0L)
                if (inIndex < 0) break
                val inputBuffer = codec.getInputBuffer(inIndex)
                    ?: throw IllegalStateException("MediaCodec returned a null input buffer")
                val sampleSize = extractor.readSampleData(inputBuffer, 0)
                if (sampleSize < 0) {
                    codec.queueInputBuffer(
                        inIndex,
                        0,
                        0,
                        0L,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    inputDone = true
                } else {
                    val sampleTimeUs = extractor.sampleTime
                    codec.queueInputBuffer(inIndex, 0, sampleSize, sampleTimeUs, 0)
                    extractor.advance()
                }
                queuedInputs++
            }

            val outIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    stallLoops = 0
                    val flags = bufferInfo.flags
                    val endOfStream = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val isCodecConfig = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val ptsUs = bufferInfo.presentationTimeUs
                    val isFrame = !isCodecConfig && (!endOfStream || bufferInfo.size > 0)
                    if (isFrame) decodedFrames++
                    if (isFrame && stridePolicy.shouldProcess(ptsUs)) {
                        codec.releaseOutputBuffer(outIndex, true)
                        if (!egl.awaitFrame()) {
                            throw IllegalStateException(
                                "Timed out waiting for decoded frame at ptsUs=$ptsUs",
                            )
                        }
                        val proxy = egl.renderProxy()
                        val detections = engine.detectAndTrack(
                            ptsUs = ptsUs,
                            proxyRgba = proxy,
                            srcW = metadata.uprightWidth,
                            srcH = metadata.uprightHeight,
                            confThresh = config.detectionConfThreshold,
                            cropExtractor = { box -> egl.renderReidCrop(box) },
                        )
                        stridePolicy.observeDetections(
                            detections = detections,
                            srcW = metadata.uprightWidth,
                            srcH = metadata.uprightHeight,
                        )
                        analyzedFrames++
                        if (ptsUs > lastWrittenPtsUs) {
                            writer.writeFrame(FrameDetections(ptsUs, detections))
                            lastWrittenPtsUs = ptsUs
                        }
                        onProgress(ptsUs.coerceAtLeast(0L), durationUs)
                    } else {
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                    if (endOfStream) outputDone = true
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    stallLoops = 0
                }
                else -> {
                    if (inputDone) {
                        stallLoops++
                        if (stallLoops > MAX_STALL_LOOPS) {
                            throw IllegalStateException(
                                "MediaCodec stalled waiting for end of stream",
                            )
                        }
                    }
                }
            }
        }
        val elapsedMs = (SystemClock.elapsedRealtime() - startWallMs).coerceAtLeast(1L)
        val rtFactor = if (durationUs > 0L) (durationUs / 1000.0) / elapsedMs.toDouble() else 0.0
        Log.i(
            TAG,
            "Pass 1 complete: analyzed=$analyzedFrames/$decodedFrames frames, " +
                "proxy=${engine.inputSize}px, wall=${elapsedMs}ms (${String.format(java.util.Locale.US, "%.2fx", rtFactor)} RT)",
        )
    }

    private fun configureForOfflineDecode(
        codec: MediaCodec,
        format: MediaFormat,
        surface: android.view.Surface,
    ) {
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        try {
            codec.configure(format, surface, null, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "Codec rejected max KEY_OPERATING_RATE; retrying with 120 fps hint", t)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            try {
                codec.configure(format, surface, null, 0)
            } catch (_: Throwable) {
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, 30)
                codec.configure(format, surface, null, 0)
            }
        }
    }

    private companion object {
        const val TAG = "Pass1ProxyAnalyzer"
        const val INPUT_DEQUEUE_US = 2_000L
        const val DEQUEUE_TIMEOUT_US = 5_000L
        const val MAX_INPUT_BATCH = 4
        const val MAX_STALL_LOOPS = 500

        fun findVideoTrackIndex(extractor: MediaExtractor): Int {
            for (trackIndex in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(trackIndex).getString(MediaFormat.KEY_MIME)
                    ?: continue
                if (mime.startsWith("video/")) return trackIndex
            }
            return -1
        }
    }
}
