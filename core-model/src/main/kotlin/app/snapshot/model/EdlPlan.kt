package app.snapshot.model

import kotlin.math.abs

enum class FrameRenderMode {
    /** Crop & follow target according to [CropKeyframe.crop]. */
    LOCKED_CROP,
    /** Display full source frame (e.g. SNAP_WIDE_KEEP_AUDIO during absence). */
    FULL_FRAME,
    /** Display fallback black or faint-blur frame (HOLD_FALLBACK_KEEP_AUDIO). */
    FALLBACK_HOLD,
    /** Display full source frame with target box redacted/blurred (INVERSE_REDACT). */
    REDACT_TARGET,
}

/**
 * Contiguous kept source interval [inPtsUs, outPtsUs) mapped onto output timeline at [outOffsetUs].
 */
data class EdlSegment(
    val inPtsUs: PtsUs,
    val outPtsUs: PtsUs,
    val outOffsetUs: PtsUs,
) {
    init {
        require(inPtsUs >= 0L) { "inPtsUs must be >= 0" }
        require(outPtsUs > inPtsUs) { "outPtsUs ($outPtsUs) must be > inPtsUs ($inPtsUs)" }
        require(outOffsetUs >= 0L) { "outOffsetUs must be >= 0" }
    }

    val durationUs: Long get() = outPtsUs - inPtsUs
    val outEndPtsUs: PtsUs get() = outOffsetUs + durationUs

    fun mapSourceToOutputPtsUs(sourcePtsUs: PtsUs): PtsUs = outOffsetUs + (sourcePtsUs - inPtsUs)
    fun mapOutputToSourcePtsUs(outputPtsUs: PtsUs): PtsUs = inPtsUs + (outputPtsUs - outOffsetUs)
}

/**
 * Time-indexed crop + render state keyed strictly in source [ptsUs] (and rebased [outputPtsUs]).
 */
data class CropKeyframe(
    val sourcePtsUs: PtsUs,
    val outputPtsUs: PtsUs,
    val crop: CropRectPx,
    val targetBox: BoxPx?,
    val mode: FrameRenderMode,
    /** 0..1 blend weight for optional transitions. */
    val blendWeight: Float = 1f,
)

/**
 * Reusable mutable sample struct for zero-allocation OpenGL render thread evaluation.
 * Pre-allocate one instance per GL thread and pass to [EdlPlan.evaluateOutputInto] / [EdlPlan.evaluateSourceInto].
 */
class MutableKeyframeSample {
    var sourcePtsUs: PtsUs = 0L
    var outputPtsUs: PtsUs = 0L
    var cropCx: Float = 0f
    var cropCy: Float = 0f
    var cropCw: Float = 0f
    var cropCh: Float = 0f
    var hasTargetBox: Boolean = false
    var targetX1: Float = 0f
    var targetY1: Float = 0f
    var targetX2: Float = 0f
    var targetY2: Float = 0f
    var mode: FrameRenderMode = FrameRenderMode.FULL_FRAME
    var blendWeight: Float = 1f

    internal fun copyFrom(kf: CropKeyframe) {
        sourcePtsUs = kf.sourcePtsUs
        outputPtsUs = kf.outputPtsUs
        cropCx = kf.crop.cx
        cropCy = kf.crop.cy
        cropCw = kf.crop.cw
        cropCh = kf.crop.ch
        val tb = kf.targetBox
        if (tb != null) {
            hasTargetBox = true
            targetX1 = tb.x1
            targetY1 = tb.y1
            targetX2 = tb.x2
            targetY2 = tb.y2
        } else {
            hasTargetBox = false
            targetX1 = 0f
            targetY1 = 0f
            targetX2 = 0f
            targetY2 = 0f
        }
        mode = kf.mode
        blendWeight = kf.blendWeight
    }
}

enum class AnomalyKind {
    TARGET_LEFT_FRAME,
    LOW_CONFIDENCE_RELINK,
    NEARBY_CROSSOVER,
}

/**
 * Surfaced as 1-tap QA chips under the scrubber so creators can verify tricky moments in 5 seconds.
 */
data class ConfidenceAnomaly(
    val ptsUs: PtsUs,
    val kind: AnomalyKind,
    val label: String,
    val confidence: Float,
)

/**
 * Immutable output of Pass 2. Consumed identically by ExoPlayer live preview and Media3 Pass 3 export.
 */
data class EdlPlan(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val sourceDurationUs: PtsUs,
    val outputDurationUs: PtsUs,
    val outputSpec: OutputSpec,
    val absentPolicy: AbsentPolicy,
    val fallbackBackground: FallbackBackground,
    val trackingMode: TrackingMode,
    val segments: List<EdlSegment>,
    val keyframes: List<CropKeyframe>,
    val anomalies: List<ConfidenceAnomaly>,
) {
    /** True when Pass 3 can transmux audio verbatim without re-encoding (-c:a copy). */
    val canDirectCopyAudio: Boolean
        get() = absentPolicy != AbsentPolicy.TRIM_AV

    /**
     * Zero-allocation O(log N) evaluation at [outputPtsUs] for the OpenGL render thread.
     * Detects true EDL cut discontinuities via `(sourceDelta - outputDelta)` rather than fixed frame intervals,
     * so VFR and thermal-strided streams stay exact without ever smearing across hard cuts.
     */
    fun evaluateOutputInto(outputPtsUs: PtsUs, out: MutableKeyframeSample) {
        require(keyframes.isNotEmpty()) { "EdlPlan has no keyframes" }
        val first = keyframes.first()
        if (outputPtsUs <= first.outputPtsUs) {
            out.copyFrom(first)
            return
        }
        val last = keyframes.last()
        if (outputPtsUs >= last.outputPtsUs) {
            out.copyFrom(last)
            return
        }

        var lo = 0
        var hi = keyframes.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midPts = keyframes[mid].outputPtsUs
            when {
                midPts < outputPtsUs -> lo = mid + 1
                midPts > outputPtsUs -> hi = mid - 1
                else -> {
                    out.copyFrom(keyframes[mid])
                    return
                }
            }
        }
        val a = keyframes[hi]
        val b = keyframes[lo]
        val sourceGapUs = b.sourcePtsUs - a.sourcePtsUs
        val outputGapUs = b.outputPtsUs - a.outputPtsUs
        val isCutDiscontinuity = abs(sourceGapUs - outputGapUs) > CUT_DISCONTINUITY_TOL_US
        if (a.mode != b.mode || sourceGapUs <= 0L || outputGapUs <= 0L || isCutDiscontinuity) {
            out.copyFrom(if (outputPtsUs - a.outputPtsUs <= b.outputPtsUs - outputPtsUs) a else b)
            return
        }

        val t = ((outputPtsUs - a.outputPtsUs).toDouble() / outputGapUs.toDouble()).coerceIn(0.0, 1.0)
        val tf = t.toFloat()
        out.sourcePtsUs = a.sourcePtsUs + kotlin.math.round(sourceGapUs.toDouble() * t).toLong()
        out.outputPtsUs = outputPtsUs
        out.cropCx = a.crop.cx + (b.crop.cx - a.crop.cx) * tf
        out.cropCy = a.crop.cy + (b.crop.cy - a.crop.cy) * tf
        out.cropCw = a.crop.cw + (b.crop.cw - a.crop.cw) * tf
        out.cropCh = a.crop.ch + (b.crop.ch - a.crop.ch) * tf
        val ta = a.targetBox
        val tb = b.targetBox
        if (ta != null && tb != null) {
            out.hasTargetBox = true
            out.targetX1 = ta.x1 + (tb.x1 - ta.x1) * tf
            out.targetY1 = ta.y1 + (tb.y1 - ta.y1) * tf
            out.targetX2 = ta.x2 + (tb.x2 - ta.x2) * tf
            out.targetY2 = ta.y2 + (tb.y2 - ta.y2) * tf
        } else {
            val single = ta ?: tb
            if (single != null) {
                out.hasTargetBox = true
                out.targetX1 = single.x1
                out.targetY1 = single.y1
                out.targetX2 = single.x2
                out.targetY2 = single.y2
            } else {
                out.hasTargetBox = false
            }
        }
        out.mode = a.mode
        out.blendWeight = a.blendWeight + (b.blendWeight - a.blendWeight) * tf
    }

    /**
     * Zero-allocation O(log N) evaluation at [sourcePtsUs] (used by live ExoPlayer preview
     * playing the raw uncut source video).
     */
    fun evaluateSourceInto(sourcePtsUs: PtsUs, out: MutableKeyframeSample) {
        require(keyframes.isNotEmpty()) { "EdlPlan has no keyframes" }
        val first = keyframes.first()
        if (sourcePtsUs <= first.sourcePtsUs) {
            out.copyFrom(first)
            return
        }
        val last = keyframes.last()
        if (sourcePtsUs >= last.sourcePtsUs) {
            out.copyFrom(last)
            return
        }

        var lo = 0
        var hi = keyframes.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midPts = keyframes[mid].sourcePtsUs
            when {
                midPts < sourcePtsUs -> lo = mid + 1
                midPts > sourcePtsUs -> hi = mid - 1
                else -> {
                    out.copyFrom(keyframes[mid])
                    return
                }
            }
        }
        val a = keyframes[hi]
        val b = keyframes[lo]
        val sourceGapUs = b.sourcePtsUs - a.sourcePtsUs
        val outputGapUs = b.outputPtsUs - a.outputPtsUs
        val isCutDiscontinuity = abs(sourceGapUs - outputGapUs) > CUT_DISCONTINUITY_TOL_US
        if (a.mode != b.mode || sourceGapUs <= 0L || isCutDiscontinuity) {
            out.copyFrom(if (sourcePtsUs - a.sourcePtsUs <= b.sourcePtsUs - sourcePtsUs) a else b)
            return
        }

        val t = ((sourcePtsUs - a.sourcePtsUs).toDouble() / sourceGapUs.toDouble()).coerceIn(0.0, 1.0)
        val tf = t.toFloat()
        out.sourcePtsUs = sourcePtsUs
        out.outputPtsUs = a.outputPtsUs + kotlin.math.round(outputGapUs.toDouble() * t).toLong()
        out.cropCx = a.crop.cx + (b.crop.cx - a.crop.cx) * tf
        out.cropCy = a.crop.cy + (b.crop.cy - a.crop.cy) * tf
        out.cropCw = a.crop.cw + (b.crop.cw - a.crop.cw) * tf
        out.cropCh = a.crop.ch + (b.crop.ch - a.crop.ch) * tf
        val ta = a.targetBox
        val tb = b.targetBox
        if (ta != null && tb != null) {
            out.hasTargetBox = true
            out.targetX1 = ta.x1 + (tb.x1 - ta.x1) * tf
            out.targetY1 = ta.y1 + (tb.y1 - ta.y1) * tf
            out.targetX2 = ta.x2 + (tb.x2 - ta.x2) * tf
            out.targetY2 = ta.y2 + (tb.y2 - ta.y2) * tf
        } else {
            val single = ta ?: tb
            if (single != null) {
                out.hasTargetBox = true
                out.targetX1 = single.x1
                out.targetY1 = single.y1
                out.targetX2 = single.x2
                out.targetY2 = single.y2
            } else {
                out.hasTargetBox = false
            }
        }
        out.mode = a.mode
        out.blendWeight = a.blendWeight + (b.blendWeight - a.blendWeight) * tf
    }

    /** Convenience allocating wrapper (for tests & UI overlays, not GL hot loops). */
    fun evaluateAtOutputPtsUs(outputPtsUs: PtsUs): CropKeyframe {
        val sample = MutableKeyframeSample()
        evaluateOutputInto(outputPtsUs, sample)
        return sample.toKeyframe()
    }

    /** Convenience allocating wrapper (for tests & UI overlays, not GL hot loops). */
    fun evaluateAtSourcePtsUs(sourcePtsUs: PtsUs): CropKeyframe {
        val sample = MutableKeyframeSample()
        evaluateSourceInto(sourcePtsUs, sample)
        return sample.toKeyframe()
    }

    private fun MutableKeyframeSample.toKeyframe(): CropKeyframe = CropKeyframe(
        sourcePtsUs = sourcePtsUs,
        outputPtsUs = outputPtsUs,
        crop = CropRectPx(cropCx, cropCy, cropCw, cropCh),
        targetBox = if (hasTargetBox) BoxPx(targetX1, targetY1, targetX2, targetY2) else null,
        mode = mode,
        blendWeight = blendWeight,
    )

    companion object {
        /** Any mismatch > 5ms between source delta and output delta indicates an EDL cut boundary. */
        private const val CUT_DISCONTINUITY_TOL_US: Long = 5_000L
    }
}
