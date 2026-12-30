package app.snapshot.engine

import app.snapshot.model.AbsentPolicy
import app.snapshot.model.AnomalyKind
import app.snapshot.model.BoxPx
import app.snapshot.model.ConfidenceAnomaly
import app.snapshot.model.CropRectPx
import app.snapshot.model.Detection
import app.snapshot.model.EdlSegment
import app.snapshot.model.FrameDetections
import app.snapshot.model.FrameRenderMode
import app.snapshot.model.MutableKeyframeSample
import app.snapshot.model.OutputSpec
import app.snapshot.model.PipelineConfig
import app.snapshot.model.PresenceEvaluator
import app.snapshot.model.PresenceState
import app.snapshot.model.PresenceTimeline
import app.snapshot.model.SolvedTrack
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TargetTrackSolver
import app.snapshot.model.Timebase
import app.snapshot.model.TrackCache
import app.snapshot.model.TrackingMode
import app.snapshot.model.VideoMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

class TrajectoryAndEdlTest {

    private val srcW = 1080
    private val srcH = 1920
    private val targetAr = 1080f / 1920f

    private fun config(
        strictSolo: Boolean = false,
        absentPolicy: AbsentPolicy = AbsentPolicy.TRIM_AV,
        trackingMode: TrackingMode = TrackingMode.LOCK_FOLLOW,
        smoothSigmaUs: Long = 160_000L,
        reelsSafeZoneShiftY: Float = 0f,
        bodyMargin: Float = 0.20f,
        strictMinAspectRatio: Float = 0.4375f,
        strictDeadbandFraction: Float = 0.92f,
        maxWidthRatePerSec: Float = 0.24f,
    ): PipelineConfig = PipelineConfig(
        trackingMode = trackingMode,
        absentPolicy = absentPolicy,
        strictSolo = strictSolo,
        strictMinAspectRatio = strictMinAspectRatio,
        strictDeadbandFraction = strictDeadbandFraction,
        bodyMargin = bodyMargin,
        reelsSafeZoneShiftY = reelsSafeZoneShiftY,
        smoothSigmaUs = smoothSigmaUs,
        maxWidthRatePerSec = maxWidthRatePerSec,
        outputSpec = OutputSpec(width = 1080, height = 1920),
    )

    private fun det(box: BoxPx, confidence: Float = 0.9f): Detection =
        Detection(trackId = 7, classId = 0, box = box, confidence = confidence)

    private fun assertCropInBounds(crop: CropRectPx, width: Int, height: Int) {
        assertTrue(crop.cw > 0f, "cw must be positive, got ${crop.cw}")
        assertTrue(crop.ch > 0f, "ch must be positive, got ${crop.ch}")
        assertTrue(crop.cw <= width + 1e-2f, "cw ${crop.cw} exceeds source width $width")
        assertTrue(crop.ch <= height + 1e-2f, "ch ${crop.ch} exceeds source height $height")
        assertTrue(crop.x1 >= -1e-2f, "crop x1 ${crop.x1} < 0")
        assertTrue(crop.y1 >= -1e-2f, "crop y1 ${crop.y1} < 0")
        assertTrue(crop.x2 <= width + 1e-2f, "crop x2 ${crop.x2} > $width")
        assertTrue(crop.y2 <= height + 1e-2f, "crop y2 ${crop.y2} > $height")
    }

    private fun assertCropCoversBox(crop: CropRectPx, box: BoxPx, tol: Float = 1e-2f) {
        assertTrue(crop.x1 <= box.x1 + tol, "crop.x1 ${crop.x1} clips box.x1 ${box.x1}")
        assertTrue(crop.x2 >= box.x2 - tol, "crop.x2 ${crop.x2} clips box.x2 ${box.x2}")
        assertTrue(crop.y1 <= box.y1 + tol, "crop.y1 ${crop.y1} clips box.y1 ${box.y1}")
        assertTrue(crop.y2 >= box.y2 - tol, "crop.y2 ${crop.y2} clips box.y2 ${box.y2}")
    }

    // ---------------------------------------------------------------------
    // TrajectoryPlanner: bodyToCrop / strict solo
    // ---------------------------------------------------------------------

    @Test
    fun `bodyToCrop pads body and clamps to source and minimum height`() {
        val planner = TrajectoryPlanner()
        val box = BoxPx(300f, 400f, 500f, 900f)
        val crop = planner.bodyToCrop(box, srcW, srcH, targetAr, 0.20f, 0f, 100f)
        assertEquals(393.75f, crop.cw, 1e-2f)
        assertEquals(700f, crop.ch, 1e-2f)
        assertEquals(400f, crop.cx, 1e-2f)
        assertEquals(650f, crop.cy, 1e-2f)
        assertEquals(targetAr, crop.aspectRatio, 1e-4f)
        assertCropCoversBox(crop, box)

        val tiny = BoxPx(400f, 500f, 420f, 520f)
        val minFloor = planner.bodyToCrop(tiny, srcW, srcH, targetAr, 0.20f, 0f, 600f)
        assertEquals(600f, minFloor.ch, 1e-2f)
        assertEquals(600f * targetAr, minFloor.cw, 1e-2f)

        val huge = BoxPx(0f, 0f, 1080f, 3000f)
        val clamped = planner.bodyToCrop(huge, srcW, srcH, targetAr, 0.20f, 0f, 100f)
        assertEquals(1920f, clamped.ch, 1e-2f)
        assertEquals(1080f, clamped.cw, 1e-2f)
        assertEquals(540f, clamped.cx, 1e-2f)
        assertEquals(960f, clamped.cy, 1e-2f)
        assertCropInBounds(clamped, srcW, srcH)
    }

    @Test
    fun `bodyToCrop applies reels safe zone shift and clamps safety bounds at edges`() {
        val planner = TrajectoryPlanner()
        val box = BoxPx(390f, 400f, 690f, 1000f)
        val base = planner.bodyToCrop(box, srcW, srcH, targetAr, 0.20f, 0f, 100f)
        val shifted = planner.bodyToCrop(box, srcW, srcH, targetAr, 0.20f, 0.08f, 100f)
        assertEquals(840f, shifted.ch, 1e-2f)
        assertEquals(67.2f, shifted.cy - base.cy, 1e-2f)
        assertTrue(shifted.cy > base.cy, "positive shift moves crop center downward")
        assertCropCoversBox(shifted, box)
        val subjectRelativeY = (box.cy - shifted.y1) / shifted.ch
        assertTrue(subjectRelativeY < 0.5f, "subject must sit higher than center, got $subjectRelativeY")

        val topEdgeBox = BoxPx(390f, 20f, 690f, 320f)
        val edgeCrop = planner.bodyToCrop(topEdgeBox, srcW, srcH, targetAr, 0.20f, 0.08f, 100f)
        assertEquals(373.333f, edgeCrop.cy, 1e-1f)
        assertCropCoversBox(edgeCrop, topEdgeBox)
        assertCropInBounds(edgeCrop, srcW, srcH)
    }

    @Test
    fun `strict solo stays full 916 when alone and ignores filtered detections`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = true)
        val target = BoxPx(390f, 400f, 690f, 1000f)
        val base = planner.bodyToCrop(target, srcW, srcH, targetAr, cfg.bodyMargin, cfg.reelsSafeZoneShiftY, 100f)
        assertEquals(472.5f, base.cw, 1e-2f)

        val filtered = listOf(
            det(BoxPx(100f, 500f, 330f, 900f), confidence = 0.39f),
            det(BoxPx(395f, 405f, 695f, 1005f), confidence = 0.95f),
            det(BoxPx(420f, 410f, 660f, 650f), confidence = 0.95f),
            det(BoxPx(100f, 600f, 150f, 700f), confidence = 0.95f),
            det(BoxPx(100f, 1200f, 330f, 1500f), confidence = 0.95f),
        )
        val solo = planner.strictSoloCrop(target, filtered, srcW, srcH, targetAr, cfg, base)
        assertEquals(base.cw, solo.cw, 1e-2f)
        assertEquals(base.cx, solo.cx, 1e-2f)
        assertEquals(base.cy, solo.cy, 1e-2f)
        assertEquals(base.ch, solo.ch, 1e-2f)

        val weirdBase = base.copy(cx = 5f, cw = 200f)
        val clampedSolo = planner.strictSoloCrop(target, emptyList(), srcW, srcH, targetAr, cfg, weirdBase)
        assertEquals(base.cw, clampedSolo.cw, 1e-2f)
        assertEquals(base.cw * 0.5f, clampedSolo.cx, 1e-2f)
    }

    @Test
    fun `strict solo biases toward wall midpoint when both walls are tighter than crop width`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = true)
        val target = BoxPx(360f, 400f, 560f, 1000f)
        val base = planner.bodyToCrop(target, srcW, srcH, targetAr, cfg.bodyMargin, cfg.reelsSafeZoneShiftY, 100f)
        val others = listOf(
            det(BoxPx(180f, 500f, 330f, 900f)),
            det(BoxPx(690f, 500f, 840f, 900f)),
        )
        val crop = planner.strictSoloCrop(target, others, srcW, srcH, targetAr, cfg, base)
        assertEquals(367.5f, crop.cw, 1e-2f)
        assertEquals(503.75f, crop.cx, 1e-2f)
        assertCropCoversBox(crop, target)
    }

    @Test
    fun `strict solo shifts without narrowing when room exists and narrows cleanly when flanked`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = true)
        val target = BoxPx(390f, 400f, 690f, 1000f)
        val base = planner.bodyToCrop(target, srcW, srcH, targetAr, cfg.bodyMargin, cfg.reelsSafeZoneShiftY, 100f)
        val left = det(BoxPx(100f, 500f, 330f, 900f))
        val rightFar = det(BoxPx(900f, 500f, 1000f, 900f))

        val shifted = planner.strictSoloCrop(target, listOf(left, rightFar), srcW, srcH, targetAr, cfg, base)
        assertEquals(base.cw, shifted.cw, 1e-2f, "shift-first must keep full 9:16")
        assertEquals(566.25f, shifted.cx, 1e-2f)
        assertEquals(330f, shifted.x1, 1e-2f)
        assertCropCoversBox(shifted, target)

        val rightNear = det(BoxPx(755f, 500f, 1000f, 900f))
        val narrowed = planner.strictSoloCrop(target, listOf(left, rightNear), srcW, srcH, targetAr, cfg, base)
        assertEquals(425f, narrowed.cw, 1e-2f)
        assertEquals(542.5f, narrowed.cx, 1e-2f)
        assertEquals(330f, narrowed.x1, 1e-2f)
        assertEquals(755f, narrowed.x2, 1e-2f)
        assertCropCoversBox(narrowed, target)

        val rightDeadband = det(BoxPx(770f, 500f, 1000f, 900f))
        val snapped = planner.strictSoloCrop(target, listOf(left, rightDeadband), srcW, srcH, targetAr, cfg, base)
        assertEquals(base.cw, snapped.cw, 1e-2f, "8% deadband must snap back to full width")
    }

    @Test
    fun `strict solo enforces strictMinAspectRatio and never clips limbs across wall spans`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = true)
        val narrowTarget = BoxPx(440f, 400f, 640f, 1000f)
        val base = planner.bodyToCrop(
            narrowTarget,
            srcW,
            srcH,
            targetAr,
            cfg.bodyMargin,
            cfg.reelsSafeZoneShiftY,
            100f,
        )
        assertEquals(472.5f, base.cw, 1e-2f)
        assertEquals(840f, base.ch, 1e-2f)

        val tightLeft = det(BoxPx(300f, 500f, 430f, 900f))
        val tightRight = det(BoxPx(650f, 500f, 780f, 900f))
        val tight = planner.strictSoloCrop(narrowTarget, listOf(tightLeft, tightRight), srcW, srcH, targetAr, cfg, base)
        val minCw = 840f * cfg.strictMinAspectRatio
        assertEquals(minCw, tight.cw, 1e-2f)
        assertCropCoversBox(tight, narrowTarget)
        assertCropInBounds(tight, srcW, srcH)

        val spans = listOf(220f, 300f, 360f, 400f, 425f, 440f, 472f, 500f)
        for (span in spans) {
            val leftWall = 540f - span * 0.5f
            val rightWall = 540f + span * 0.5f
            val others = listOf(
                det(BoxPx(leftWall - 150f, 500f, leftWall, 900f)),
                det(BoxPx(rightWall, 500f, rightWall + 150f, 900f)),
            )
            val crop = planner.strictSoloCrop(narrowTarget, others, srcW, srcH, targetAr, cfg, base)
            assertCropCoversBox(crop, narrowTarget)
            assertCropInBounds(crop, srcW, srcH)
            assertTrue(crop.cw >= minCw - 1e-2f, "cw ${crop.cw} below minCw $minCw for span $span")
            assertTrue(crop.cw <= base.cw + 1e-2f, "cw ${crop.cw} above maxCw ${base.cw} for span $span")
            assertEquals(840f, crop.ch, 1e-2f)
        }
    }

    // ---------------------------------------------------------------------
    // TrajectoryPlanner: VFR time-domain smoothing
    // ---------------------------------------------------------------------

    private fun movingBox(cx: Float, noisePx: Float = 0f): BoxPx {
        val c = cx + noisePx
        return BoxPx(c - 150f, 600f, c + 150f, 1200f)
    }

    private fun idealCx(tUs: Long): Float = 350f + 150f * (tUs.toFloat() / 1_000_000f)

    private fun planLinear(
        planner: TrajectoryPlanner,
        pts: LongArray,
        cfg: PipelineConfig,
        noisePx: Float = 0f,
    ): List<PlannedCrop?> {
        val boxes = List(pts.size) { i ->
            val noise = if (noisePx == 0f) 0f else if (i % 2 == 0) noisePx else -noisePx
            movingBox(idealCx(pts[i]), noise)
        }
        return planner.planSegment(
            ptsUs = pts,
            boxes = boxes,
            detectionsPerFrame = List(pts.size) { emptyList() },
            srcW = srcW,
            srcH = srcH,
            targetAr = targetAr,
            config = cfg,
        )
    }

    @Test
    fun `vfr time-domain gaussian smoothing matches 30fps and irregular 20-60fps trajectories`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = false, smoothSigmaUs = 160_000L)
        val pts30 = LongArray(61) { it * 1_000_000L / 30L }
        val planned30 = planLinear(planner, pts30, cfg)
        assertEquals(pts30.size, planned30.size)
        for (i in pts30.indices) {
            val planned = planned30[i]
            assertNotNull(planned)
            val crop = planned!!.crop
            assertCropInBounds(crop, srcW, srcH)
            assertEquals(targetAr, crop.aspectRatio, 1e-3f)
            assertCropCoversBox(crop, movingBox(idealCx(pts30[i])))
            if (pts30[i] in 480_000L..1_520_000L) {
                assertEquals(idealCx(pts30[i]), crop.cx, 2f, "30fps interior cx at ${pts30[i]}")
                assertEquals(900f, crop.cy, 1e-2f)
                assertEquals(472.5f, crop.cw, 1e-2f)
                assertEquals(840f, crop.ch, 1e-2f)
            }
        }

        val deltas = longArrayOf(16_667L, 50_000L, 33_333L, 25_000L, 41_667L, 20_000L, 16_666L, 50_000L, 30_000L, 36_667L)
        val vfrTimes = ArrayList<Long>()
        var t = 0L
        var k = 0
        while (t <= 2_000_000L) {
            vfrTimes.add(t)
            t += deltas[k % deltas.size]
            k++
        }
        val ptsVfr = vfrTimes.toLongArray()
        val plannedVfr = planLinear(planner, ptsVfr, cfg)
        for (i in ptsVfr.indices) {
            val planned = plannedVfr[i]
            assertNotNull(planned)
            val crop = planned!!.crop
            assertCropInBounds(crop, srcW, srcH)
            assertEquals(targetAr, crop.aspectRatio, 1e-3f)
            if (ptsVfr[i] in 480_000L..1_520_000L) {
                assertEquals(idealCx(ptsVfr[i]), crop.cx, 8f, "VFR interior cx at ${ptsVfr[i]}")
            }
        }

        // Shared 30fps timestamps must agree between uniform and irregular VFR sampling.
        val shared = ArrayList<Long>()
        for (i in pts30.indices) {
            shared.add(pts30[i])
            if (i % 2 == 0 && i < pts30.lastIndex) {
                val extra = pts30[i] + 16_666L
                if (extra < pts30[i + 1]) shared.add(extra)
            }
        }
        val ptsShared = shared.toLongArray()
        val plannedShared = planLinear(planner, ptsShared, cfg)
        for (i in pts30.indices) {
            val time = pts30[i]
            if (time !in 480_000L..1_520_000L) continue
            val idx = shared.indexOf(time)
            assertTrue(idx >= 0)
            val a = planned30[i]!!.crop
            val b = plannedShared[idx]!!.crop
            assertTrue(abs(a.cx - b.cx) < 4f, "30fps vs VFR cx mismatch at $time: ${a.cx} vs ${b.cx}")
            assertEquals(a.cw, b.cw, 1e-2f)
            assertEquals(a.ch, b.ch, 1e-2f)
        }
    }

    @Test
    fun `vfr smoothing kills alternating detection jitter without overshoot`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = false, smoothSigmaUs = 160_000L)
        val deltas = longArrayOf(16_667L, 50_000L, 33_333L, 25_000L, 41_667L, 20_000L, 16_666L, 50_000L, 30_000L, 36_667L)
        val times = ArrayList<Long>()
        var t = 0L
        var k = 0
        while (t <= 2_000_000L) {
            times.add(t)
            t += deltas[k % deltas.size]
            k++
        }
        val pts = times.toLongArray()
        val noisePx = 35f
        val raw = planLinear(planner, pts, cfg.copy(smoothSigmaUs = 0L), noisePx = 0f)
        val jitteredBoxes = List(pts.size) { i ->
            val noise = if (i % 2 == 0) noisePx else -noisePx
            movingBox(idealCx(pts[i]), noise)
        }
        val smoothed = planner.planSegment(
            ptsUs = pts,
            boxes = jitteredBoxes,
            detectionsPerFrame = List(pts.size) { emptyList() },
            srcW = srcW,
            srcH = srcH,
            targetAr = targetAr,
            config = cfg,
        )
        assertNotNull(raw[0])
        var maxDeviation = 0f
        var maxStep = 0f
        var prevCx = Float.NaN
        for (i in pts.indices) {
            val crop = smoothed[i]!!.crop
            assertCropInBounds(crop, srcW, srcH)
            if (pts[i] in 480_000L..1_520_000L) {
                maxDeviation = max(maxDeviation, abs(crop.cx - idealCx(pts[i])))
            }
            if (!prevCx.isNaN()) {
                maxStep = max(maxStep, abs(crop.cx - prevCx))
            }
            prevCx = crop.cx
        }
        assertTrue(maxDeviation < noisePx * 0.6f, "smoothed deviation $maxDeviation too high")
        assertTrue(maxStep < 25f, "smoothed max step $maxStep too large")
        val firstRawCx = raw[5]!!.crop.cx
        assertTrue(abs(jitteredBoxes[5].cx - firstRawCx) > 10f, "raw jitter must be visible")
    }

    @Test
    fun `strict solo disabled keeps exact target aspect ratio during rapid zoom-out`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = false, smoothSigmaUs = 160_000L, maxWidthRatePerSec = 0.24f)
        val heights = floatArrayOf(1400f, 1200f, 900f, 600f, 300f, 250f, 300f, 600f, 900f, 1200f, 1400f)
        val pts = LongArray(heights.size) { it * 33_333L }
        val boxes = List(heights.size) { i ->
            val h = heights[i]
            val w = h * 0.5f
            BoxPx(540f - w * 0.5f, 900f - h * 0.5f, 540f + w * 0.5f, 900f + h * 0.5f)
        }
        val planned = planner.planSegment(
            ptsUs = pts,
            boxes = boxes,
            detectionsPerFrame = List(pts.size) { emptyList() },
            srcW = srcW,
            srcH = srcH,
            targetAr = targetAr,
            config = cfg,
        )
        for (i in pts.indices) {
            val crop = planned[i]!!.crop
            assertCropInBounds(crop, srcW, srcH)
            assertEquals(targetAr, crop.cw / crop.ch, 1e-3f, "aspect ratio must stay 9:16 at frame $i")
            assertEquals(minOf(srcW.toFloat(), crop.ch * targetAr), crop.cw, 1e-2f, "cw derived from ch at $i")
            assertCropCoversBox(crop, boxes[i])
        }
    }

    @Test
    fun `edge clipped height floor prevents zoom in when target walks off frame edge`() {
        val planner = TrajectoryPlanner()
        val cfg = config(strictSolo = false, smoothSigmaUs = 0L)
        val pts = LongArray(20) { it * 33_333L }
        val boxes = List(20) { i ->
            if (i < 8) {
                BoxPx(440f, 600f, 640f, 1200f)
            } else {
                BoxPx(440f, 1720f, 640f, 1920f)
            }
        }
        val planned = planner.planSegment(
            ptsUs = pts,
            boxes = boxes,
            detectionsPerFrame = List(pts.size) { emptyList() },
            srcW = srcW,
            srcH = srcH,
            targetAr = targetAr,
            config = cfg,
        )
        val unclippedCh = planned[0]!!.crop.ch
        for (i in pts.indices) {
            val crop = planned[i]!!.crop
            assertCropInBounds(crop, srcW, srcH)
            assertTrue(crop.ch >= unclippedCh - 1e-2f, "clipped frame $i zoomed in: ${crop.ch} < $unclippedCh")
        }
    }

    // ---------------------------------------------------------------------
    // EdlCompiler
    // ---------------------------------------------------------------------

    private class StubSolver(
        private val boxes: List<BoxPx?>,
        private val anomalies: List<ConfidenceAnomaly> = emptyList(),
    ) : TargetTrackSolver {
        override fun solve(
            cache: TrackCache,
            anchors: List<TargetAnchor>,
            config: PipelineConfig,
        ): SolvedTrack {
            val pts = LongArray(cache.frames.size) { cache.frames[it].ptsUs }
            val confidences = FloatArray(boxes.size) { if (boxes[it] != null) 0.9f else 0f }
            return SolvedTrack(pts, boxes, confidences, anomalies)
        }
    }

    private class StubPresence(private val keepMask: BooleanArray) : PresenceEvaluator {
        override fun evaluate(solved: SolvedTrack, config: PipelineConfig): PresenceTimeline {
            val states = List(solved.ptsUs.size) { i ->
                if (keepMask[i]) PresenceState.LOCKED else PresenceState.ABSENT
            }
            val held = List(solved.ptsUs.size) { i ->
                if (keepMask[i]) solved.boxes[i] else null
            }
            return PresenceTimeline(solved.ptsUs, states, keepMask.copyOf(), held)
        }
    }

    private fun metadata(durationUs: Long, nominalFps: Float = 30f): VideoMetadata = VideoMetadata(
        sourceUri = "content://snapshot/test",
        uprightWidth = 1080,
        uprightHeight = 1920,
        durationUs = durationUs,
        nominalFps = nominalFps,
        rotationDegrees = 0,
        hasAudio = true,
        audioSampleRate = 48_000,
        audioChannelCount = 2,
        isHdr = false,
        colorTransfer = 1,
    )

    private fun buildCache(
        count: Int,
        stepUs: Long,
        durationUs: Long,
        boxAt: (Int) -> BoxPx? = { BoxPx(390f, 400f, 690f, 1000f) },
    ): TrackCache {
        val frames = List(count) { i ->
            val pts = i * stepUs
            val box = boxAt(i)
            val dets = if (box != null) listOf(det(box)) else emptyList()
            FrameDetections(pts, dets)
        }
        return TrackCache(metadata(durationUs), embeddingDim = 4, frames = frames)
    }

    @Test
    fun `trim av compiles contiguous segments and strictly monotonic rebased keyframes`() {
        val count = 90
        val step = 33_333L
        val duration = 3_000_000L
        val cache = buildCache(count, step, duration)
        val boxes = List(count) { BoxPx(390f, 400f, 690f, 1000f) }
        val keep = BooleanArray(count) { i -> (i in 10..29) || (i in 50..69) }
        val anomaly = ConfidenceAnomaly(
            ptsUs = 500_000L,
            kind = AnomalyKind.NEARBY_CROSSOVER,
            label = "cross",
            confidence = 0.5f,
        )
        val compiler = EdlCompiler(StubSolver(boxes, listOf(anomaly)), StubPresence(keep))
        val plan = compiler.plan(cache, emptyList(), config(absentPolicy = AbsentPolicy.TRIM_AV))
        val pts = LongArray(count) { it * step }

        assertFalse(plan.canDirectCopyAudio)
        assertEquals(listOf(anomaly), plan.anomalies)
        assertEquals(2, plan.segments.size)
        val seg0 = plan.segments[0]
        val seg1 = plan.segments[1]
        assertEquals(pts[10], seg0.inPtsUs)
        assertEquals(pts[30], seg0.outPtsUs)
        assertEquals(0L, seg0.outOffsetUs)
        assertEquals(pts[50], seg1.inPtsUs)
        assertEquals(pts[70], seg1.outPtsUs)
        assertEquals(seg0.durationUs, seg1.outOffsetUs)
        assertEquals(seg1.outEndPtsUs, plan.outputDurationUs)
        assertEquals(40, plan.keyframes.size)

        var lastOut = Long.MIN_VALUE
        for (kf in plan.keyframes) {
            assertTrue(kf.outputPtsUs > lastOut, "outputPtsUs must be strictly monotonic")
            lastOut = kf.outputPtsUs
            assertEquals(FrameRenderMode.LOCKED_CROP, kf.mode)
            assertNotNull(kf.targetBox)
            assertCropInBounds(kf.crop, srcW, srcH)
            assertEquals(targetAr, kf.crop.aspectRatio, 1e-3f)
        }
        assertEquals(pts[10], plan.keyframes.first().sourcePtsUs)
        assertEquals(0L, plan.keyframes.first().outputPtsUs)
        assertEquals(pts[29], plan.keyframes[19].sourcePtsUs)
        assertEquals(pts[50], plan.keyframes[20].sourcePtsUs)
        assertEquals(seg1.outOffsetUs, plan.keyframes[20].outputPtsUs)

        val sample = MutableKeyframeSample()
        val midOut = plan.keyframes[5].outputPtsUs
        plan.evaluateOutputInto(midOut, sample)
        assertEquals(FrameRenderMode.LOCKED_CROP, sample.mode)
        assertEquals(plan.keyframes[5].sourcePtsUs, sample.sourcePtsUs)
        val allocating = plan.evaluateAtOutputPtsUs(midOut)
        assertEquals(allocating.crop.cx, sample.cropCx, 1e-3f)
        assertEquals(allocating.crop.cy, sample.cropCy, 1e-3f)
        assertEquals(allocating.crop.cw, sample.cropCw, 1e-3f)
        assertEquals(allocating.crop.ch, sample.cropCh, 1e-3f)

        val lastSeg0Out = plan.keyframes[19].outputPtsUs
        val firstSeg1Out = plan.keyframes[20].outputPtsUs
        plan.evaluateOutputInto(lastSeg0Out + 1L, sample)
        assertEquals(pts[29], sample.sourcePtsUs)
        plan.evaluateOutputInto(firstSeg1Out - 1L, sample)
        assertEquals(pts[50], sample.sourcePtsUs)
        plan.evaluateOutputInto(firstSeg1Out, sample)
        assertEquals(pts[50], sample.sourcePtsUs)
        assertEquals(seg1.outOffsetUs, sample.outputPtsUs)

        plan.evaluateSourceInto(pts[15], sample)
        assertEquals(FrameRenderMode.LOCKED_CROP, sample.mode)
        assertCropInBounds(
            CropRectPx(sample.cropCx, sample.cropCy, sample.cropCw, sample.cropCh),
            srcW,
            srcH,
        )
    }

    @Test
    fun `trim av extends final segment by median delta and handles short mvhd duration`() {
        val count = 30
        val step = 33_333L
        val duration = 980_000L
        val cache = buildCache(count, step, duration)
        val boxes = List(count) { BoxPx(390f, 400f, 690f, 1000f) }
        val keep = BooleanArray(count) { it in 20..29 }
        val plan = EdlCompiler(StubSolver(boxes), StubPresence(keep))
            .plan(cache, emptyList(), config(absentPolicy = AbsentPolicy.TRIM_AV))
        val segment = plan.segments.single()
        val pts = LongArray(count) { it * step }
        val expectedTail = pts[29] + step
        assertEquals(pts[20], segment.inPtsUs)
        assertEquals(expectedTail, segment.outPtsUs)
        assertEquals(expectedTail - pts[20], plan.outputDurationUs)
        assertEquals(expectedTail, plan.sourceDurationUs)
        assertEquals(10, plan.keyframes.size)
        assertEquals(0L, plan.keyframes.first().outputPtsUs)
        assertEquals(pts[29] - pts[20], plan.keyframes.last().outputPtsUs)

        val uncappedDuration = 3_000_000L
        val uncappedCache = buildCache(count, step, uncappedDuration)
        val uncappedKeep = BooleanArray(count) { it in 25..29 }
        val uncappedPlan = EdlCompiler(StubSolver(boxes), StubPresence(uncappedKeep))
            .plan(uncappedCache, emptyList(), config(absentPolicy = AbsentPolicy.TRIM_AV))
        val uncappedSeg = uncappedPlan.segments.single()
        assertEquals(pts[29] + step, uncappedSeg.outPtsUs)
    }

    @Test
    fun `trim av caps vfr cut tail and does not drop frames when mvhd duration is short`() {
        val pts = longArrayOf(0L, 33_333L, 66_666L, 100_000L, 500_000L, 533_333L, 566_666L)
        val duration = 600_000L
        val frames = List(pts.size) { i ->
            FrameDetections(pts[i], listOf(det(BoxPx(390f, 400f, 690f, 1000f))))
        }
        val cache = TrackCache(metadata(duration), embeddingDim = 4, frames = frames)
        val boxes = List(pts.size) { BoxPx(390f, 400f, 690f, 1000f) }
        val keep = booleanArrayOf(true, true, true, true, false, true, true)
        val plan = EdlCompiler(StubSolver(boxes), StubPresence(keep))
            .plan(cache, emptyList(), config(absentPolicy = AbsentPolicy.TRIM_AV))
        assertEquals(2, plan.segments.size)
        val seg0 = plan.segments[0]
        val seg1 = plan.segments[1]
        assertEquals(0L, seg0.inPtsUs)
        assertEquals(pts[3] + 2L * 33_333L, seg0.outPtsUs)
        assertEquals(166_666L, seg0.outPtsUs)
        assertTrue(seg0.outPtsUs < pts[4], "cut tail must not pad dead air up to the next frame")
        assertEquals(pts[5], seg1.inPtsUs)
        assertEquals(pts[6] + 33_333L, seg1.outPtsUs)
        assertTrue(seg0.outPtsUs <= seg1.inPtsUs, "segments must never overlap")
        assertEquals(6, plan.keyframes.size)
        var lastOut = Long.MIN_VALUE
        for (kf in plan.keyframes) {
            assertTrue(kf.outputPtsUs > lastOut)
            lastOut = kf.outputPtsUs
        }

        val shortPts = longArrayOf(0L, 33_333L, 66_666L, 100_000L)
        val shortDuration = 80_000L
        val shortFrames = List(shortPts.size) { i ->
            FrameDetections(shortPts[i], listOf(det(BoxPx(390f, 400f, 690f, 1000f))))
        }
        val shortCache = TrackCache(metadata(shortDuration), embeddingDim = 4, frames = shortFrames)
        val shortBoxes = List(shortPts.size) { BoxPx(390f, 400f, 690f, 1000f) }
        val allKeep = BooleanArray(shortPts.size) { true }
        val shortPlan = EdlCompiler(StubSolver(shortBoxes), StubPresence(allKeep))
            .plan(shortCache, emptyList(), config(absentPolicy = AbsentPolicy.TRIM_AV))
        assertEquals(4, shortPlan.keyframes.size)
        assertEquals(shortPts[3], shortPlan.keyframes.last().sourcePtsUs)
        assertEquals(shortPts[3] + 33_333L, shortPlan.outputDurationUs)
        assertEquals(shortPts[3] + 33_333L, shortPlan.sourceDurationUs)
        assertTrue(shortPlan.segments.single().outPtsUs > shortPts[3])
    }

    @Test
    fun `zero kept frames and empty cache produce a valid single fallback segment`() {
        val count = 10
        val duration = 500_000L
        val cache = buildCache(count, 33_333L, duration)
        val boxes = List(count) { BoxPx(390f, 400f, 690f, 1000f) }
        val allAbsent = BooleanArray(count)
        for (policy in AbsentPolicy.values()) {
            val plan = EdlCompiler(StubSolver(boxes), StubPresence(allAbsent))
                .plan(cache, emptyList(), config(absentPolicy = policy))
            assertEquals(1, plan.segments.size)
            val seg = plan.segments.single()
            assertEquals(0L, seg.inPtsUs)
            assertEquals(duration, seg.outPtsUs)
            assertEquals(0L, seg.outOffsetUs)
            assertEquals(duration, plan.outputDurationUs)
            assertTrue(plan.keyframes.isNotEmpty())
            val expectedMode = if (policy == AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO) {
                FrameRenderMode.FALLBACK_HOLD
            } else {
                FrameRenderMode.FULL_FRAME
            }
            val kf = plan.keyframes.first()
            assertEquals(expectedMode, kf.mode)
            assertEquals(540f, kf.crop.cx, 1e-3f)
            assertEquals(960f, kf.crop.cy, 1e-3f)
            assertEquals(1080f, kf.crop.cw, 1e-3f)
            assertEquals(1920f, kf.crop.ch, 1e-3f)
            assertNull(kf.targetBox)
            val sample = MutableKeyframeSample()
            plan.evaluateOutputInto(0L, sample)
            assertEquals(expectedMode, sample.mode)
            plan.evaluateOutputInto(duration, sample)
            assertEquals(expectedMode, sample.mode)
        }

        val emptyCache = TrackCache(metadata(duration), embeddingDim = 4, frames = emptyList())
        for (policy in AbsentPolicy.values()) {
            val plan = EdlCompiler(StubSolver(emptyList()), StubPresence(BooleanArray(0)))
                .plan(emptyCache, emptyList(), config(absentPolicy = policy))
            assertEquals(1, plan.segments.size)
            assertEquals(duration, plan.outputDurationUs)
            assertTrue(plan.keyframes.isNotEmpty())
        }
    }

    @Test
    fun `snap wide keep audio uses full frame when absent and locked crop when present`() {
        val count = 20
        val step = 33_333L
        val duration = 1_000_000L
        val cache = buildCache(count, step, duration)
        val boxes = List(count) { BoxPx(390f, 400f, 690f, 1000f) }
        val keep = BooleanArray(count) { i -> i in 5..9 || i in 12..14 }
        val pts = LongArray(count) { it * step }

        val plan = EdlCompiler(StubSolver(boxes), StubPresence(keep))
            .plan(cache, emptyList(), config(absentPolicy = AbsentPolicy.SNAP_WIDE_KEEP_AUDIO))
        assertTrue(plan.canDirectCopyAudio)
        assertEquals(1, plan.segments.size)
        val seg = plan.segments.single()
        assertEquals(0L, seg.inPtsUs)
        assertEquals(duration, seg.outPtsUs)
        assertEquals(0L, seg.outOffsetUs)
        assertEquals(duration, plan.outputDurationUs)
        assertEquals(count, plan.keyframes.size)
        var lastOut = Long.MIN_VALUE
        for (i in 0 until count) {
            val kf = plan.keyframes[i]
            assertTrue(kf.outputPtsUs > lastOut)
            lastOut = kf.outputPtsUs
            assertEquals(pts[i], kf.sourcePtsUs)
            assertEquals(pts[i], kf.outputPtsUs)
            if (keep[i]) {
                assertEquals(FrameRenderMode.LOCKED_CROP, kf.mode)
                assertNotNull(kf.targetBox)
                assertCropInBounds(kf.crop, srcW, srcH)
                assertEquals(targetAr, kf.crop.aspectRatio, 1e-3f)
            } else {
                assertEquals(FrameRenderMode.FULL_FRAME, kf.mode)
                assertNull(kf.targetBox)
                assertEquals(540f, kf.crop.cx, 1e-3f)
                assertEquals(960f, kf.crop.cy, 1e-3f)
                assertEquals(1080f, kf.crop.cw, 1e-3f)
                assertEquals(1920f, kf.crop.ch, 1e-3f)
            }
        }

        val redactPlan = EdlCompiler(StubSolver(boxes), StubPresence(keep)).plan(
            cache,
            emptyList(),
            config(
                absentPolicy = AbsentPolicy.SNAP_WIDE_KEEP_AUDIO,
                trackingMode = TrackingMode.INVERSE_REDACT,
            ),
        )
        for (i in 0 until count) {
            val kf = redactPlan.keyframes[i]
            if (keep[i]) {
                assertEquals(FrameRenderMode.REDACT_TARGET, kf.mode)
                assertNotNull(kf.targetBox)
                assertEquals(540f, kf.crop.cx, 1e-3f)
                assertEquals(960f, kf.crop.cy, 1e-3f)
                assertEquals(1080f, kf.crop.cw, 1e-3f)
                assertEquals(1920f, kf.crop.ch, 1e-3f)
            } else {
                assertEquals(FrameRenderMode.FULL_FRAME, kf.mode)
                assertNull(kf.targetBox)
            }
        }
    }

    @Test
    fun `hold fallback keep audio uses fallback hold on absent frames`() {
        val count = 20
        val step = 33_333L
        val duration = 1_000_000L
        val cache = buildCache(count, step, duration)
        val boxes = List(count) { BoxPx(390f, 400f, 690f, 1000f) }
        val keep = BooleanArray(count) { i -> i in 5..9 || i in 12..14 }
        val plan = EdlCompiler(StubSolver(boxes), StubPresence(keep))
            .plan(cache, emptyList(), config(absentPolicy = AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO))
        assertTrue(plan.canDirectCopyAudio)
        assertEquals(1, plan.segments.size)
        assertEquals(duration, plan.outputDurationUs)
        assertEquals(count, plan.keyframes.size)
        for (i in 0 until count) {
            val kf = plan.keyframes[i]
            if (keep[i]) {
                assertEquals(FrameRenderMode.LOCKED_CROP, kf.mode)
                assertNotNull(kf.targetBox)
                assertCropInBounds(kf.crop, srcW, srcH)
            } else {
                assertEquals(FrameRenderMode.FALLBACK_HOLD, kf.mode)
                assertNull(kf.targetBox)
                assertEquals(1080f, kf.crop.cw, 1e-3f)
                assertEquals(1920f, kf.crop.ch, 1e-3f)
            }
        }
        val sample = MutableKeyframeSample()
        val absentOut = plan.keyframes[0].outputPtsUs
        plan.evaluateOutputInto(absentOut, sample)
        assertEquals(FrameRenderMode.FALLBACK_HOLD, sample.mode)
    }

    @Test
    fun `inverse redact keeps full frame crop and emits smoothed target box`() {
        val count = 30
        val step = 33_333L
        val duration = 1_200_000L
        val boxes = List(count) { i ->
            val cx = 380f + i * 8f
            BoxPx(cx - 100f, 500f, cx + 100f, 1000f)
        }
        val cache = buildCache(count, step, duration) { boxes[it] }
        val keep = BooleanArray(count) { it in 5..24 }
        val plan = EdlCompiler(StubSolver(boxes), StubPresence(keep)).plan(
            cache,
            emptyList(),
            config(
                absentPolicy = AbsentPolicy.TRIM_AV,
                trackingMode = TrackingMode.INVERSE_REDACT,
            ),
        )
        assertFalse(plan.canDirectCopyAudio)
        assertEquals(1, plan.segments.size)
        assertEquals(20, plan.keyframes.size)
        var lastOut = Long.MIN_VALUE
        for (kf in plan.keyframes) {
            assertTrue(kf.outputPtsUs > lastOut)
            lastOut = kf.outputPtsUs
            assertEquals(FrameRenderMode.REDACT_TARGET, kf.mode)
            assertEquals(540f, kf.crop.cx, 1e-3f)
            assertEquals(960f, kf.crop.cy, 1e-3f)
            assertEquals(1080f, kf.crop.cw, 1e-3f)
            assertEquals(1920f, kf.crop.ch, 1e-3f)
            val tb = kf.targetBox
            assertNotNull(tb)
            assertEquals(200f, tb!!.width, 0.5f)
            assertEquals(500f, tb.height, 0.5f)
            assertTrue(tb.x1 >= 0f && tb.x2 <= srcW.toFloat())
            assertTrue(tb.y1 >= 0f && tb.y2 <= srcH.toFloat())
        }
        val sample = MutableKeyframeSample()
        plan.evaluateOutputInto(plan.keyframes[5].outputPtsUs, sample)
        assertEquals(FrameRenderMode.REDACT_TARGET, sample.mode)
        assertTrue(sample.hasTargetBox)
        assertEquals(1080f, sample.cropCw, 1e-3f)
        assertEquals(1920f, sample.cropCh, 1e-3f)
    }

    // ---------------------------------------------------------------------
    // PcmSpliceEngine
    // ---------------------------------------------------------------------

    @Test
    fun `pcm engine applies 3ms raised cosine fade in and fade out with stereo parity`() {
        val engine = PcmSpliceEngine(sampleRate = 48_000, channels = 2)
        assertEquals(144, engine.fadeSamples)
        assertEquals(132, PcmSpliceEngine(sampleRate = 44_100, channels = 2).fadeSamples)

        val spans = listOf(
            AudioSampleSpan(inStartFrame = 0L, inEndFrame = 1000L, outStartFrame = 0L, frameCount = 1000L),
            AudioSampleSpan(inStartFrame = 2000L, inEndFrame = 3000L, outStartFrame = 1000L, frameCount = 1000L),
        )
        val frameCount = 2000
        val pcm = ShortArray(frameCount * 2) { 10_000.toShort() }
        engine.applyFadesInPlace(
            pcm = pcm,
            frameCount = frameCount,
            spans = spans,
            currentFrameIndex = 0L,
        )
        fun at(frame: Int, channel: Int = 0): Int = pcm[frame * 2 + channel].toInt()

        assertEquals(10_000, at(0))
        assertEquals(10_000, at(500))
        assertEquals(10_000, at(856))
        assertEquals(0, at(999))
        for (f in 857..999) {
            assertTrue(at(f) <= at(f - 1), "fade-out must be monotonic at frame $f")
        }
        assertEquals(0, at(1000))
        assertEquals(10_000, at(1143))
        assertEquals(10_000, at(1144))
        assertEquals(10_000, at(1500))
        assertEquals(10_000, at(1999))
        for (f in 1001..1143) {
            assertTrue(at(f) >= at(f - 1), "fade-in must be monotonic at frame $f")
        }
        for (f in 0 until frameCount) {
            assertEquals(at(f, 0), at(f, 1), "stereo parity at frame $f")
        }
    }

    @Test
    fun `pcm engine leaves middle samples bit-exact and matches between ShortArray and ByteBuffer`() {
        val engine = PcmSpliceEngine(sampleRate = 48_000, channels = 2)
        val spans = listOf(
            AudioSampleSpan(inStartFrame = 0L, inEndFrame = 1000L, outStartFrame = 0L, frameCount = 1000L),
            AudioSampleSpan(inStartFrame = 2000L, inEndFrame = 3000L, outStartFrame = 1000L, frameCount = 1000L),
        )
        val frameCount = 2000
        val original = ShortArray(frameCount * 2) { idx ->
            val frame = idx / 2
            (((frame % 201) - 100) * 200).toShort()
        }
        val shortBuf = original.copyOf()
        engine.applyFadesInPlace(shortBuf, frameCount, spans, 0L)

        val byteBuf = ByteBuffer.allocate(frameCount * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in original.indices) {
            byteBuf.putShort(i * 2, original[i])
        }
        engine.applyFadesInPlace(byteBuf, frameCount, spans, 0L)
        assertEquals(0, byteBuf.position())
        for (i in original.indices) {
            assertEquals(shortBuf[i].toInt(), byteBuf.getShort(i * 2).toInt(), "buffer parity idx $i")
        }

        for (f in 0..856) {
            for (c in 0..1) {
                assertEquals(original[f * 2 + c].toInt(), shortBuf[f * 2 + c].toInt(), "span0 middle $f")
            }
        }
        for (f in 1143..1999) {
            for (c in 0..1) {
                assertEquals(original[f * 2 + c].toInt(), shortBuf[f * 2 + c].toInt(), "span1 middle $f")
            }
        }
        for (c in 0..1) {
            assertEquals(0, shortBuf[999 * 2 + c].toInt())
            assertEquals(0, shortBuf[1000 * 2 + c].toInt())
        }
        for (f in 0 until frameCount) {
            assertEquals(shortBuf[f * 2].toInt(), shortBuf[f * 2 + 1].toInt(), "stereo parity $f")
        }
    }

    @Test
    fun `pcm engine supports outer fades and clamps fade length on ultra short segments`() {
        val engine = PcmSpliceEngine(sampleRate = 48_000, channels = 2)
        val singleSpan = listOf(AudioSampleSpan(0L, 1000L, 0L, 1000L))
        val pcm = ShortArray(1000 * 2) { 10_000.toShort() }
        engine.applyFadesInPlace(
            pcm = pcm,
            frameCount = 1000,
            spans = singleSpan,
            currentFrameIndex = 0L,
            outerFadeIn = true,
            outerFadeOut = true,
        )
        assertEquals(0, pcm[0].toInt())
        assertEquals(10_000, pcm[143 * 2].toInt())
        assertEquals(10_000, pcm[500 * 2].toInt())
        assertEquals(10_000, pcm[856 * 2].toInt())
        assertEquals(0, pcm[999 * 2].toInt())

        val span100 = listOf(AudioSampleSpan(0L, 100L, 0L, 100L))
        val pcm100 = ShortArray(100 * 2) { 10_000.toShort() }
        engine.applyFadesInPlace(pcm100, 100, span100, 0L, outerFadeIn = true, outerFadeOut = true)
        assertEquals(0, pcm100[0].toInt())
        assertEquals(10_000, pcm100[49 * 2].toInt())
        assertEquals(10_000, pcm100[50 * 2].toInt())
        assertEquals(0, pcm100[99 * 2].toInt())

        val span3 = listOf(AudioSampleSpan(0L, 3L, 0L, 3L))
        val pcm3 = ShortArray(3 * 2) { 10_000.toShort() }
        engine.applyFadesInPlace(pcm3, 3, span3, 0L, outerFadeIn = true, outerFadeOut = true)
        assertEquals(0, pcm3[0].toInt())
        assertEquals(10_000, pcm3[1 * 2].toInt())
        assertEquals(0, pcm3[2 * 2].toInt())
    }

    @Test
    fun `pcm engine master clock sample spans are exact and contiguous`() {
        val segments = listOf(
            EdlSegment(inPtsUs = 0L, outPtsUs = 1_000_000L, outOffsetUs = 0L),
            EdlSegment(inPtsUs = 2_000_000L, outPtsUs = 3_500_000L, outOffsetUs = 1_000_000L),
        )
        val spans = PcmSpliceEngine.buildSampleSpans(segments, 48_000)
        assertEquals(2, spans.size)
        assertEquals(0L, spans[0].inStartFrame)
        assertEquals(48_000L, spans[0].inEndFrame)
        assertEquals(0L, spans[0].outStartFrame)
        assertEquals(48_000L, spans[0].frameCount)
        assertEquals(96_000L, spans[1].inStartFrame)
        assertEquals(168_000L, spans[1].inEndFrame)
        assertEquals(48_000L, spans[1].outStartFrame)
        assertEquals(72_000L, spans[1].frameCount)
        assertEquals(120_000L, spans[1].outEndFrame)
        assertEquals(120_000L, PcmSpliceEngine.totalOutputFrames(spans))
        assertEquals(2_500_000L, PcmSpliceEngine.outputDurationUs(spans, 48_000))
        assertEquals(
            Timebase.samplesToPtsUs(120_000L, 48_000),
            PcmSpliceEngine.outputDurationUs(spans, 48_000),
        )

        val engine = PcmSpliceEngine(sampleRate = 48_000, channels = 2)
        assertEquals(spans, engine.buildSampleSpans(segments))
        assertEquals(2_500_000L, engine.outputDurationUs(spans))

        val fractionalSegments = listOf(
            EdlSegment(inPtsUs = 0L, outPtsUs = 333_333L, outOffsetUs = 0L),
            EdlSegment(inPtsUs = 333_333L, outPtsUs = 999_999L, outOffsetUs = 333_333L),
        )
        val fractionalSpans = PcmSpliceEngine.buildSampleSpans(fractionalSegments, 48_000)
        assertEquals(2, fractionalSpans.size)
        assertEquals(16_000L, fractionalSpans[0].frameCount)
        assertEquals(16_000L, fractionalSpans[1].outStartFrame)
        assertEquals(32_000L, fractionalSpans[1].frameCount)
        val totalFrames = PcmSpliceEngine.totalOutputFrames(fractionalSpans)
        assertEquals(48_000L, totalFrames)
        assertEquals(
            Timebase.samplesToPtsUs(totalFrames, 48_000),
            PcmSpliceEngine.outputDurationUs(fractionalSpans, 48_000),
        )
        assertEquals(1_000_000L, PcmSpliceEngine.outputDurationUs(fractionalSpans, 48_000))

        assertTrue(PcmSpliceEngine.buildSampleSpans(emptyList(), 48_000).isEmpty())
        assertEquals(0L, PcmSpliceEngine.totalOutputFrames(emptyList()))
        assertEquals(0L, PcmSpliceEngine.outputDurationUs(emptyList(), 48_000))
    }

    @Test
    fun `pcm engine splices source frames with boundary fades and supports in-place compaction`() {
        val engine = PcmSpliceEngine(sampleRate = 48_000, channels = 2)
        val sourceFrames = 3000
        val input = ShortArray(sourceFrames * 2) { idx ->
            val frame = idx / 2
            (frame + 1).toShort()
        }
        val spans = listOf(
            AudioSampleSpan(inStartFrame = 0L, inEndFrame = 1000L, outStartFrame = 0L, frameCount = 1000L),
            AudioSampleSpan(inStartFrame = 2000L, inEndFrame = 3000L, outStartFrame = 1000L, frameCount = 1000L),
        )
        val out = ShortArray(2000 * 2)
        engine.spliceInto(
            input = input,
            inputStartFrame = 0L,
            output = out,
            outputStartFrame = 0L,
            frameCount = 2000,
            spans = spans,
        )
        fun outAt(frame: Int, channel: Int = 0): Int = out[frame * 2 + channel].toInt()
        assertEquals(501, outAt(500))
        assertEquals(0, outAt(999))
        assertEquals(0, outAt(1000))
        assertEquals(2144, outAt(1143))
        assertEquals(2501, outAt(1500))
        assertEquals(3000, outAt(1999))
        for (f in 0 until 2000) {
            assertEquals(outAt(f, 0), outAt(f, 1), "splice stereo parity $f")
        }

        val inPlace = input.copyOf()
        engine.spliceInto(
            input = inPlace,
            inputStartFrame = 0L,
            output = inPlace,
            outputStartFrame = 0L,
            frameCount = 2000,
            spans = spans,
        )
        for (i in 0 until 2000 * 2) {
            assertEquals(out[i].toInt(), inPlace[i].toInt(), "in-place compaction idx $i")
        }

        val inputBb = ByteBuffer.allocate(sourceFrames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in input.indices) {
            inputBb.putShort(i * 2, input[i])
        }
        val outBb = ByteBuffer.allocate(2000 * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        engine.spliceInto(
            input = inputBb,
            inputStartFrame = 0L,
            output = outBb,
            outputStartFrame = 0L,
            frameCount = 2000,
            spans = spans,
        )
        for (i in 0 until 2000 * 2) {
            assertEquals(out[i].toInt(), outBb.getShort(i * 2).toInt(), "bytebuffer splice idx $i")
        }

        val shiftedInput = input.copyOfRange(2000 * 2, sourceFrames * 2)
        val shiftedOut = ShortArray(1000 * 2)
        engine.spliceInto(
            input = shiftedInput,
            inputStartFrame = 2000L,
            output = shiftedOut,
            outputStartFrame = 1000L,
            frameCount = 1000,
            spans = spans,
        )
        for (i in 0 until 1000 * 2) {
            assertEquals(out[1000 * 2 + i].toInt(), shiftedOut[i].toInt(), "shifted input splice idx $i")
        }
    }
}
