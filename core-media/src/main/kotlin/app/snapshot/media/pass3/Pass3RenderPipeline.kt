package app.snapshot.media.pass3

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.snapshot.media.io.AtomicMediaStorePublisher
import app.snapshot.model.EdlPlan
import app.snapshot.model.EdlSegment
import app.snapshot.model.RenderPipeline
import app.snapshot.model.RenderResult
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class ClippingRange(
    val startPositionUs: Long,
    val endPositionUs: Long,
)

/**
 * Media3 Transformer Pass 3 render pipeline.
 *
 * Each [EdlSegment] becomes a clipped [MediaItem] in a single [EditedMediaItemSequence].
 * HDR inputs are tone-mapped to SDR BT.709 via OpenGL. When [EdlPlan.canDirectCopyAudio]
 * is true (no cuts), audio processors are omitted and audio is transmuxed verbatim; when
 * cuts exist (TRIM_AV), the injected [AudioProcessor] applies sample-accurate splices.
 * Output is rendered to [tempOutputFile], then atomically published to MediaStore.
 */
@OptIn(UnstableApi::class)
class Pass3RenderPipeline(
    private val context: Context,
    private val videoEffectFactory: (EdlPlan) -> Effect,
    private val audioProcessorFactory: (List<EdlSegment>) -> AudioProcessor,
) : RenderPipeline {

    override suspend fun render(
        sourceUri: String,
        edl: EdlPlan,
        tempOutputFile: File,
        publishToGallery: Boolean,
        displayName: String,
        onProgress: (fraction: Float) -> Unit,
    ): RenderResult {
        require(edl.segments.isNotEmpty()) { "EdlPlan must contain at least one segment" }
        val startWallMs = SystemClock.elapsedRealtime()
        val clippingRanges = buildClippingRanges(edl)
        val effects = buildEffects(edl, videoEffectFactory, audioProcessorFactory)
        val editedMediaItems = clippingRanges.map { range ->
            val clippingConfiguration = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionUs(range.startPositionUs)
                .setEndPositionUs(range.endPositionUs)
                .build()
            val mediaItem = MediaItem.Builder()
                .setUri(sourceUri)
                .setClippingConfiguration(clippingConfiguration)
                .build()
            EditedMediaItem.Builder(mediaItem).build()
        }
        val sequence = EditedMediaItemSequence.Builder(editedMediaItems).build()
        val composition = buildComposition(edl, effects, listOf(sequence))

        val mainHandler = Handler(Looper.getMainLooper())
        val transformerBuilder = Transformer.Builder(context)
            .setVideoMimeType(videoMimeTypeFor(edl))
            .setLooper(mainHandler.looper)
            .experimentalSetMaxFramesInEncoder(MAX_FRAMES_IN_ENCODER)
        val audioMimeType = audioMimeTypeFor(edl)
        if (audioMimeType != null) {
            transformerBuilder.setAudioMimeType(audioMimeType)
        }
        val videoEncoderSettings = VideoEncoderSettings.Builder()
            .setBitrate(edl.outputSpec.targetBitrateBps)
            .setiFrameIntervalSeconds(edl.outputSpec.iFrameIntervalSec.toFloat())
            .build()
        transformerBuilder.setEncoderFactory(
            DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(videoEncoderSettings)
                .build(),
        )
        val transformer = transformerBuilder.build()
        tempOutputFile.parentFile?.mkdirs()

        try {
            withContext(Dispatchers.Main.immediate) {
                coroutineScope {
                    val progressJob = launch {
                        val progressHolder = ProgressHolder()
                        while (isActive) {
                            delay(PROGRESS_POLL_INTERVAL_MS)
                            val state = transformer.getProgress(progressHolder)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                onProgress((progressHolder.progress / 100f).coerceIn(0f, 1f))
                            }
                        }
                    }
                    try {
                        awaitExport(
                            transformer = transformer,
                            composition = composition,
                            outputPath = tempOutputFile.absolutePath,
                            mainHandler = mainHandler,
                        )
                    } finally {
                        progressJob.cancel()
                    }
                }
            }
            onProgress(1f)
            val encodeWallTimeMs = SystemClock.elapsedRealtime() - startWallMs
            val publishedUri = if (publishToGallery) {
                val uri = withContext(Dispatchers.IO) {
                    AtomicMediaStorePublisher.publishMp4(context, tempOutputFile, displayName)
                }
                uri.toString()
            } else {
                null
            }
            return RenderResult(
                outputFile = tempOutputFile,
                publishedUri = publishedUri,
                outputDurationUs = edl.outputDurationUs,
                encodeWallTimeMs = encodeWallTimeMs,
                usedAudioDirectCopy = edl.canDirectCopyAudio,
            )
        } catch (t: Throwable) {
            if (t is CancellationException) {
                cancelOnMain(transformer, mainHandler)
            }
            tempOutputFile.delete()
            throw t
        }
    }

    private suspend fun awaitExport(
        transformer: Transformer,
        composition: Composition,
        outputPath: String,
        mainHandler: Handler,
    ) {
        suspendCancellableCoroutine<Unit> { continuation ->
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer.removeListener(this)
                    if (continuation.isActive) continuation.resume(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    transformer.removeListener(this)
                    if (continuation.isActive) continuation.resumeWithException(exportException)
                }
            }
            transformer.addListener(listener)
            continuation.invokeOnCancellation {
                cancelOnMain(transformer, mainHandler)
            }
            try {
                transformer.start(composition, outputPath)
            } catch (t: Throwable) {
                transformer.removeListener(listener)
                if (continuation.isActive) continuation.resumeWithException(t)
            }
        }
    }

    private fun cancelOnMain(transformer: Transformer, mainHandler: Handler) {
        if (Looper.myLooper() == mainHandler.looper) {
            try {
                transformer.cancel()
            } catch (_: Exception) {
            }
        } else {
            mainHandler.post {
                try {
                    transformer.cancel()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private const val PROGRESS_POLL_INTERVAL_MS = 200L
        private const val MAX_FRAMES_IN_ENCODER = 3

        fun buildClippingRanges(edl: EdlPlan): List<ClippingRange> =
            edl.segments.map { segment ->
                ClippingRange(
                    startPositionUs = segment.inPtsUs,
                    endPositionUs = segment.outPtsUs,
                )
            }

        /**
         * Builds composition-level effects. Audio processors are omitted when audio can be
         * transmuxed verbatim so Media3 performs a direct copy; TRIM_AV attaches the splice
         * processor once for the whole composition timeline.
         */
        fun buildEffects(
            edl: EdlPlan,
            videoEffectFactory: (EdlPlan) -> Effect,
            audioProcessorFactory: (List<EdlSegment>) -> AudioProcessor,
        ): Effects {
            val audioProcessors = if (edl.canDirectCopyAudio) {
                emptyList()
            } else {
                listOf(audioProcessorFactory(edl.segments))
            }
            return Effects(audioProcessors, listOf(videoEffectFactory(edl)))
        }

        fun buildComposition(
            edl: EdlPlan,
            effects: Effects,
            sequences: List<EditedMediaItemSequence>,
        ): Composition {
            val builder = Composition.Builder(sequences)
                .setEffects(effects)
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            if (edl.canDirectCopyAudio) {
                builder.setTransmuxAudio(true)
            }
            return builder.build()
        }

        fun videoMimeTypeFor(edl: EdlPlan): String =
            if (edl.outputSpec.preferHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264

        fun audioMimeTypeFor(edl: EdlPlan): String? =
            if (edl.canDirectCopyAudio) null else MimeTypes.AUDIO_AAC
    }
}
