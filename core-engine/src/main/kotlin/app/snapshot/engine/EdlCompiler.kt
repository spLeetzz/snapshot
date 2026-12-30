package app.snapshot.engine

import app.snapshot.model.AbsentPolicy
import app.snapshot.model.CropKeyframe
import app.snapshot.model.CropRectPx
import app.snapshot.model.Detection
import app.snapshot.model.EdlPlan
import app.snapshot.model.EdlPlanner
import app.snapshot.model.EdlSegment
import app.snapshot.model.FrameRenderMode
import app.snapshot.model.PipelineConfig
import app.snapshot.model.PresenceEvaluator
import app.snapshot.model.PresenceTimeline
import app.snapshot.model.PtsUs
import app.snapshot.model.SolvedTrack
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TargetTrackSolver
import app.snapshot.model.TrackCache
import app.snapshot.model.TrackingMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Pass-2 immutable EDL compiler. Pure math over TrackCache + SolvedTrack + PresenceTimeline:
 * no decoding, no ML, deterministic output for identical inputs/config.
 */
class EdlCompiler(
    private val solver: TargetTrackSolver,
    private val presence: PresenceEvaluator,
    private val planner: TrajectoryPlanner = TrajectoryPlanner(),
) : EdlPlanner {

    override fun plan(
        cache: TrackCache,
        anchors: List<TargetAnchor>,
        config: PipelineConfig,
    ): EdlPlan {
        val solved = solver.solve(cache, anchors, config)
        val timeline = presence.evaluate(solved, config)
        val meta = cache.metadata
        val srcW = meta.uprightWidth
        val srcH = meta.uprightHeight
        require(srcW > 0 && srcH > 0) { "Invalid source dimensions ${srcW}x$srcH" }
        val frameCount = solved.ptsUs.size
        require(
            timeline.ptsUs.size == frameCount &&
                timeline.keepMask.size == frameCount &&
                timeline.heldBoxes.size == frameCount,
        ) {
            "PresenceTimeline must align 1:1 with SolvedTrack"
        }

        val ptsUs = solved.ptsUs
        val srcWf = srcW.toFloat()
        val srcHf = srcH.toFloat()
        val fullCrop = CropRectPx(srcWf * 0.5f, srcHf * 0.5f, srcWf, srcHf)
        val targetAr = config.outputSpec.aspectRatio
        val medianDeltaUs = medianFrameDeltaUs(ptsUs, meta.nominalFps)
        val safeDurationUs = max(meta.durationUs, fallbackDurationUs(ptsUs, medianDeltaUs))
        val sourceDurationUs = safeDurationUs

        val segments = ArrayList<EdlSegment>()
        val keyframes = ArrayList<CropKeyframe>(frameCount.coerceAtLeast(1))

        when (config.absentPolicy) {
            AbsentPolicy.TRIM_AV -> compileTrimAv(
                cache = cache,
                solved = solved,
                timeline = timeline,
                config = config,
                ptsUs = ptsUs,
                srcW = srcW,
                srcH = srcH,
                targetAr = targetAr,
                fullCrop = fullCrop,
                durationUs = safeDurationUs,
                medianDeltaUs = medianDeltaUs,
                segments = segments,
                keyframes = keyframes,
            )

            AbsentPolicy.SNAP_WIDE_KEEP_AUDIO,
            AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO -> compileKeepAudio(
                cache = cache,
                solved = solved,
                timeline = timeline,
                config = config,
                ptsUs = ptsUs,
                srcW = srcW,
                srcH = srcH,
                targetAr = targetAr,
                fullCrop = fullCrop,
                durationUs = safeDurationUs,
                segments = segments,
                keyframes = keyframes,
            )
        }

        val outputDurationUs = segments.last().outEndPtsUs
        return EdlPlan(
            sourceWidth = srcW,
            sourceHeight = srcH,
            sourceDurationUs = sourceDurationUs,
            outputDurationUs = outputDurationUs,
            outputSpec = config.outputSpec,
            absentPolicy = config.absentPolicy,
            fallbackBackground = config.fallbackBackground,
            trackingMode = config.trackingMode,
            segments = segments,
            keyframes = keyframes,
            anomalies = solved.anomalies,
        )
    }

    private fun compileTrimAv(
        cache: TrackCache,
        solved: SolvedTrack,
        timeline: PresenceTimeline,
        config: PipelineConfig,
        ptsUs: LongArray,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        fullCrop: CropRectPx,
        durationUs: Long,
        medianDeltaUs: Long,
        segments: MutableList<EdlSegment>,
        keyframes: MutableList<CropKeyframe>,
    ) {
        val frameCount = ptsUs.size
        var outOffsetUs = 0L
        var lastOutputPtsUs = Long.MIN_VALUE
        var i = 0
        while (i < frameCount) {
            if (!timeline.keepMask[i] || ptsUs[i] >= durationUs) {
                i++
                continue
            }
            val start = i
            while (i < frameCount && timeline.keepMask[i] && ptsUs[i] < durationUs) {
                i++
            }
            val endExclusive = i
            val inPtsUs = ptsUs[start].coerceAtLeast(0L)
            val lastFramePtsUs = ptsUs[endExclusive - 1]
            val nextPtsUs = if (endExclusive < frameCount) {
                ptsUs[endExclusive]
            } else {
                lastFramePtsUs + medianDeltaUs
            }
            val maxTailPtsUs = lastFramePtsUs + 2L * medianDeltaUs
            var outPtsUs = minOf(nextPtsUs, maxTailPtsUs, durationUs)
            if (outPtsUs <= lastFramePtsUs) {
                outPtsUs = min(durationUs, lastFramePtsUs + max(1L, medianDeltaUs))
            }
            if (outPtsUs <= inPtsUs) {
                outPtsUs = min(durationUs, inPtsUs + max(1L, medianDeltaUs))
            }
            val segment = EdlSegment(inPtsUs, outPtsUs, outOffsetUs)
            val planned = planRun(
                start = start,
                endExclusive = endExclusive,
                ptsUs = ptsUs,
                timeline = timeline,
                solved = solved,
                cache = cache,
                srcW = srcW,
                srcH = srcH,
                targetAr = targetAr,
                config = config,
            )
            for (k in 0 until (endExclusive - start)) {
                val idx = start + k
                var outputPtsUs = segment.mapSourceToOutputPtsUs(ptsUs[idx])
                if (outputPtsUs <= lastOutputPtsUs) {
                    outputPtsUs = lastOutputPtsUs + 1L
                }
                lastOutputPtsUs = outputPtsUs
                keyframes.add(
                    lockedKeyframe(
                        sourcePtsUs = ptsUs[idx],
                        outputPtsUs = outputPtsUs,
                        planned = planned[k],
                        fullCrop = fullCrop,
                        trackingMode = config.trackingMode,
                    ),
                )
            }
            segments.add(segment)
            outOffsetUs += segment.durationUs
        }

        if (segments.isEmpty()) {
            segments.add(EdlSegment(0L, durationUs, 0L))
            keyframes.add(
                CropKeyframe(
                    sourcePtsUs = 0L,
                    outputPtsUs = 0L,
                    crop = fullCrop,
                    targetBox = null,
                    mode = FrameRenderMode.FULL_FRAME,
                ),
            )
        }
    }

    private fun compileKeepAudio(
        cache: TrackCache,
        solved: SolvedTrack,
        timeline: PresenceTimeline,
        config: PipelineConfig,
        ptsUs: LongArray,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        fullCrop: CropRectPx,
        durationUs: Long,
        segments: MutableList<EdlSegment>,
        keyframes: MutableList<CropKeyframe>,
    ) {
        segments.add(EdlSegment(0L, durationUs, 0L))
        val frameCount = ptsUs.size
        if (frameCount == 0) {
            val mode = if (config.absentPolicy == AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO) {
                FrameRenderMode.FALLBACK_HOLD
            } else {
                FrameRenderMode.FULL_FRAME
            }
            keyframes.add(
                CropKeyframe(
                    sourcePtsUs = 0L,
                    outputPtsUs = 0L,
                    crop = fullCrop,
                    targetBox = null,
                    mode = mode,
                ),
            )
            return
        }

        val plannedByIndex = arrayOfNulls<PlannedCrop>(frameCount)
        var i = 0
        while (i < frameCount) {
            if (!timeline.keepMask[i]) {
                i++
                continue
            }
            val start = i
            while (i < frameCount && timeline.keepMask[i]) {
                i++
            }
            val planned = planRun(
                start = start,
                endExclusive = i,
                ptsUs = ptsUs,
                timeline = timeline,
                solved = solved,
                cache = cache,
                srcW = srcW,
                srcH = srcH,
                targetAr = targetAr,
                config = config,
            )
            for (k in planned.indices) {
                plannedByIndex[start + k] = planned[k]
            }
        }

        var lastOutputPtsUs = Long.MIN_VALUE
        for (idx in 0 until frameCount) {
            val sourcePtsUs = ptsUs[idx]
            var outputPtsUs = sourcePtsUs
            if (outputPtsUs <= lastOutputPtsUs) {
                outputPtsUs = lastOutputPtsUs + 1L
            }
            lastOutputPtsUs = outputPtsUs
            val keyframe = if (timeline.keepMask[idx]) {
                lockedKeyframe(
                    sourcePtsUs = sourcePtsUs,
                    outputPtsUs = outputPtsUs,
                    planned = plannedByIndex[idx],
                    fullCrop = fullCrop,
                    trackingMode = config.trackingMode,
                )
            } else {
                val mode = if (config.absentPolicy == AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO) {
                    FrameRenderMode.FALLBACK_HOLD
                } else {
                    FrameRenderMode.FULL_FRAME
                }
                CropKeyframe(
                    sourcePtsUs = sourcePtsUs,
                    outputPtsUs = outputPtsUs,
                    crop = fullCrop,
                    targetBox = null,
                    mode = mode,
                )
            }
            keyframes.add(keyframe)
        }
    }

    private fun planRun(
        start: Int,
        endExclusive: Int,
        ptsUs: LongArray,
        timeline: PresenceTimeline,
        solved: SolvedTrack,
        cache: TrackCache,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        config: PipelineConfig,
    ): List<PlannedCrop?> {
        val len = endExclusive - start
        val segPts = LongArray(len) { ptsUs[start + it] }
        val segBoxes = List(len) { offset ->
            val idx = start + offset
            timeline.heldBoxes[idx] ?: solved.boxes[idx]
        }
        val segDetections = List(len) { offset ->
            val idx = start + offset
            cache.frames.getOrNull(idx)?.detections ?: emptyList<Detection>()
        }
        return planner.planSegment(
            ptsUs = segPts,
            boxes = segBoxes,
            detectionsPerFrame = segDetections,
            srcW = srcW,
            srcH = srcH,
            targetAr = targetAr,
            config = config,
        )
    }

    private fun lockedKeyframe(
        sourcePtsUs: PtsUs,
        outputPtsUs: PtsUs,
        planned: PlannedCrop?,
        fullCrop: CropRectPx,
        trackingMode: TrackingMode,
    ): CropKeyframe {
        if (planned == null) {
            return CropKeyframe(
                sourcePtsUs = sourcePtsUs,
                outputPtsUs = outputPtsUs,
                crop = fullCrop,
                targetBox = null,
                mode = FrameRenderMode.FULL_FRAME,
            )
        }
        return when (trackingMode) {
            TrackingMode.INVERSE_REDACT -> CropKeyframe(
                sourcePtsUs = sourcePtsUs,
                outputPtsUs = outputPtsUs,
                crop = fullCrop,
                targetBox = planned.targetBox,
                mode = FrameRenderMode.REDACT_TARGET,
            )

            TrackingMode.LOCK_FOLLOW -> CropKeyframe(
                sourcePtsUs = sourcePtsUs,
                outputPtsUs = outputPtsUs,
                crop = planned.crop,
                targetBox = planned.targetBox,
                mode = FrameRenderMode.LOCKED_CROP,
            )
        }
    }

    private fun medianFrameDeltaUs(ptsUs: LongArray, nominalFps: Float): Long {
        if (ptsUs.size >= 2) {
            val deltas = LongArray(ptsUs.size - 1) { ptsUs[it + 1] - ptsUs[it] }
            deltas.sort()
            val n = deltas.size
            val median = if (n % 2 == 1) {
                deltas[n / 2]
            } else {
                (deltas[n / 2 - 1] + deltas[n / 2]) / 2L
            }
            if (median > 0L) return median
        }
        val fallback = if (nominalFps > 0f) {
            round(1_000_000.0 / nominalFps.toDouble()).toLong()
        } else {
            33_333L
        }
        return max(1L, fallback)
    }

    private fun fallbackDurationUs(ptsUs: LongArray, medianDeltaUs: Long): Long {
        if (ptsUs.isEmpty()) return max(1L, medianDeltaUs)
        return max(1L, ptsUs.last() + medianDeltaUs)
    }
}
