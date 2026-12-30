package app.snapshot.model

/**
 * Shift-left target generality: not restricted to people.
 */
enum class TrackingMode {
    /** Follow and frame the locked target instance. */
    LOCK_FOLLOW,
    /** Keep full wide frame and blur/pixelate the locked target instance (privacy/redaction). */
    INVERSE_REDACT,
}

enum class AbsentPolicy {
    /** Cut absent video AND audio intervals with sample-accurate 3ms cosine audio splices. */
    TRIM_AV,
    /** Keep audio untouched (bitstream copy) and snap crop cleanly to full wide frame when absent. */
    SNAP_WIDE_KEEP_AUDIO,
    /** Keep audio untouched (bitstream copy) and show fallback black/blur canvas when absent. */
    HOLD_FALLBACK_KEEP_AUDIO,
}

enum class FallbackBackground {
    BLACK,
    FAINT_BLUR,
}

/**
 * User-selected anchor on a specific presentation timestamp.
 * [classId] == null enables class-agnostic / tap-anything locking.
 */
data class TargetAnchor(
    val ptsUs: PtsUs,
    val box: BoxPx,
    val classId: Int? = null,
)

data class OutputSpec(
    val width: Int = 1080,
    val height: Int = 1920,
    val targetBitrateBps: Int = 12_000_000,
    val iFrameIntervalSec: Int = 2,
    val audioBitrateBps: Int = 192_000,
    val preferHevc: Boolean = false,
) {
    val aspectRatio: Float get() = width.toFloat() / height.toFloat()
}

data class PipelineConfig(
    val trackingMode: TrackingMode = TrackingMode.LOCK_FOLLOW,
    val absentPolicy: AbsentPolicy = AbsentPolicy.TRIM_AV,
    val fallbackBackground: FallbackBackground = FallbackBackground.FAINT_BLUR,
    val strictSolo: Boolean = true,
    /** Minimum width/height ratio allowed in strict solo mode (default 7.0:16 = 0.4375). */
    val strictMinAspectRatio: Float = 0.4375f,
    /** Deadband fraction of full 9:16 width above which strict solo snaps to full width (avoids micro-bars). */
    val strictDeadbandFraction: Float = 0.92f,
    /** Body padding margin around target box (0.20 = 20% each side). */
    val bodyMargin: Float = 0.20f,
    /**
     * Vertical framing offset for Reels/Shorts UI safe zone (bottom caption/nav bar).
     * Positive value shifts target upward in the output frame (0.0 = centered, 0.08 = Reels safe-zone).
     */
    val reelsSafeZoneShiftY: Float = 0.0f,
    /** Deep Re-ID combined similarity threshold (75th-percentile best gallery match). */
    val reidThreshold: Float = 0.62f,
    /** Time-domain Gaussian smoothing sigma in microseconds (default 160ms, VFR-invariant). */
    val smoothSigmaUs: Long = 160_000L,
    /** Maximum crop width change rate as fraction of source width per second (prevents pillarbox pumping). */
    val maxWidthRatePerSec: Float = 0.24f,
    /** Presence FSM hysteresis: target must persist this long to lock from ABSENT (default 0ms for instant anchor lock). */
    val acquireHoldUs: Long = 0L,
    /** Presence FSM grace period when target disappears before transitioning to ABSENT (default 100ms ~= 3f @ 30fps). */
    val graceHoldUs: Long = 100_000L,
    /** Minimum kept segment duration in microseconds (strips jarring micro-flashes < 250ms). */
    val minSegmentDurationUs: Long = 250_000L,
    /** Transition blend duration at segment boundaries in microseconds (0 = instant cut). */
    val transitionDurationUs: Long = 0L,
    /** Detection confidence floor for Pass 1. */
    val detectionConfThreshold: Float = 0.35f,
    /** Intruder confidence floor for Strict Solo exclusion. */
    val intruderConfThreshold: Float = 0.40f,
    val outputSpec: OutputSpec = OutputSpec(),
)

/**
 * Compact L2-normalized embedding triplet stored in FP16 (IEEE-754 half-precision shorts)
 * for upper body / head / full instance crops.
 */
class EmbeddingTriplet(
    val dim: Int,
    val upperFp16: ShortArray,
    val headFp16: ShortArray,
    val fullFp16: ShortArray,
) {
    init {
        require(dim > 0) { "Embedding dim must be > 0" }
        require(upperFp16.size == dim && headFp16.size == dim && fullFp16.size == dim) {
            "All triplet arrays must have size $dim"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmbeddingTriplet) return false
        return dim == other.dim &&
            upperFp16.contentEquals(other.upperFp16) &&
            headFp16.contentEquals(other.headFp16) &&
            fullFp16.contentEquals(other.fullFp16)
    }

    override fun hashCode(): Int {
        var r = dim
        r = 31 * r + upperFp16.contentHashCode()
        r = 31 * r + headFp16.contentHashCode()
        r = 31 * r + fullFp16.contentHashCode()
        return r
    }
}

data class Detection(
    val trackId: Int,
    val classId: Int,
    val box: BoxPx,
    val confidence: Float,
    val embedding: EmbeddingTriplet? = null,
)

data class FrameDetections(
    val ptsUs: PtsUs,
    val detections: List<Detection>,
)

data class VideoMetadata(
    val sourceUri: String,
    val uprightWidth: Int,
    val uprightHeight: Int,
    val durationUs: PtsUs,
    val nominalFps: Float,
    val rotationDegrees: Int,
    val hasAudio: Boolean,
    val audioSampleRate: Int,
    val audioChannelCount: Int,
    val isHdr: Boolean,
    val colorTransfer: Int,
)

data class TrackCache(
    val metadata: VideoMetadata,
    val embeddingDim: Int,
    val frames: List<FrameDetections>,
)
