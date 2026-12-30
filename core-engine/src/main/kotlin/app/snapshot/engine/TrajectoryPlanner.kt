package app.snapshot.engine

import app.snapshot.model.BoxPx
import app.snapshot.model.CropRectPx
import app.snapshot.model.Detection
import app.snapshot.model.PipelineConfig
import java.util.Arrays
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Planned crop and smoothed target box for one kept frame.
 */
data class PlannedCrop(
    val crop: CropRectPx,
    val targetBox: BoxPx,
)

/**
 * Pass-2 time-domain trajectory planner.
 *
 * Every temporal operation uses source [ptsUs] microseconds — never frame indices or fixed fps —
 * so 20–60 fps VFR phone footage produces the same smoothing response in wall-clock time.
 */
class TrajectoryPlanner(
    private val minCropHeightFraction: Float = 0.25f,
) {
    init {
        require(minCropHeightFraction > 0f) { "minCropHeightFraction must be > 0" }
    }

    /**
     * Converts a raw target box into a centered target-aspect crop with body margin and
     * optional Reels/Shorts safe-zone vertical framing shift.
     */
    fun bodyToCrop(
        box: BoxPx,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        margin: Float,
        safeZoneShiftY: Float,
        minCh: Float,
    ): CropRectPx {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive: ${srcW}x$srcH" }
        require(targetAr > 0f) { "targetAr must be > 0, got $targetAr" }
        val srcWf = srcW.toFloat()
        val srcHf = srcH.toFloat()
        val bw = box.width
        val bh = box.height
        val padW = bw * (1f + 2f * margin)
        val padH = bh * (1f + 2f * margin)
        val maxCh = min(srcHf, srcWf / targetAr)
        val ch = maxOf(padH, padW / targetAr, minCh.coerceAtLeast(0f))
            .coerceAtMost(maxCh)
            .coerceAtLeast(min(1e-3f, maxCh))
        val cw = ch * targetAr
        val halfCw = cw * 0.5f
        val cx = box.cx.coerceIn(halfCw, srcWf - halfCw)

        val halfCh = ch * 0.5f
        val safeTop = box.y1.coerceIn(0f, srcHf)
        val safeBot = max(safeTop, box.y2.coerceIn(0f, srcHf))
        val minCy = max(halfCh, safeBot - halfCh)
        val maxCy = min(srcHf - halfCh, safeTop + halfCh)
        val desiredCy = box.cy + ch * safeZoneShiftY
        val cy = if (minCy <= maxCy) {
            desiredCy.coerceIn(minCy, maxCy)
        } else {
            desiredCy.coerceIn(halfCh, srcHf - halfCh)
        }
        return CropRectPx(cx, cy, cw, ch)
    }

    /**
     * Shift-first strict solo framing:
     *  1. Filter real intruders (confidence, IoU/containment, size, vertical overlap).
     *  2. If the full target-aspect crop fits between the left/right intruder walls while
     *     still covering the target safety bounds, shift [cx] and keep full 9:16.
     *  3. Otherwise narrow only as needed (never below padded body width or strictMinAspectRatio),
     *     with a deadband snap back to full width to avoid micro-pillarboxes.
     */
    fun strictSoloCrop(
        target: BoxPx,
        others: List<Detection>,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        config: PipelineConfig,
        baseCrop: CropRectPx,
    ): CropRectPx {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive: ${srcW}x$srcH" }
        require(targetAr > 0f) { "targetAr must be > 0, got $targetAr" }
        val srcWf = srcW.toFloat()
        val maxCw = min(srcWf, baseCrop.ch * targetAr)

        val padX = target.width * config.bodyMargin
        val reqX1 = (target.x1 - padX).coerceIn(0f, srcWf)
        val reqX2 = max(reqX1, (target.x2 + padX).coerceIn(0f, srcWf))
        val reqW = reqX2 - reqX1

        val cropTop = baseCrop.y1
        val cropBot = baseCrop.y2
        val targetHeight = target.height
        var leftWall = 0f
        var rightWall = srcWf
        var intruderCount = 0
        for (detection in others) {
            if (detection.confidence < config.intruderConfThreshold) continue
            val b = detection.box
            if (BoxPx.iou(b, target) >= INTRUDER_IOU_LIMIT) continue
            if (BoxPx.containment(b, target) >= INTRUDER_CONTAINMENT_LIMIT) continue
            if (targetHeight > 0f && b.height < MIN_INTRUDER_HEIGHT_FRACTION * targetHeight) continue
            if (b.y2 <= cropTop || b.y1 >= cropBot) continue
            intruderCount++
            if (b.cx < target.cx) {
                leftWall = max(leftWall, b.x2)
            } else {
                rightWall = min(rightWall, b.x1)
            }
        }
        leftWall = leftWall.coerceIn(0f, srcWf)
        rightWall = rightWall.coerceIn(0f, srcWf)
        if (intruderCount == 0) {
            val half = maxCw * 0.5f
            val cx = baseCrop.cx.coerceIn(half, srcWf - half)
            return baseCrop.copy(cx = cx, cw = maxCw)
        }

        val halfFull = maxCw * 0.5f
        val srcLoFull = halfFull
        val srcHiFull = srcWf - halfFull
        val wallLoFull = leftWall + halfFull
        val wallHiFull = rightWall - halfFull
        val coverLoFull = reqX2 - halfFull
        val coverHiFull = reqX1 + halfFull
        val fullLo = maxOf(srcLoFull, wallLoFull, coverLoFull)
        val fullHi = minOf(srcHiFull, wallHiFull, coverHiFull)
        if (fullLo <= fullHi) {
            val cx = baseCrop.cx.coerceIn(fullLo, fullHi)
            return baseCrop.copy(cx = cx, cw = maxCw)
        }

        val minCw = min(maxCw, max(reqW, baseCrop.ch * config.strictMinAspectRatio))
        val wallSpan = (rightWall - leftWall).coerceAtLeast(0f)
        var cw = wallSpan.coerceIn(minCw, maxCw)
        if (cw >= config.strictDeadbandFraction * maxCw) {
            cw = maxCw
        }
        val cx = chooseSoloCx(baseCrop.cx, cw, srcWf, leftWall, rightWall, reqX1, reqX2)
        return baseCrop.copy(cx = cx, cw = cw)
    }

    /**
     * Plans smooth, body-safe crops for one contiguous kept segment.
     *
     * [ptsUs] and [boxes] are aligned 1:1; null boxes yield null outputs. Smoothing never crosses
     * segment boundaries because callers plan each contiguous kept segment independently.
     */
    fun planSegment(
        ptsUs: LongArray,
        boxes: List<BoxPx?>,
        detectionsPerFrame: List<List<Detection>>,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        config: PipelineConfig,
    ): List<PlannedCrop?> {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive: ${srcW}x$srcH" }
        require(targetAr > 0f) { "targetAr must be > 0, got $targetAr" }
        val n = ptsUs.size
        require(boxes.size == n) { "boxes (${boxes.size}) must align with ptsUs ($n)" }
        if (n == 0) return emptyList()
        for (i in 1 until n) {
            require(ptsUs[i] > ptsUs[i - 1]) {
                "ptsUs must be strictly increasing: ${ptsUs[i]} <= ${ptsUs[i - 1]} at $i"
            }
        }

        val validIndices = ArrayList<Int>(n)
        for (i in 0 until n) {
            if (boxes[i] != null) validIndices.add(i)
        }
        if (validIndices.isEmpty()) return List(n) { null }

        val m = validIndices.size
        val mPts = LongArray(m) { ptsUs[validIndices[it]] }
        val mBoxes = Array(m) { boxes[validIndices[it]]!! }
        val mDets = Array(m) { detectionsPerFrame.getOrNull(validIndices[it]) ?: emptyList() }
        val srcWf = srcW.toFloat()
        val srcHf = srcH.toFloat()
        val maxCh = min(srcHf, srcWf / targetAr)
        val minCh = min(maxCh, max(1e-3f, srcHf * minCropHeightFraction))

        val stabilized = medianStabilizeBoxes(mBoxes)

        val rawCx = FloatArray(m)
        val rawCy = FloatArray(m)
        val rawCw = FloatArray(m)
        val rawCh = FloatArray(m)
        for (i in 0 until m) {
            val box = stabilized[i]
            val base = bodyToCrop(
                box = box,
                srcW = srcW,
                srcH = srcH,
                targetAr = targetAr,
                margin = config.bodyMargin,
                safeZoneShiftY = config.reelsSafeZoneShiftY,
                minCh = minCh,
            )
            val crop = if (config.strictSolo) {
                strictSoloCrop(box, mDets[i], srcW, srcH, targetAr, config, base)
            } else {
                base
            }
            rawCx[i] = crop.cx
            rawCy[i] = crop.cy
            rawCw[i] = crop.cw
            rawCh[i] = crop.ch
        }

        applyEdgeClippedHeightFloor(stabilized, mPts, srcW, srcH, targetAr, rawCw, rawCh)

        val sigmaUs = config.smoothSigmaUs.toDouble()
        val sigmaCwUs = if (config.strictSolo) 2.0 * sigmaUs else sigmaUs
        val smoothedCx = gaussianSmooth(rawCx, mPts, sigmaUs)
        val smoothedCy = gaussianSmooth(rawCy, mPts, sigmaUs)
        val smoothedCh = gaussianSmooth(rawCh, mPts, sigmaUs)
        val widthRatePxPerSec = config.maxWidthRatePerSec * srcWf
        val polishSigmaUs = FINAL_POLISH_SIGMA_US.toDouble()

        val crops: Array<CropRectPx>
        if (config.strictSolo) {
            val smoothedCw = gaussianSmooth(rawCw, mPts, sigmaCwUs)
            val rateLimitedCw = rateLimitWidthBidirectional(smoothedCw, mPts, widthRatePxPerSec)

            val clampedCx = FloatArray(m)
            val clampedCy = FloatArray(m)
            val clampedCh = FloatArray(m)
            val requiredCw = FloatArray(m)
            for (i in 0 until m) {
                val smoothedCrop = CropRectPx(smoothedCx[i], smoothedCy[i], rateLimitedCw[i], smoothedCh[i])
                val clamped = clampCropToBody(
                    crop = smoothedCrop,
                    body = stabilized[i],
                    margin = config.bodyMargin,
                    srcW = srcW,
                    srcH = srcH,
                    targetAr = targetAr,
                    minCh = minCh,
                )
                clampedCx[i] = clamped.cx
                clampedCy[i] = clamped.cy
                clampedCh[i] = clamped.ch
                requiredCw[i] = clamped.cw
            }

            val widenedCw = envelopeWiden(rateLimitedCw, requiredCw, mPts, widthRatePxPerSec)
            for (i in 0 until m) {
                val needCh = widenedCw[i] / targetAr
                if (clampedCh[i] < needCh) {
                    clampedCh[i] = min(maxCh, needCh)
                }
            }

            val polishedCx = gaussianSmooth(clampedCx, mPts, polishSigmaUs)
            val polishedCy = gaussianSmooth(clampedCy, mPts, polishSigmaUs)
            val polishedCw = gaussianSmooth(widenedCw, mPts, polishSigmaUs)
            val polishedCh = gaussianSmooth(clampedCh, mPts, polishSigmaUs)

            crops = Array(m) { i ->
                val polished = CropRectPx(polishedCx[i], polishedCy[i], polishedCw[i], polishedCh[i])
                val bodyClamped = clampCropToBody(
                    crop = polished,
                    body = stabilized[i],
                    margin = config.bodyMargin,
                    srcW = srcW,
                    srcH = srcH,
                    targetAr = targetAr,
                    minCh = minCh,
                )
                val cw = min(bodyClamped.cw, min(srcWf, bodyClamped.ch * targetAr))
                val ch = bodyClamped.ch
                val halfCw = cw * 0.5f
                val halfCh = ch * 0.5f
                val cx = bodyClamped.cx.coerceIn(halfCw, srcWf - halfCw)
                val cy = bodyClamped.cy.coerceIn(halfCh, srcHf - halfCh)
                CropRectPx(cx, cy, cw, ch)
            }
        } else {
            val clampedCx = FloatArray(m)
            val clampedCy = FloatArray(m)
            val clampedCh = FloatArray(m)
            for (i in 0 until m) {
                val cw = min(srcWf, smoothedCh[i] * targetAr)
                val smoothedCrop = CropRectPx(smoothedCx[i], smoothedCy[i], cw, smoothedCh[i])
                val clamped = clampCropToBody(
                    crop = smoothedCrop,
                    body = stabilized[i],
                    margin = config.bodyMargin,
                    srcW = srcW,
                    srcH = srcH,
                    targetAr = targetAr,
                    minCh = minCh,
                )
                clampedCx[i] = clamped.cx
                clampedCy[i] = clamped.cy
                clampedCh[i] = clamped.ch
            }

            val polishedCx = gaussianSmooth(clampedCx, mPts, polishSigmaUs)
            val polishedCy = gaussianSmooth(clampedCy, mPts, polishSigmaUs)
            val polishedCh = gaussianSmooth(clampedCh, mPts, polishSigmaUs)

            crops = Array(m) { i ->
                val ch = polishedCh[i]
                val cw = min(srcWf, ch * targetAr)
                val polished = CropRectPx(polishedCx[i], polishedCy[i], cw, ch)
                val bodyClamped = clampCropToBody(
                    crop = polished,
                    body = stabilized[i],
                    margin = config.bodyMargin,
                    srcW = srcW,
                    srcH = srcH,
                    targetAr = targetAr,
                    minCh = minCh,
                )
                val finalCh = bodyClamped.ch
                val finalCw = min(srcWf, finalCh * targetAr)
                val halfCw = finalCw * 0.5f
                val halfCh = finalCh * 0.5f
                val cx = bodyClamped.cx.coerceIn(halfCw, srcWf - halfCw)
                val cy = bodyClamped.cy.coerceIn(halfCh, srcHf - halfCh)
                CropRectPx(cx, cy, finalCw, finalCh)
            }
        }

        val smoothedX1 = gaussianSmooth(FloatArray(m) { stabilized[it].x1 }, mPts, sigmaUs)
        val smoothedY1 = gaussianSmooth(FloatArray(m) { stabilized[it].y1 }, mPts, sigmaUs)
        val smoothedX2 = gaussianSmooth(FloatArray(m) { stabilized[it].x2 }, mPts, sigmaUs)
        val smoothedY2 = gaussianSmooth(FloatArray(m) { stabilized[it].y2 }, mPts, sigmaUs)
        val targetBoxes = Array(m) { i ->
            val x1 = smoothedX1[i].coerceIn(0f, srcWf)
            val y1 = smoothedY1[i].coerceIn(0f, srcHf)
            val x2 = smoothedX2[i].coerceIn(x1, srcWf)
            val y2 = smoothedY2[i].coerceIn(y1, srcHf)
            BoxPx(x1, y1, x2, y2)
        }

        val result = arrayOfNulls<PlannedCrop>(n)
        for (k in 0 until m) {
            result[validIndices[k]] = PlannedCrop(crops[k], targetBoxes[k])
        }
        return result.asList()
    }

    /**
     * Body safety clamp: guarantees the crop covers the margin-padded body bounds (within source
     * limits), widens crop height/width if needed, and shifts the crop center minimally.
     */
    fun clampCropToBody(
        crop: CropRectPx,
        body: BoxPx,
        margin: Float,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        minCh: Float,
    ): CropRectPx {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive: ${srcW}x$srcH" }
        require(targetAr > 0f) { "targetAr must be > 0, got $targetAr" }
        val srcWf = srcW.toFloat()
        val srcHf = srcH.toFloat()
        val maxCh = min(srcHf, srcWf / targetAr)
        val minChClamped = minCh.coerceIn(0f, maxCh)

        val padX = body.width * margin
        val padY = body.height * margin
        val bx1 = (body.x1 - padX).coerceIn(0f, srcWf)
        val bx2 = max(bx1, (body.x2 + padX).coerceIn(0f, srcWf))
        val by1 = (body.y1 - padY).coerceIn(0f, srcHf)
        val by2 = max(by1, (body.y2 + padY).coerceIn(0f, srcHf))
        val reqW = bx2 - bx1
        val reqH = by2 - by1

        var ch = maxOf(crop.ch, reqH, minChClamped).coerceAtMost(maxCh)
        if (ch <= 0f) ch = min(maxCh, 1e-3f)
        var cw = max(crop.cw, reqW)
        if (cw > ch * targetAr) {
            ch = min(maxCh, cw / targetAr)
        }
        val maxCw = min(srcWf, ch * targetAr)
        cw = min(cw, maxCw)
        if (cw <= 0f) cw = min(maxCw, 1e-3f)

        val halfW = cw * 0.5f
        val srcLoX = halfW
        val srcHiX = srcWf - halfW
        val covLoX = bx2 - halfW
        val covHiX = bx1 + halfW
        val cx = if (covLoX <= covHiX) {
            val lo = max(srcLoX, covLoX)
            val hi = min(srcHiX, covHiX)
            if (lo <= hi) crop.cx.coerceIn(lo, hi) else crop.cx.coerceIn(srcLoX, srcHiX)
        } else {
            ((bx1 + bx2) * 0.5f).coerceIn(srcLoX, srcHiX)
        }

        val halfH = ch * 0.5f
        val srcLoY = halfH
        val srcHiY = srcHf - halfH
        val covLoY = by2 - halfH
        val covHiY = by1 + halfH
        val cy = if (covLoY <= covHiY) {
            val lo = max(srcLoY, covLoY)
            val hi = min(srcHiY, covHiY)
            if (lo <= hi) crop.cy.coerceIn(lo, hi) else crop.cy.coerceIn(srcLoY, srcHiY)
        } else {
            ((by1 + by2) * 0.5f).coerceIn(srcLoY, srcHiY)
        }
        return CropRectPx(cx, cy, cw, ch)
    }

    /**
     * Bidirectional time-domain envelope expansion: widens [baseWidths] just enough that every
     * frame covers [requiredWidths], ramping at [maxRatePxPerSec] in both time directions so the
     * crop never shrinks below the body envelope and never snaps abruptly.
     */
    fun envelopeWiden(
        baseWidths: FloatArray,
        requiredWidths: FloatArray,
        ptsUs: LongArray,
        maxRatePxPerSec: Float,
    ): FloatArray {
        val n = baseWidths.size
        require(requiredWidths.size == n && ptsUs.size == n) {
            "envelopeWiden arrays must align: base=$n required=${requiredWidths.size} pts=${ptsUs.size}"
        }
        if (n == 0) return FloatArray(0)
        val rate = maxRatePxPerSec.coerceAtLeast(0f)
        val forward = FloatArray(n)
        forward[0] = requiredWidths[0]
        for (i in 1 until n) {
            val dtUs = (ptsUs[i] - ptsUs[i - 1]).coerceAtLeast(0L)
            val maxDelta = (rate.toDouble() * dtUs / 1_000_000.0).toFloat()
            forward[i] = max(requiredWidths[i], forward[i - 1] - maxDelta)
        }
        val widened = FloatArray(n)
        widened[n - 1] = forward[n - 1]
        for (i in n - 2 downTo 0) {
            val dtUs = (ptsUs[i + 1] - ptsUs[i]).coerceAtLeast(0L)
            val maxDelta = (rate.toDouble() * dtUs / 1_000_000.0).toFloat()
            widened[i] = max(forward[i], widened[i + 1] - maxDelta)
        }
        for (i in 0 until n) {
            widened[i] = max(baseWidths[i], widened[i])
        }
        return widened
    }

    private fun chooseSoloCx(
        desiredCx: Float,
        cw: Float,
        srcWf: Float,
        leftWall: Float,
        rightWall: Float,
        reqX1: Float,
        reqX2: Float,
    ): Float {
        val half = cw * 0.5f
        val srcLo = half
        val srcHi = srcWf - half
        var lo = srcLo
        var hi = srcHi

        val coverLo = reqX2 - half
        val coverHi = reqX1 + half
        if (coverLo <= coverHi) {
            val clo = max(lo, coverLo)
            val chi = min(hi, coverHi)
            if (clo <= chi) {
                lo = clo
                hi = chi
            }
        }

        val wallLo = leftWall + half
        val wallHi = rightWall - half
        if (wallLo > wallHi) {
            val wallCenter = (leftWall + rightWall) * 0.5f
            return wallCenter.coerceIn(lo, hi)
        }
        val wlo = max(lo, wallLo)
        val whi = min(hi, wallHi)
        if (wlo <= whi) {
            lo = wlo
            hi = whi
        }

        if (lo > hi) {
            lo = srcLo
            hi = srcHi
        }
        return desiredCx.coerceIn(lo, hi)
    }

    private fun medianStabilizeBoxes(boxes: Array<BoxPx>): Array<BoxPx> {
        val n = boxes.size
        if (n == 0) return emptyArray()
        val out = Array(n) { boxes[it] }
        val bufX1 = FloatArray(MEDIAN_WINDOW)
        val bufY1 = FloatArray(MEDIAN_WINDOW)
        val bufX2 = FloatArray(MEDIAN_WINDOW)
        val bufY2 = FloatArray(MEDIAN_WINDOW)
        for (i in 0 until n) {
            val from = max(0, i - MEDIAN_WINDOW / 2)
            val to = min(n - 1, i + MEDIAN_WINDOW / 2)
            var k = 0
            for (j in from..to) {
                val b = boxes[j]
                bufX1[k] = b.x1
                bufY1[k] = b.y1
                bufX2[k] = b.x2
                bufY2[k] = b.y2
                k++
            }
            Arrays.sort(bufX1, 0, k)
            Arrays.sort(bufY1, 0, k)
            Arrays.sort(bufX2, 0, k)
            Arrays.sort(bufY2, 0, k)
            val mid = k / 2
            out[i] = BoxPx(bufX1[mid], bufY1[mid], bufX2[mid], bufY2[mid])
        }
        return out
    }

    private fun applyEdgeClippedHeightFloor(
        boxes: Array<BoxPx>,
        ptsUs: LongArray,
        srcW: Int,
        srcH: Int,
        targetAr: Float,
        cw: FloatArray,
        ch: FloatArray,
    ) {
        var localRef = Float.NaN
        var lastRefPtsUs = 0L
        for (i in boxes.indices) {
            val box = boxes[i]
            val chRaw = ch[i]
            val clipped = box.isEdgeClipped(srcW, srcH)
            if (!clipped) {
                if (localRef.isNaN()) {
                    localRef = chRaw
                    lastRefPtsUs = ptsUs[i]
                } else {
                    val dtUs = (ptsUs[i] - lastRefPtsUs).coerceAtLeast(0L)
                    val alpha = (1.0 - exp(-dtUs.toDouble() / LOCAL_REF_TAU_US)).toFloat()
                    localRef += (chRaw - localRef) * alpha
                    lastRefPtsUs = ptsUs[i]
                }
            }
            if (clipped && !localRef.isNaN() && chRaw < localRef) {
                val scale = if (chRaw > 1e-6f) localRef / chRaw else 1f
                ch[i] = localRef
                cw[i] = min(localRef * targetAr, cw[i] * scale)
            }
        }
    }

    private fun gaussianSmooth(
        values: FloatArray,
        ptsUs: LongArray,
        sigmaUs: Double,
    ): FloatArray {
        val n = values.size
        if (n == 0) return FloatArray(0)
        val out = FloatArray(n)
        if (sigmaUs <= 0.0) {
            values.copyInto(out)
            return out
        }
        val cutoffUs = 3.0 * sigmaUs
        for (i in 0 until n) {
            val ti = ptsUs[i].toDouble()
            var sumW = 1.0
            var sumV = values[i].toDouble()
            var j = i - 1
            while (j >= 0) {
                val dt = ti - ptsUs[j].toDouble()
                if (dt > cutoffUs) break
                val d = dt / sigmaUs
                val w = exp(-0.5 * d * d)
                sumW += w
                sumV += values[j].toDouble() * w
                j--
            }
            j = i + 1
            while (j < n) {
                val dt = ptsUs[j].toDouble() - ti
                if (dt > cutoffUs) break
                val d = dt / sigmaUs
                val w = exp(-0.5 * d * d)
                sumW += w
                sumV += values[j].toDouble() * w
                j++
            }
            out[i] = (sumV / sumW).toFloat()
        }
        return out
    }

    private fun rateLimitWidthBidirectional(
        widths: FloatArray,
        ptsUs: LongArray,
        maxRatePxPerSec: Float,
    ): FloatArray {
        val n = widths.size
        if (n == 0) return FloatArray(0)
        if (maxRatePxPerSec <= 0f) return widths.copyOf()
        val fwd = FloatArray(n)
        fwd[0] = widths[0]
        for (i in 1 until n) {
            val dtUs = (ptsUs[i] - ptsUs[i - 1]).coerceAtLeast(0L)
            val maxDelta = (maxRatePxPerSec.toDouble() * dtUs / 1_000_000.0).toFloat()
            val prev = fwd[i - 1]
            fwd[i] = widths[i].coerceIn(prev - maxDelta, prev + maxDelta)
        }
        val bwd = FloatArray(n)
        bwd[n - 1] = widths[n - 1]
        for (i in n - 2 downTo 0) {
            val dtUs = (ptsUs[i + 1] - ptsUs[i]).coerceAtLeast(0L)
            val maxDelta = (maxRatePxPerSec.toDouble() * dtUs / 1_000_000.0).toFloat()
            val next = bwd[i + 1]
            bwd[i] = widths[i].coerceIn(next - maxDelta, next + maxDelta)
        }
        val out = FloatArray(n)
        for (i in 0 until n) {
            out[i] = 0.5f * (fwd[i] + bwd[i])
        }
        return out
    }

    private companion object {
        const val MEDIAN_WINDOW: Int = 5
        const val LOCAL_REF_TAU_US: Double = 250_000.0
        const val FINAL_POLISH_SIGMA_US: Long = 45_000L
        const val INTRUDER_IOU_LIMIT: Float = 0.45f
        const val INTRUDER_CONTAINMENT_LIMIT: Float = 0.60f
        const val MIN_INTRUDER_HEIGHT_FRACTION: Float = 0.25f
    }
}
