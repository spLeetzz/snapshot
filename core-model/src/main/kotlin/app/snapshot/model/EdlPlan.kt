package app.snapshot.model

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
     * Evaluates the interpolated [CropKeyframe] at [outputPtsUs] in O(log N) via binary search.
     * Safe to call inside the OpenGL render thread.
     */
    fun evaluateAtOutputPtsUs(outputPtsUs: PtsUs): CropKeyframe {
        require(keyframes.isNotEmpty()) { "EdlPlan has no keyframes" }
        if (outputPtsUs <= keyframes.first().outputPtsUs) return keyframes.first()
        if (outputPtsUs >= keyframes.last().outputPtsUs) return keyframes.last()

        var lo = 0
        var hi = keyframes.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midPts = keyframes[mid].outputPtsUs
            when {
                midPts < outputPtsUs -> lo = mid + 1
                midPts > outputPtsUs -> hi = mid - 1
                else -> return keyframes[mid]
            }
        }
        // hi < lo; outputPtsUs is in (keyframes[hi], keyframes[lo])
        val a = keyframes[hi]
        val b = keyframes[lo]
        // Never interpolate across a mode change or a hard cut discontinuity (> 120ms source jump)
        val sourceGapUs = b.sourcePtsUs - a.sourcePtsUs
        if (a.mode != b.mode || sourceGapUs <= 0L || sourceGapUs > 120_000L) {
            return if (outputPtsUs - a.outputPtsUs <= b.outputPtsUs - outputPtsUs) a else b
        }
        val span = (b.outputPtsUs - a.outputPtsUs).coerceAtLeast(1L)
        val t = ((outputPtsUs - a.outputPtsUs).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
        val interpTarget = if (a.targetBox != null && b.targetBox != null) {
            BoxPx(
                x1 = a.targetBox.x1 + (b.targetBox.x1 - a.targetBox.x1) * t,
                y1 = a.targetBox.y1 + (b.targetBox.y1 - a.targetBox.y1) * t,
                x2 = a.targetBox.x2 + (b.targetBox.x2 - a.targetBox.x2) * t,
                y2 = a.targetBox.y2 + (b.targetBox.y2 - a.targetBox.y2) * t,
            )
        } else {
            a.targetBox ?: b.targetBox
        }
        return CropKeyframe(
            sourcePtsUs = a.sourcePtsUs + kotlin.math.round((b.sourcePtsUs - a.sourcePtsUs) * t).toLong(),
            outputPtsUs = outputPtsUs,
            crop = a.crop.lerpTo(b.crop, t),
            targetBox = interpTarget,
            mode = a.mode,
            blendWeight = a.blendWeight + (b.blendWeight - a.blendWeight) * t,
        )
    }

    /**
     * Evaluates the interpolated [CropKeyframe] at [sourcePtsUs] (used by live ExoPlayer preview
     * playing the raw uncut source video).
     */
    fun evaluateAtSourcePtsUs(sourcePtsUs: PtsUs): CropKeyframe {
        require(keyframes.isNotEmpty()) { "EdlPlan has no keyframes" }
        if (sourcePtsUs <= keyframes.first().sourcePtsUs) return keyframes.first()
        if (sourcePtsUs >= keyframes.last().sourcePtsUs) return keyframes.last()

        var lo = 0
        var hi = keyframes.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midPts = keyframes[mid].sourcePtsUs
            when {
                midPts < sourcePtsUs -> lo = mid + 1
                midPts > sourcePtsUs -> hi = mid - 1
                else -> return keyframes[mid]
            }
        }
        val a = keyframes[hi]
        val b = keyframes[lo]
        val span = b.sourcePtsUs - a.sourcePtsUs
        if (a.mode != b.mode || span <= 0L || span > 120_000L) {
            return if (sourcePtsUs - a.sourcePtsUs <= b.sourcePtsUs - sourcePtsUs) a else b
        }
        val t = ((sourcePtsUs - a.sourcePtsUs).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
        val interpTarget = if (a.targetBox != null && b.targetBox != null) {
            BoxPx(
                x1 = a.targetBox.x1 + (b.targetBox.x1 - a.targetBox.x1) * t,
                y1 = a.targetBox.y1 + (b.targetBox.y1 - a.targetBox.y1) * t,
                x2 = a.targetBox.x2 + (b.targetBox.x2 - a.targetBox.x2) * t,
                y2 = a.targetBox.y2 + (b.targetBox.y2 - a.targetBox.y2) * t,
            )
        } else {
            a.targetBox ?: b.targetBox
        }
        return CropKeyframe(
            sourcePtsUs = sourcePtsUs,
            outputPtsUs = a.outputPtsUs + kotlin.math.round((b.outputPtsUs - a.outputPtsUs) * t).toLong(),
            crop = a.crop.lerpTo(b.crop, t),
            targetBox = interpTarget,
            mode = a.mode,
            blendWeight = a.blendWeight + (b.blendWeight - a.blendWeight) * t,
        )
    }
}
