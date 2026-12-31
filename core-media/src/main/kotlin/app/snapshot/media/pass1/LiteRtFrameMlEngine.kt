package app.snapshot.media.pass1

import android.content.Context
import app.snapshot.ml.ModelStore
import app.snapshot.ml.OnlineAssocTracker
import app.snapshot.ml.OsNetEmbedder
import app.snapshot.ml.YoloDetector
import app.snapshot.model.BoxPx
import app.snapshot.model.Detection
import app.snapshot.model.EmbeddingTriplet
import app.snapshot.model.PtsUs
import java.nio.ByteBuffer

/**
 * Concrete Pass-1 [FrameMlEngine] wiring [ModelStore], [YoloDetector], optional [OsNetEmbedder],
 * and [OnlineAssocTracker].
 *
 * Uses [OsNetEmbedder.embedSingleFromRgba128x256] sequentially for upper/head/full crops so
 * [EglProxySurface]'s single reusable `128x256` RGBA FBO readback buffer never aliases across
 * crops and performs zero intermediate copies.
 *
 * Closing this engine closes both interpreters, GPU delegates, and the owning [ModelStore] so
 * native ML memory is released before Pass 3 begins.
 */
class LiteRtFrameMlEngine(
    context: Context,
    yoloAssetName: String = ModelStore.ASSET_YOLO_DETECTOR,
    osnetAssetName: String = ModelStore.ASSET_OSNET_EMBEDDER,
    preferGpu: Boolean = true,
) : FrameMlEngine {

    private val modelStore = ModelStore(context.applicationContext)
    private val detector: YoloDetector
    private val embedder: OsNetEmbedder?
    private val tracker = OnlineAssocTracker()

    private val lastEmbedPtsByTrack = HashMap<Int, Long>()
    private val embedCountByTrack = HashMap<Int, Int>()
    private var closed = false

    init {
        var createdDetector: YoloDetector? = null
        var createdEmbedder: OsNetEmbedder? = null
        try {
            createdDetector = YoloDetector(
                modelStore = modelStore,
                assetName = yoloAssetName,
                requestedInputSize = YoloDetector.AUTO_INPUT_SIZE,
                preferGpu = preferGpu,
            )
            createdEmbedder = if (modelStore.isModelAvailable(osnetAssetName)) {
                OsNetEmbedder(
                    modelStore = modelStore,
                    assetName = osnetAssetName,
                    preferGpu = preferGpu,
                )
            } else {
                null
            }
        } catch (t: Throwable) {
            try { createdEmbedder?.close() } catch (_: Exception) {}
            try { createdDetector?.close() } catch (_: Exception) {}
            try { modelStore.close() } catch (_: Exception) {}
            throw t
        }
        detector = createdDetector
        embedder = createdEmbedder
    }

    override val inputSize: Int
        get() = detector.inputSize

    override val embeddingDim: Int
        get() = embedder?.embeddingDim ?: DEFAULT_EMBEDDING_DIM

    override fun detectAndTrack(
        ptsUs: PtsUs,
        proxyRgba: ByteBuffer,
        srcW: Int,
        srcH: Int,
        confThresh: Float,
        cropExtractor: (BoxPx) -> ByteBuffer?,
    ): List<Detection> {
        check(!closed) { "LiteRtFrameMlEngine is closed" }
        val rawDetections = detector.detect(
            rgbaProxy = proxyRgba,
            srcWidth = srcW,
            srcHeight = srcH,
            confThresholdOverride = confThresh,
        )
        val tracked = tracker.update(ptsUs, rawDetections)
        val activeEmbedder = embedder ?: return tracked

        val enriched = ArrayList<Detection>(tracked.size)
        val hasCompetingTracks = tracked.size > 1
        for (det in tracked) {
            val count = embedCountByTrack[det.trackId] ?: 0
            val lastPts = lastEmbedPtsByTrack[det.trackId]
            val shouldRun = OsNetEmbedder.shouldEmbedSmart(
                trackId = det.trackId,
                ptsUs = ptsUs,
                lastEmbedPtsUs = lastPts,
                embedCount = count,
                hasCompetingTracks = hasCompetingTracks,
            )
            val triplet = if (shouldRun) {
                extractTriplet(activeEmbedder, det.box, srcW, srcH, cropExtractor)
            } else {
                null
            }
            if (triplet != null) {
                lastEmbedPtsByTrack[det.trackId] = ptsUs
                embedCountByTrack[det.trackId] = count + 1
                enriched.add(det.copy(embedding = triplet))
            } else {
                enriched.add(det)
            }
        }
        return enriched
    }

    private fun extractTriplet(
        activeEmbedder: OsNetEmbedder,
        box: BoxPx,
        srcW: Int,
        srcH: Int,
        cropExtractor: (BoxPx) -> ByteBuffer?,
    ): EmbeddingTriplet? {
        val crops = OsNetEmbedder.computeTripletCrops(box, srcW, srcH)
        // Consume each crop immediately before calling cropExtractor again (single reusable FBO buffer).
        val upperBuf = cropExtractor(crops.upper) ?: return null
        val upperVec = activeEmbedder.embedSingleFromRgba128x256(upperBuf)
        val headBuf = cropExtractor(crops.head) ?: return null
        val headVec = activeEmbedder.embedSingleFromRgba128x256(headBuf)
        val fullBuf = cropExtractor(crops.full) ?: return null
        val fullVec = activeEmbedder.embedSingleFromRgba128x256(fullBuf)
        return EmbeddingTriplet(activeEmbedder.embeddingDim, upperVec, headVec, fullVec)
    }

    override fun close() {
        if (closed) return
        closed = true
        try { embedder?.close() } catch (_: Exception) {}
        try { detector.close() } catch (_: Exception) {}
        try { modelStore.close() } catch (_: Exception) {}
        lastEmbedPtsByTrack.clear()
        embedCountByTrack.clear()
    }

    private companion object {
        const val DEFAULT_EMBEDDING_DIM = 512
    }
}
