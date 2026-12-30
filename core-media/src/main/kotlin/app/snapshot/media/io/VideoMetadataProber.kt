package app.snapshot.media.io

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import app.snapshot.model.PtsUs
import app.snapshot.model.Timebase
import app.snapshot.model.VideoMetadata
import java.util.Locale

/**
 * Probes container/stream metadata for Pass 1 without decoding pixels.
 * Always releases [MediaExtractor] and [MediaMetadataRetriever] in a finally block.
 */
object VideoMetadataProber {
    private const val DEFAULT_NOMINAL_FPS = 30f
    private const val COLOR_TRANSFER_UNSPECIFIED = 0

    fun probe(context: Context, sourceUri: String): VideoMetadata {
        val extractor = MediaExtractor()
        val retriever = MediaMetadataRetriever()
        try {
            configureExtractorDataSource(context, extractor, sourceUri)
            val retrieverReady = try {
                configureRetrieverDataSource(context, retriever, sourceUri)
                true
            } catch (_: Exception) {
                false
            }

            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (trackIndex in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(trackIndex)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (videoFormat == null && mime.startsWith("video/")) {
                    videoFormat = format
                } else if (audioFormat == null && mime.startsWith("audio/")) {
                    audioFormat = format
                }
            }
            val format = videoFormat
                ?: throw IllegalArgumentException("No video track found in $sourceUri")

            val rawWidth = format.getInteger(MediaFormat.KEY_WIDTH)
            val rawHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
            require(rawWidth > 0 && rawHeight > 0) {
                "Invalid video dimensions ${rawWidth}x${rawHeight} in $sourceUri"
            }

            val rotationDegrees = normalizeRotation(
                if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                    format.getInteger(MediaFormat.KEY_ROTATION)
                } else if (retrieverReady) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                        ?.toIntOrNull() ?: 0
                } else {
                    0
                }
            )
            val (uprightWidth, uprightHeight) =
                computeUprightDimensions(rawWidth, rawHeight, rotationDegrees)

            val colorTransfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else {
                COLOR_TRANSFER_UNSPECIFIED
            }
            val isHdr = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                colorTransfer == MediaFormat.COLOR_TRANSFER_HLG

            val audioFormatValue = audioFormat
            val audioSampleRate = if (
                audioFormatValue != null && audioFormatValue.containsKey(MediaFormat.KEY_SAMPLE_RATE)
            ) {
                audioFormatValue.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                0
            }
            val audioChannelCount = if (
                audioFormatValue != null && audioFormatValue.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
            ) {
                audioFormatValue.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                0
            }

            val metadataRetriever = if (retrieverReady) retriever else null
            return VideoMetadata(
                sourceUri = sourceUri,
                uprightWidth = uprightWidth,
                uprightHeight = uprightHeight,
                durationUs = readDurationUs(format, metadataRetriever),
                nominalFps = readNominalFps(format, metadataRetriever),
                rotationDegrees = rotationDegrees,
                hasAudio = audioFormatValue != null,
                audioSampleRate = audioSampleRate,
                audioChannelCount = audioChannelCount,
                isHdr = isHdr,
                colorTransfer = colorTransfer,
            )
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Pure-Kotlin rotation normalization: swaps width/height for 90 and 270 degrees.
     */
    fun computeUprightDimensions(rawW: Int, rawH: Int, rotationDegrees: Int): Pair<Int, Int> {
        require(rawW > 0) { "rawW must be > 0, got $rawW" }
        require(rawH > 0) { "rawH must be > 0, got $rawH" }
        val normalized = normalizeRotation(rotationDegrees)
        return if (normalized == 90 || normalized == 270) rawH to rawW else rawW to rawH
    }

    internal fun configureExtractorDataSource(
        context: Context,
        extractor: MediaExtractor,
        sourceUri: String,
    ) {
        val uri = Uri.parse(sourceUri)
        when (uri.scheme?.lowercase(Locale.ROOT)) {
            "content", "android.resource" -> extractor.setDataSource(context, uri, null)
            "file" -> extractor.setDataSource(uri.path ?: sourceUri)
            null, "" -> extractor.setDataSource(sourceUri)
            else -> extractor.setDataSource(context, uri, null)
        }
    }

    private fun configureRetrieverDataSource(
        context: Context,
        retriever: MediaMetadataRetriever,
        sourceUri: String,
    ) {
        val uri = Uri.parse(sourceUri)
        when (uri.scheme?.lowercase(Locale.ROOT)) {
            "content", "android.resource" -> retriever.setDataSource(context, uri)
            "file" -> retriever.setDataSource(uri.path ?: sourceUri)
            null, "" -> retriever.setDataSource(sourceUri)
            else -> retriever.setDataSource(context, uri)
        }
    }

    private fun readDurationUs(format: MediaFormat, retriever: MediaMetadataRetriever?): PtsUs {
        if (format.containsKey(MediaFormat.KEY_DURATION)) {
            val durationUs = format.getLong(MediaFormat.KEY_DURATION)
            if (durationUs > 0L) return durationUs
        }
        val durationMs = retriever
            ?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()
            ?: 0L
        return Timebase.msToUs(durationMs.coerceAtLeast(0L))
    }

    private fun readNominalFps(format: MediaFormat, retriever: MediaMetadataRetriever?): Float {
        if (format.containsKey(MediaFormat.KEY_FRAME_RATE_FLOAT)) {
            val fps = format.getFloat(MediaFormat.KEY_FRAME_RATE_FLOAT)
            if (fps > 0f && fps.isFinite()) return fps
        }
        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            val fps = format.getInteger(MediaFormat.KEY_FRAME_RATE)
            if (fps > 0) return fps.toFloat()
        }
        val captureFps = retriever
            ?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
            ?.toFloatOrNull()
        if (captureFps != null && captureFps > 0f && captureFps.isFinite()) return captureFps
        return DEFAULT_NOMINAL_FPS
    }

    private fun normalizeRotation(rotationDegrees: Int): Int =
        ((rotationDegrees % 360) + 360) % 360
}
