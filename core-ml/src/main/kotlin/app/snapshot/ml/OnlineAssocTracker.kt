package app.snapshot.ml

import app.snapshot.model.BoxPx
import app.snapshot.model.Detection
import app.snapshot.model.PtsUs
import app.snapshot.model.Timebase
import kotlin.math.max

private const val MIN_DT_US = 1_000L
private const val MAX_DT_US = 500_000L
private const val MIN_BOX_SIZE_PX = 1f
private const val INITIAL_SCRATCH_CAPACITY = 16
private const val VELOCITY_EMA_ALPHA = 0.45f
private const val UNMATCHED_POSITION_VELOCITY_DAMPING = 0.85f
private const val UNMATCHED_SIZE_VELOCITY_DAMPING = 0.5f

/**
 * Lightweight VFR-safe online multi-object tracker assigning stable `trackId`s.
 *
 * Each track carries a class-aware constant-velocity state `[cx, cy, w, h, vx, vy, vw, vh]` in
 * source pixels and pixels/second, predicted using true microsecond deltas
 * `dtSec = ((ptsUs - prevPtsUs).coerceIn(1_000L, 500_000L)) / 1_000_000f` — never a fixed frame
 * index. Velocities are EMA-smoothed (`alpha = 0.45`) and damped on unmatched frames so VFR
 * jitter cannot fling a coasted box away during occlusion. Association is two-stage ByteTrack-style
 * greedy IoU matching within the same `classId`:
 *
 *  1. High-confidence detections (`>= confHigh`) against all live tracks (`IoU >= 0.25`).
 *  2. Remaining low-confidence detections (`>= confLow`) against tracks unmatched in stage 1
 *     (`IoU >= 0.40`). Low-confidence detections never spawn new tracks.
 *
 * Lost tracks are evicted once `ptsUs - lastObservedPtsUs > maxAgeUs` (1.0 s strictly in `ptsUs`).
 */
class OnlineAssocTracker(
    private val confHigh: Float = DEFAULT_CONF_HIGH,
    private val confLow: Float = DEFAULT_CONF_LOW,
    private val iouThresholdHigh: Float = DEFAULT_IOU_HIGH,
    private val iouThresholdLow: Float = DEFAULT_IOU_LOW,
    private val maxAgeUs: Long = DEFAULT_MAX_AGE_US,
) {
    init {
        require(confLow in 0f..1f) { "confLow must be in [0, 1], got $confLow" }
        require(confHigh in confLow..1f) {
            "confHigh ($confHigh) must be in [confLow=$confLow, 1]"
        }
        require(iouThresholdHigh in 0f..1f) {
            "iouThresholdHigh must be in [0, 1], got $iouThresholdHigh"
        }
        require(iouThresholdLow in 0f..1f) {
            "iouThresholdLow must be in [0, 1], got $iouThresholdLow"
        }
        require(maxAgeUs > 0L) { "maxAgeUs must be > 0, got $maxAgeUs" }
    }

    private val tracks = ArrayList<Track>()
    private var nextTrackId = 1
    private var lastFramePtsUs: PtsUs = Timebase.UNSET_PTS

    private var highOrder = IntArray(INITIAL_SCRATCH_CAPACITY)
    private var lowOrder = IntArray(INITIAL_SCRATCH_CAPACITY)
    private var matchedTrackOfDet = IntArray(INITIAL_SCRATCH_CAPACITY)
    private var trackMatched = BooleanArray(INITIAL_SCRATCH_CAPACITY)
    private var trackBounds = FloatArray(INITIAL_SCRATCH_CAPACITY * 4)

    /**
     * Associates [detections] at [ptsUs] and returns tracked detections (in input detection
     * order) with stable track IDs. Detections below [confLow] are ignored; unmatched
     * low-confidence detections are discarded; unmatched high-confidence detections spawn new
     * tracks.
     */
    fun update(ptsUs: PtsUs, detections: List<RawDetection>): List<Detection> {
        var dtSec = 0f
        if (lastFramePtsUs != Timebase.UNSET_PTS) {
            require(ptsUs > lastFramePtsUs) {
                "OnlineAssocTracker requires strictly monotonic ptsUs: $ptsUs <= $lastFramePtsUs"
            }
            val dtUs = (ptsUs - lastFramePtsUs).coerceIn(MIN_DT_US, MAX_DT_US)
            dtSec = dtUs / 1_000_000f
        }

        var t = tracks.size - 1
        while (t >= 0) {
            if (ptsUs - tracks[t].lastObsPtsUs > maxAgeUs) {
                tracks.removeAt(t)
            }
            t--
        }

        val trackCount = tracks.size
        ensureTrackScratch(trackCount)
        for (i in 0 until trackCount) {
            val tr = tracks[i]
            if (dtSec > 0f) {
                tr.cx += tr.vx * dtSec
                tr.cy += tr.vy * dtSec
                tr.w = (tr.w + tr.vw * dtSec).coerceAtLeast(MIN_BOX_SIZE_PX)
                tr.h = (tr.h + tr.vh * dtSec).coerceAtLeast(MIN_BOX_SIZE_PX)
            }
            val o = i * 4
            val halfW = tr.w * 0.5f
            val halfH = tr.h * 0.5f
            trackBounds[o] = tr.cx - halfW
            trackBounds[o + 1] = tr.cy - halfH
            trackBounds[o + 2] = tr.cx + halfW
            trackBounds[o + 3] = tr.cy + halfH
            trackMatched[i] = false
        }

        val n = detections.size
        ensureDetectionScratch(n)
        for (i in 0 until n) matchedTrackOfDet[i] = -1

        var highCount = 0
        var lowCount = 0
        for (i in 0 until n) {
            val conf = detections[i].confidence
            if (conf >= confHigh) {
                highOrder[highCount++] = i
            } else if (conf >= confLow) {
                lowOrder[lowCount++] = i
            }
        }
        sortByConfidenceDesc(highOrder, highCount, detections)
        sortByConfidenceDesc(lowOrder, lowCount, detections)

        if (trackCount > 0) {
            for (k in 0 until highCount) {
                val detIdx = highOrder[k]
                val detBox = detections[detIdx].box
                var bestTrack = -1
                var bestIou = -1f
                val detClassId = detections[detIdx].classId
                for (ti in 0 until trackCount) {
                    if (trackMatched[ti]) continue
                    if (tracks[ti].classId != detClassId) continue
                    val iou = iouWithBounds(trackBounds, ti * 4, detBox)
                    if (iou >= iouThresholdHigh && iou > bestIou) {
                        bestIou = iou
                        bestTrack = ti
                    }
                }
                if (bestTrack >= 0) {
                    matchedTrackOfDet[detIdx] = bestTrack
                    trackMatched[bestTrack] = true
                }
            }
            for (k in 0 until lowCount) {
                val detIdx = lowOrder[k]
                val detBox = detections[detIdx].box
                var bestTrack = -1
                var bestIou = -1f
                val detClassId = detections[detIdx].classId
                for (ti in 0 until trackCount) {
                    if (trackMatched[ti]) continue
                    if (tracks[ti].classId != detClassId) continue
                    val iou = iouWithBounds(trackBounds, ti * 4, detBox)
                    if (iou >= iouThresholdLow && iou > bestIou) {
                        bestIou = iou
                        bestTrack = ti
                    }
                }
                if (bestTrack >= 0) {
                    matchedTrackOfDet[detIdx] = bestTrack
                    trackMatched[bestTrack] = true
                }
            }
            for (ti in 0 until trackCount) {
                if (!trackMatched[ti]) {
                    val tr = tracks[ti]
                    tr.vx *= UNMATCHED_POSITION_VELOCITY_DAMPING
                    tr.vy *= UNMATCHED_POSITION_VELOCITY_DAMPING
                    tr.vw *= UNMATCHED_SIZE_VELOCITY_DAMPING
                    tr.vh *= UNMATCHED_SIZE_VELOCITY_DAMPING
                }
            }
        }

        val out = ArrayList<Detection>(n)
        for (i in 0 until n) {
            val det = detections[i]
            val matched = matchedTrackOfDet[i]
            if (matched >= 0) {
                val tr = tracks[matched]
                updateTrack(tr, ptsUs, det.box)
                out.add(Detection(tr.id, det.classId, det.box, det.confidence, null))
            } else if (det.confidence >= confHigh) {
                val id = nextTrackId++
                tracks.add(Track(id = id, classId = det.classId, box = det.box, ptsUs = ptsUs))
                out.add(Detection(id, det.classId, det.box, det.confidence, null))
            }
        }
        lastFramePtsUs = ptsUs
        return out
    }

    private fun updateTrack(track: Track, ptsUs: PtsUs, box: BoxPx) {
        val detCx = box.cx
        val detCy = box.cy
        val detW = max(box.width, MIN_BOX_SIZE_PX)
        val detH = max(box.height, MIN_BOX_SIZE_PX)
        val elapsedUs = (ptsUs - track.lastObsPtsUs).coerceIn(MIN_DT_US, MAX_DT_US)
        val elapsedSec = elapsedUs / 1_000_000f
        val rawVx = (detCx - track.lastObsCx) / elapsedSec
        val rawVy = (detCy - track.lastObsCy) / elapsedSec
        val rawVw = (detW - track.lastObsW) / elapsedSec
        val rawVh = (detH - track.lastObsH) / elapsedSec
        if (!track.hasVelocity) {
            track.vx = rawVx
            track.vy = rawVy
            track.vw = rawVw
            track.vh = rawVh
            track.hasVelocity = true
        } else {
            track.vx = VELOCITY_EMA_ALPHA * rawVx + (1f - VELOCITY_EMA_ALPHA) * track.vx
            track.vy = VELOCITY_EMA_ALPHA * rawVy + (1f - VELOCITY_EMA_ALPHA) * track.vy
            track.vw = VELOCITY_EMA_ALPHA * rawVw + (1f - VELOCITY_EMA_ALPHA) * track.vw
            track.vh = VELOCITY_EMA_ALPHA * rawVh + (1f - VELOCITY_EMA_ALPHA) * track.vh
        }
        track.cx = detCx
        track.cy = detCy
        track.w = detW
        track.h = detH
        track.lastObsCx = detCx
        track.lastObsCy = detCy
        track.lastObsW = detW
        track.lastObsH = detH
        track.lastObsPtsUs = ptsUs
    }

    private fun ensureDetectionScratch(size: Int) {
        if (matchedTrackOfDet.size >= size && highOrder.size >= size) return
        val cap = max(size, max(matchedTrackOfDet.size, INITIAL_SCRATCH_CAPACITY) * 2)
        highOrder = IntArray(cap)
        lowOrder = IntArray(cap)
        matchedTrackOfDet = IntArray(cap)
    }

    private fun ensureTrackScratch(size: Int) {
        if (trackMatched.size >= size) return
        val cap = max(size, max(trackMatched.size, INITIAL_SCRATCH_CAPACITY) * 2)
        trackMatched = BooleanArray(cap)
        trackBounds = FloatArray(cap * 4)
    }

    private fun sortByConfidenceDesc(
        order: IntArray,
        count: Int,
        detections: List<RawDetection>,
    ) {
        if (count <= 1) return
        for (i in count / 2 - 1 downTo 0) {
            siftDown(order, i, count, detections)
        }
        for (end in count - 1 downTo 1) {
            val tmp = order[0]
            order[0] = order[end]
            order[end] = tmp
            siftDown(order, 0, end, detections)
        }
    }

    private fun siftDown(
        order: IntArray,
        root: Int,
        count: Int,
        detections: List<RawDetection>,
    ) {
        var r = root
        while (true) {
            val left = r * 2 + 1
            if (left >= count) break
            var smallest = r
            if (lowerPriority(order[left], order[smallest], detections)) smallest = left
            val right = left + 1
            if (right < count && lowerPriority(order[right], order[smallest], detections)) {
                smallest = right
            }
            if (smallest == r) break
            val tmp = order[r]
            order[r] = order[smallest]
            order[smallest] = tmp
            r = smallest
        }
    }

    private fun lowerPriority(a: Int, b: Int, detections: List<RawDetection>): Boolean {
        val ca = detections[a].confidence
        val cb = detections[b].confidence
        return ca < cb || (ca == cb && a > b)
    }

    private fun iouWithBounds(bounds: FloatArray, offset: Int, box: BoxPx): Float {
        val ax1 = bounds[offset]
        val ay1 = bounds[offset + 1]
        val ax2 = bounds[offset + 2]
        val ay2 = bounds[offset + 3]
        val bx1 = box.x1
        val by1 = box.y1
        val bx2 = bx1 + box.width
        val by2 = by1 + box.height
        val ix1 = if (ax1 > bx1) ax1 else bx1
        val iy1 = if (ay1 > by1) ay1 else by1
        val ix2 = if (ax2 < bx2) ax2 else bx2
        val iy2 = if (ay2 < by2) ay2 else by2
        val iw = ix2 - ix1
        val ih = iy2 - iy1
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        val areaA = (ax2 - ax1) * (ay2 - ay1)
        val areaB = box.width * box.height
        val union = areaA + areaB - inter
        return if (union > 1e-6f) inter / union else 0f
    }

    private class Track(
        val id: Int,
        var classId: Int,
        box: BoxPx,
        ptsUs: PtsUs,
    ) {
        var cx: Float = box.cx
        var cy: Float = box.cy
        var w: Float = max(box.width, MIN_BOX_SIZE_PX)
        var h: Float = max(box.height, MIN_BOX_SIZE_PX)
        var vx: Float = 0f
        var vy: Float = 0f
        var vw: Float = 0f
        var vh: Float = 0f
        var hasVelocity: Boolean = false
        var lastObsCx: Float = box.cx
        var lastObsCy: Float = box.cy
        var lastObsW: Float = max(box.width, MIN_BOX_SIZE_PX)
        var lastObsH: Float = max(box.height, MIN_BOX_SIZE_PX)
        var lastObsPtsUs: PtsUs = ptsUs
    }

    companion object {
        const val DEFAULT_CONF_HIGH: Float = 0.45f
        const val DEFAULT_CONF_LOW: Float = 0.25f
        const val DEFAULT_IOU_HIGH: Float = 0.25f
        const val DEFAULT_IOU_LOW: Float = 0.40f
        const val DEFAULT_MAX_AGE_US: Long = 1_000_000L
    }
}
