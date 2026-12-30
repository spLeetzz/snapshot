package app.snapshot.media.pass1

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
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
) {
    @Volatile
    private var multiplier: Float = sanitizeMultiplier(thermalStrideMultiplier)

    var thermalStrideMultiplier: Float
        get() = multiplier
        set(value) {
            multiplier = sanitizeMultiplier(value)
        }

    val minStepUs: Long get() = (BASE_STEP_US * multiplier).toLong()

    private var lastProcessedPtsUs: PtsUs = Timebase.UNSET_PTS

    fun shouldProcess(ptsUs: PtsUs): Boolean {
        if (ptsUs <= lastProcessedPtsUs) return false
        if (lastProcessedPtsUs != Timebase.UNSET_PTS && ptsUs - lastProcessedPtsUs < minStepUs) {
            return false
        }
        lastProcessedPtsUs = ptsUs
        return true
    }

    fun reset() {
        lastProcessedPtsUs = Timebase.UNSET_PTS
    }

    private companion object {
        const val BASE_STEP_US = 33_000L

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
    val stridePolicy: Pass1StridePolicy = Pass1StridePolicy(),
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
            codec.configure(format, egl.inputSurface, null, 0)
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

        while (!outputDone) {
            currentCoroutineContext().ensureActive()
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (inIndex >= 0) {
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
                }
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
    }

    private companion object {
        const val DEQUEUE_TIMEOUT_US = 10_000L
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
