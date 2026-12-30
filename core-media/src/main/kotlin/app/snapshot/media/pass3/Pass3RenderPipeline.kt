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
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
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
        val videoEffects: List<Effect> = listOf(videoEffectFactory(edl))
        val audioProcessors: List<AudioProcessor> =
            if (edl.canDirectCopyAudio) emptyList() else listOf(audioProcessorFactory(edl.segments))
        val effects = Effects(audioProcessors, videoEffects)
        val editedMediaItems = clippingRanges.map { range ->
            val clippingConfiguration = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionUs(range.startPositionUs)
                .setEndPositionUs(range.endPositionUs)
                .build()
            val mediaItem = MediaItem.Builder()
                .setUri(sourceUri)
                .setClippingConfiguration(clippingConfiguration)
                .build()
            EditedMediaItem.Builder(mediaItem)
                .setEffects(effects)
                .build()
        }
        val sequence = EditedMediaItemSequence(editedMediaItems)
        val compositionBuilder = Composition.Builder(listOf(sequence))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
        if (edl.canDirectCopyAudio) {
            compositionBuilder.setTransmuxAudio(true)
        }
        val composition = compositionBuilder.build()

        val mainHandler = Handler(Looper.getMainLooper())
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(
                if (edl.outputSpec.preferHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264,
            )
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setLooper(mainHandler.looper)
            .build()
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
                tempOutputFile.delete()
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

        fun buildClippingRanges(edl: EdlPlan): List<ClippingRange> =
            edl.segments.map { segment ->
                ClippingRange(
                    startPositionUs = segment.inPtsUs,
                    endPositionUs = segment.outPtsUs,
                )
            }
    }
}
