package app.snapshot.ml

import app.snapshot.model.BoxPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MlPipelineTest {

    private fun writeYoloBox(
        raw: FloatArray,
        numChannels: Int,
        numBoxes: Int,
        boxIndex: Int,
        channelsFirst: Boolean,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        classScores: Map<Int, Float>,
    ) {
        fun set(channel: Int, value: Float) {
            val index = if (channelsFirst) {
                channel * numBoxes + boxIndex
            } else {
                boxIndex * numChannels + channel
            }
            raw[index] = value
        }
        set(0, cx)
        set(1, cy)
        set(2, w)
        set(3, h)
        for ((classId, score) in classScores) {
            set(4 + classId, score)
        }
    }

    private fun letterbox1080x1920(): LetterboxTransform =
        LetterboxTransform.compute(srcW = 1080, srcH = 1920, inputSize = 480)

    @Test
    fun `letterbox compute handles portrait and landscape sources`() {
        val portrait = letterbox1080x1920()
        assertEquals(0.25f, portrait.scale, 1e-6f)
        assertEquals(105f, portrait.padX, 1e-4f)
        assertEquals(0f, portrait.padY, 1e-4f)

        val landscape = LetterboxTransform.compute(srcW = 1920, srcH = 1080, inputSize = 480)
        assertEquals(0.25f, landscape.scale, 1e-6f)
        assertEquals(0f, landscape.padX, 1e-4f)
        assertEquals(105f, landscape.padY, 1e-4f)
    }

    @Test
    fun `parseYoloOutput unscales normalized channels-first tensor`() {
        val lb = letterbox1080x1920()
        val numChannels = 84
        val numBoxes = 16
        val inputSize = 480
        val raw = FloatArray(numChannels * numBoxes)
        // Source box (240, 480, 540, 1440) -> letterbox input cx=202.5, cy=240, w=75, h=240.
        writeYoloBox(
            raw = raw,
            numChannels = numChannels,
            numBoxes = numBoxes,
            boxIndex = 3,
            channelsFirst = true,
            cx = 202.5f / inputSize,
            cy = 240f / inputSize,
            w = 75f / inputSize,
            h = 240f / inputSize,
            classScores = mapOf(0 to 0.92f, 7 to 0.10f),
        )

        val dets = YoloDetector.parseYoloOutput(
            raw = raw,
            numChannels = numChannels,
            numBoxes = numBoxes,
            channelsFirst = true,
            letterbox = lb,
            confThreshold = 0.35f,
        )
        assertEquals(1, dets.size)
        val det = dets[0]
        assertEquals(0, det.classId)
        assertEquals(0.92f, det.confidence, 1e-5f)
        assertEquals(240f, det.box.x1, 0.5f)
        assertEquals(480f, det.box.y1, 0.5f)
        assertEquals(540f, det.box.x2, 0.5f)
        assertEquals(1440f, det.box.y2, 0.5f)
    }

    @Test
    fun `parseYoloOutput unscales pixel channels-last tensor`() {
        val lb = letterbox1080x1920()
        val numChannels = 84
        val numBoxes = 16
        val raw = FloatArray(numChannels * numBoxes)
        writeYoloBox(
            raw = raw,
            numChannels = numChannels,
            numBoxes = numBoxes,
            boxIndex = 5,
            channelsFirst = false,
            cx = 202.5f,
            cy = 240f,
            w = 75f,
            h = 240f,
            classScores = mapOf(2 to 0.88f),
        )

        val dets = YoloDetector.parseYoloOutput(
            raw = raw,
            numChannels = numChannels,
            numBoxes = numBoxes,
            channelsFirst = false,
            letterbox = lb,
            confThreshold = 0.35f,
        )
        assertEquals(1, dets.size)
        val det = dets[0]
        assertEquals(2, det.classId)
        assertEquals(0.88f, det.confidence, 1e-5f)
        assertEquals(240f, det.box.x1, 0.5f)
        assertEquals(480f, det.box.y1, 0.5f)
        assertEquals(540f, det.box.x2, 0.5f)
        assertEquals(1440f, det.box.y2, 0.5f)
    }

    @Test
    fun `parseYoloOutput supports class-agnostic and class-filtered modes`() {
        val lb = letterbox1080x1920()
        val numChannels = 84
        val numBoxes = 8
        val raw = FloatArray(numChannels * numBoxes)
        writeYoloBox(
            raw = raw,
            numChannels = numChannels,
            numBoxes = numBoxes,
            boxIndex = 1,
            channelsFirst = true,
            cx = 202.5f,
            cy = 240f,
            w = 75f,
            h = 240f,
            classScores = mapOf(2 to 0.80f, 5 to 0.60f),
        )

        val allClasses = YoloDetector.parseYoloOutput(
            raw, numChannels, numBoxes, channelsFirst = true,
            letterbox = lb, confThreshold = 0.35f, classFilter = null,
        )
        assertEquals(1, allClasses.size)
        assertEquals(2, allClasses[0].classId)
        assertEquals(0.80f, allClasses[0].confidence, 1e-5f)

        val onlyFive = YoloDetector.parseYoloOutput(
            raw, numChannels, numBoxes, channelsFirst = true,
            letterbox = lb, confThreshold = 0.35f, classFilter = 5,
        )
        assertEquals(1, onlyFive.size)
        assertEquals(5, onlyFive[0].classId)
        assertEquals(0.60f, onlyFive[0].confidence, 1e-5f)

        val missingClass = YoloDetector.parseYoloOutput(
            raw, numChannels, numBoxes, channelsFirst = true,
            letterbox = lb, confThreshold = 0.35f, classFilter = 9,
        )
        assertTrue(missingClass.isEmpty())

        val filteredBelowThreshold = YoloDetector.parseYoloOutput(
            raw, numChannels, numBoxes, channelsFirst = true,
            letterbox = lb, confThreshold = 0.70f, classFilter = 5,
        )
        assertTrue(filteredBelowThreshold.isEmpty())
    }

    @Test
    fun `parseYoloOutput applies per-class greedy NMS in descending score order`() {
        val lb = letterbox1080x1920()
        val numChannels = 84
        val numBoxes = 16
        val raw = FloatArray(numChannels * numBoxes)

        // High-score box A: source (240, 480, 540, 1440).
        writeYoloBox(
            raw, numChannels, numBoxes, 0, true,
            cx = 202.5f, cy = 240f, w = 75f, h = 240f,
            classScores = mapOf(0 to 0.90f),
        )
        // Overlapping box B (same class, IoU ~0.81) must be suppressed.
        writeYoloBox(
            raw, numChannels, numBoxes, 1, true,
            cx = 202.5f, cy = 240f, w = 65f, h = 225f,
            classScores = mapOf(0 to 0.70f),
        )
        // Distant box C (same class) must survive.
        writeYoloBox(
            raw, numChannels, numBoxes, 2, true,
            cx = 295f, cy = 125f, w = 50f, h = 100f,
            classScores = mapOf(0 to 0.80f),
        )
        // Overlapping box D of a different class survives per-class NMS.
        writeYoloBox(
            raw, numChannels, numBoxes, 3, true,
            cx = 202.5f, cy = 240f, w = 65f, h = 225f,
            classScores = mapOf(1 to 0.65f),
        )

        val dets = YoloDetector.parseYoloOutput(
            raw, numChannels, numBoxes, channelsFirst = true,
            letterbox = lb, confThreshold = 0.35f, iouThreshold = 0.45f,
        )
        assertEquals(3, dets.size)
        assertEquals(0.90f, dets[0].confidence, 1e-5f)
        assertEquals(0, dets[0].classId)
        assertEquals(0.80f, dets[1].confidence, 1e-5f)
        assertEquals(0, dets[1].classId)
        assertEquals(0.65f, dets[2].confidence, 1e-5f)
        assertEquals(1, dets[2].classId)
        assertEquals(240f, dets[0].box.x1, 0.5f)
        assertEquals(540f, dets[0].box.x2, 0.5f)
    }

    @Test
    fun `parseYoloOutput clamps edge boxes and drops padding-only boxes`() {
        val lb = letterbox1080x1920()
        val numChannels = 84
        val numBoxes = 8
        val raw = FloatArray(numChannels * numBoxes)

        // Input-space box x in [0, 200], y in [0, 100] -> source x in [-420, 380], y in [0, 400].
        writeYoloBox(
            raw, numChannels, numBoxes, 0, true,
            cx = 100f, cy = 50f, w = 200f, h = 100f,
            classScores = mapOf(0 to 0.90f),
        )
        // Input-space box entirely inside the left letterbox pad (x in [0, 50] < padX=105).
        writeYoloBox(
            raw, numChannels, numBoxes, 1, true,
            cx = 25f, cy = 150f, w = 50f, h = 100f,
            classScores = mapOf(0 to 0.85f),
        )

        val dets = YoloDetector.parseYoloOutput(
            raw, numChannels, numBoxes, channelsFirst = true,
            letterbox = lb, confThreshold = 0.35f,
        )
        assertEquals(1, dets.size)
        val box = dets[0].box
        assertEquals(0f, box.x1, 1e-3f)
        assertEquals(0f, box.y1, 1e-3f)
        assertEquals(380f, box.x2, 0.5f)
        assertEquals(400f, box.y2, 0.5f)
    }

    @Test
    fun `computeTripletCrops uses adaptive ratios for standing and seated boxes`() {
        val frameW = 1080
        val frameH = 1920

        // Standing: bw/bh = 60/200 = 0.30.
        val standing = OsNetEmbedder.computeTripletCrops(
            BoxPx(100f, 100f, 160f, 300f),
            frameW,
            frameH,
        )
        assertEquals(107.2f, standing.upper.x1, 1e-3f)
        assertEquals(152.8f, standing.upper.x2, 1e-3f)
        assertEquals(100f, standing.upper.y1, 1e-3f)
        assertEquals(212f, standing.upper.y2, 1e-3f)
        assertEquals(107.2f, standing.head.x1, 1e-3f)
        assertEquals(152.8f, standing.head.x2, 1e-3f)
        assertEquals(100f, standing.head.y1, 1e-3f)
        assertEquals(156f, standing.head.y2, 1e-3f)
        assertEquals(BoxPx(100f, 100f, 160f, 300f), standing.full)

        // Seated: bw/bh = 130/200 = 0.65.
        val seated = OsNetEmbedder.computeTripletCrops(
            BoxPx(100f, 100f, 230f, 300f),
            frameW,
            frameH,
        )
        assertEquals(115.6f, seated.upper.x1, 1e-3f)
        assertEquals(214.4f, seated.upper.x2, 1e-3f)
        assertEquals(270f, seated.upper.y2, 1e-3f)
        assertEquals(184f, seated.head.y2, 1e-3f)
        assertEquals(BoxPx(100f, 100f, 230f, 300f), seated.full)
    }

    @Test
    fun `computeTripletCrops falls back to full width and clamps to frame edges`() {
        val tiny = OsNetEmbedder.computeTripletCrops(
            BoxPx(50f, 50f, 55f, 150f),
            1080,
            1920,
        )
        assertEquals(50f, tiny.upper.x1, 1e-3f)
        assertEquals(55f, tiny.upper.x2, 1e-3f)
        assertEquals(106f, tiny.upper.y2, 1e-3f)

        val clamped = OsNetEmbedder.computeTripletCrops(
            BoxPx(-20f, 120f, 40f, 220f),
            100,
            150,
        )
        for (box in listOf(clamped.upper, clamped.head, clamped.full)) {
            assertTrue(box.x1 >= 0f && box.y1 >= 0f)
            assertTrue(box.x2 <= 100f && box.y2 <= 150f)
            assertTrue(box.x2 >= box.x1 && box.y2 >= box.y1)
        }
        assertEquals(0f, clamped.full.x1, 1e-3f)
        assertEquals(40f, clamped.full.x2, 1e-3f)
        assertEquals(150f, clamped.full.y2, 1e-3f)
        assertEquals(150f, clamped.upper.y2, 1e-3f)
        assertEquals(150f, clamped.head.y2, 1e-3f)

        val outside = OsNetEmbedder.computeTripletCrops(
            BoxPx(200f, 300f, 260f, 400f),
            100,
            150,
        )
        assertEquals(100f, outside.upper.x1, 1e-3f)
        assertEquals(100f, outside.upper.x2, 1e-3f)
        assertEquals(150f, outside.upper.y1, 1e-3f)
        assertEquals(150f, outside.upper.y2, 1e-3f)
        assertEquals(0f, outside.full.width, 1e-3f)
        assertEquals(0f, outside.full.height, 1e-3f)
    }

    @Test
    fun `shouldEmbed embeds first three appearances then rate limits by ptsUs`() {
        assertTrue(OsNetEmbedder.shouldEmbed(1, 0L, null, 0))
        assertTrue(OsNetEmbedder.shouldEmbed(1, 10_000L, 0L, 1))
        assertTrue(OsNetEmbedder.shouldEmbed(1, 20_000L, 10_000L, 2))

        assertFalse(OsNetEmbedder.shouldEmbed(1, 169_999L, 20_000L, 3))
        assertTrue(OsNetEmbedder.shouldEmbed(1, 170_000L, 20_000L, 3))
        assertFalse(OsNetEmbedder.shouldEmbed(1, 100_000L, 100_000L, 4))
        assertFalse(OsNetEmbedder.shouldEmbed(1, 50_000L, 100_000L, 4))
        assertTrue(OsNetEmbedder.shouldEmbed(2, 1_000_000L, null, 5))
    }

    @Test
    fun `shouldEmbedSmart adapts cadence between solo and multi-subject frames`() {
        assertTrue(OsNetEmbedder.shouldEmbedSmart(1, 0L, null, 0, hasCompetingTracks = false))
        assertTrue(OsNetEmbedder.shouldEmbedSmart(1, 100_000L, 0L, 1, hasCompetingTracks = false))
        // Solo cruise waits 1.0s after the first 2 appearances.
        assertFalse(OsNetEmbedder.shouldEmbedSmart(1, 900_000L, 100_000L, 2, hasCompetingTracks = false))
        assertTrue(OsNetEmbedder.shouldEmbedSmart(1, 1_100_000L, 100_000L, 2, hasCompetingTracks = false))
        // Multi-subject scenes embed at 400ms cadence.
        assertFalse(OsNetEmbedder.shouldEmbedSmart(1, 499_999L, 100_000L, 2, hasCompetingTracks = true))
        assertTrue(OsNetEmbedder.shouldEmbedSmart(1, 500_000L, 100_000L, 2, hasCompetingTracks = true))
    }

    @Test
    fun `OnlineAssocTracker maintains stable ids across irregular VFR timestamps`() {
        val tracker = OnlineAssocTracker()
        val times = longArrayOf(0L, 25_000L, 85_000L, 118_000L)
        var assignedId = -1
        for (ptsUs in times) {
            // Constant velocity: 1000 px/s = 1 px per ms, starting at x1 = 100.
            val x1 = 100f + ptsUs / 1_000f
            val detection = RawDetection(
                classId = 0,
                box = BoxPx(x1, 100f, x1 + 100f, 300f),
                confidence = 0.90f,
            )
            val out = tracker.update(ptsUs, listOf(detection))
            assertEquals(1, out.size)
            val tracked = out[0]
            assertEquals(detection.box, tracked.box)
            assertEquals(0, tracked.classId)
            assertEquals(0.90f, tracked.confidence, 1e-5f)
            if (assignedId == -1) {
                assignedId = tracked.trackId
            } else {
                assertEquals(assignedId, tracked.trackId)
            }
        }
        assertTrue(assignedId > 0)
    }

    @Test
    fun `OnlineAssocTracker keeps crossing tracks separate`() {
        val tracker = OnlineAssocTracker()
        var idA = -1
        var idB = -1
        for (step in 0 until 12) {
            val ptsUs = step * 33_000L
            val delta = ptsUs / 1_000f
            val ax = 100f + delta
            val bx = 700f - delta
            val detections = listOf(
                RawDetection(0, BoxPx(ax, 100f, ax + 120f, 200f), 0.90f),
                RawDetection(0, BoxPx(bx, 350f, bx + 120f, 450f), 0.90f),
            )
            val out = tracker.update(ptsUs, detections)
            assertEquals(2, out.size)
            val trackedA = out.first { it.box.y1 < 250f }
            val trackedB = out.first { it.box.y1 > 250f }
            if (idA == -1) {
                idA = trackedA.trackId
                idB = trackedB.trackId
            } else {
                assertEquals(idA, trackedA.trackId)
                assertEquals(idB, trackedB.trackId)
            }
            assertTrue(idA != idB)
        }
    }

    @Test
    fun `OnlineAssocTracker recovers a brief 200ms drop`() {
        val tracker = OnlineAssocTracker()
        val first = tracker.update(
            0L,
            listOf(RawDetection(0, BoxPx(100f, 100f, 200f, 300f), 0.90f)),
        )
        val id = first[0].trackId

        val second = tracker.update(
            33_000L,
            listOf(RawDetection(0, BoxPx(116.5f, 100f, 216.5f, 300f), 0.90f)),
        )
        assertEquals(id, second[0].trackId)
        val third = tracker.update(
            66_000L,
            listOf(RawDetection(0, BoxPx(133f, 100f, 233f, 300f), 0.90f)),
        )
        assertEquals(id, third[0].trackId)

        for (ptsUs in longArrayOf(99_000L, 132_000L, 165_000L, 198_000L, 231_000L)) {
            assertTrue(tracker.update(ptsUs, emptyList()).isEmpty())
        }
        val recovered = tracker.update(
            266_000L,
            listOf(RawDetection(0, BoxPx(233f, 100f, 333f, 300f), 0.90f)),
        )
        assertEquals(1, recovered.size)
        assertEquals(id, recovered[0].trackId)
    }

    @Test
    fun `OnlineAssocTracker evicts lost tracks strictly after maxAgeUs`() {
        val box = BoxPx(100f, 100f, 200f, 300f)

        val boundaryTracker = OnlineAssocTracker()
        val boundaryId = boundaryTracker.update(
            0L,
            listOf(RawDetection(0, box, 0.90f)),
        )[0].trackId
        val atBoundary = boundaryTracker.update(
            1_000_000L,
            listOf(RawDetection(0, box, 0.90f)),
        )
        assertEquals(boundaryId, atBoundary[0].trackId)

        val tracker = OnlineAssocTracker()
        val id = tracker.update(0L, listOf(RawDetection(0, box, 0.90f)))[0].trackId
        assertTrue(tracker.update(900_000L, emptyList()).isEmpty())
        val recovered = tracker.update(950_000L, listOf(RawDetection(0, box, 0.90f)))
        assertEquals(id, recovered[0].trackId)

        val afterMaxAge = tracker.update(
            950_000L + 1_000_001L,
            listOf(RawDetection(0, box, 0.90f)),
        )
        assertEquals(1, afterMaxAge.size)
        assertTrue(afterMaxAge[0].trackId != id)
    }

    @Test
    fun `OnlineAssocTracker stage two matches low-confidence detections and drops noise`() {
        val tracker = OnlineAssocTracker()
        val box = BoxPx(100f, 100f, 200f, 300f)
        val id = tracker.update(0L, listOf(RawDetection(0, box, 0.90f)))[0].trackId

        val low = tracker.update(33_000L, listOf(RawDetection(0, box, 0.30f)))
        assertEquals(1, low.size)
        assertEquals(id, low[0].trackId)
        assertEquals(0.30f, low[0].confidence, 1e-5f)

        val farBox = BoxPx(700f, 700f, 800f, 900f)
        assertTrue(tracker.update(66_000L, listOf(RawDetection(0, farBox, 0.30f))).isEmpty())
        assertTrue(tracker.update(99_000L, listOf(RawDetection(0, box, 0.20f))).isEmpty())

        val created = tracker.update(132_000L, listOf(RawDetection(0, farBox, 0.80f)))
        assertEquals(1, created.size)
        assertTrue(created[0].trackId != id)
    }

    @Test
    fun `OnlineAssocTracker enforces separate stage one and stage two IoU thresholds`() {
        val box = BoxPx(100f, 100f, 200f, 300f)
        // Shift by 53.846 px -> IoU = 0.30 (between stage-1 0.25 and stage-2 0.40).
        val shifted = BoxPx(153.846f, 100f, 253.846f, 300f)

        val highTracker = OnlineAssocTracker()
        val highId = highTracker.update(0L, listOf(RawDetection(0, box, 0.90f)))[0].trackId
        val highOut = highTracker.update(33_000L, listOf(RawDetection(0, shifted, 0.90f)))
        assertEquals(highId, highOut[0].trackId)

        val lowTracker = OnlineAssocTracker()
        lowTracker.update(0L, listOf(RawDetection(0, box, 0.90f)))
        val lowOut = lowTracker.update(33_000L, listOf(RawDetection(0, shifted, 0.30f)))
        assertTrue(lowOut.isEmpty())
    }

    @Test
    fun `OnlineAssocTracker matches higher-confidence detection first regardless of input order`() {
        val trackBox = BoxPx(100f, 100f, 200f, 300f)
        val competingBox = BoxPx(110f, 100f, 210f, 300f)
        val highDetection = RawDetection(0, trackBox, 0.95f)
        val lowDetection = RawDetection(0, competingBox, 0.50f)

        for (lowFirst in listOf(true, false)) {
            val tracker = OnlineAssocTracker()
            val existingId = tracker.update(
                0L,
                listOf(RawDetection(0, trackBox, 0.90f)),
            )[0].trackId
            val detections = if (lowFirst) {
                listOf(lowDetection, highDetection)
            } else {
                listOf(highDetection, lowDetection)
            }
            val out = tracker.update(33_000L, detections)
            assertEquals(2, out.size)
            val highOut = out.first { it.confidence == 0.95f }
            val lowOut = out.first { it.confidence == 0.50f }
            assertEquals(existingId, highOut.trackId)
            assertTrue(lowOut.trackId != existingId)
        }
    }

    @Test
    fun `OnlineAssocTracker keeps overlapping different-class boxes on distinct track ids`() {
        val personBox = BoxPx(100f, 100f, 200f, 300f)
        val objectBox = BoxPx(110f, 100f, 210f, 300f)
        val tracker = OnlineAssocTracker()
        val first = tracker.update(
            0L,
            listOf(
                RawDetection(0, personBox, 0.90f),
                RawDetection(1, objectBox, 0.90f),
            ),
        )
        assertEquals(2, first.size)
        val personId = first[0].trackId
        val objectId = first[1].trackId
        assertTrue(personId != objectId)

        val second = tracker.update(
            33_000L,
            listOf(
                RawDetection(1, objectBox, 0.90f),
                RawDetection(0, personBox, 0.90f),
            ),
        )
        assertEquals(2, second.size)
        assertEquals(objectId, second[0].trackId)
        assertEquals(personId, second[1].trackId)

        val otherTracker = OnlineAssocTracker()
        val onlyPersonId = otherTracker.update(
            0L,
            listOf(RawDetection(0, personBox, 0.90f)),
        )[0].trackId
        val intruder = otherTracker.update(
            33_000L,
            listOf(RawDetection(1, objectBox, 0.90f)),
        )
        assertEquals(1, intruder.size)
        assertTrue(intruder[0].trackId != onlyPersonId)
    }

    @Test
    fun `OnlineAssocTracker rejects non-monotonic ptsUs`() {
        val tracker = OnlineAssocTracker()
        tracker.update(100_000L, emptyList())
        try {
            tracker.update(100_000L, emptyList())
            fail("Expected IllegalArgumentException for non-monotonic ptsUs")
        } catch (_: IllegalArgumentException) {
        }
    }
}
