package app.snapshot.engine

import app.snapshot.model.AnomalyKind
import app.snapshot.model.BoxPx
import app.snapshot.model.Detection
import app.snapshot.model.EmbeddingTriplet
import app.snapshot.model.Float16
import app.snapshot.model.FrameDetections
import app.snapshot.model.PipelineConfig
import app.snapshot.model.PresenceState
import app.snapshot.model.SolvedTrack
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TrackCache
import app.snapshot.model.VideoMetadata
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PresenceAndSolverTest {

    // ---------------------------------------------------------------------
    // PresenceStateMachine tests
    // ---------------------------------------------------------------------

    @Test
    fun emptySolvedTrackReturnsEmptyPresenceTimeline() {
        val timeline = PresenceStateMachine().evaluate(
            solvedTrack(LongArray(0), emptyList()),
            PipelineConfig(),
        )
        assertArrayEquals(LongArray(0), timeline.ptsUs)
        assertTrue(timeline.states.isEmpty())
        assertArrayEquals(BooleanArray(0), timeline.keepMask)
        assertTrue(timeline.heldBoxes.isEmpty())
    }

    @Test
    fun vfrGraceHoldRecoveryAndExpiryUsePtsUsNotFrameCount() {
        val ptsUs = longArrayOf(0L, 28_000L, 73_000L, 106_000L, 186_000L, 266_000L, 346_000L)
        val b0 = presenceBox(0)
        val b1 = presenceBox(1)
        val b3 = presenceBox(3)
        val b6 = presenceBox(6)
        val boxes = listOf<BoxPx?>(b0, b1, null, b3, null, null, b6)
        val config = PipelineConfig(
            acquireHoldUs = 0L,
            graceHoldUs = 100_000L,
            minSegmentDurationUs = 0L,
        )

        val timeline = PresenceStateMachine().evaluate(solvedTrack(ptsUs, boxes), config)

        assertEquals(
            listOf(
                PresenceState.LOCKED,
                PresenceState.LOCKED,
                PresenceState.GRACE_HOLD,
                PresenceState.LOCKED,
                PresenceState.ABSENT,
                PresenceState.ABSENT,
                PresenceState.LOCKED,
            ),
            timeline.states,
        )
        assertArrayEquals(
            booleanArrayOf(true, true, true, true, false, false, true),
            timeline.keepMask,
        )
        assertEquals(
            listOf<BoxPx?>(b0, b1, b1, b3, null, null, b6),
            timeline.heldBoxes,
        )
    }

    @Test
    fun vfrGraceHoldOvershootGoesDirectlyAbsentEvenIfTargetReturns() {
        val ptsUs = longArrayOf(0L, 150_000L, 300_000L)
        val b0 = presenceBox(0)
        val b2 = presenceBox(2)
        val config = PipelineConfig(
            acquireHoldUs = 0L,
            graceHoldUs = 100_000L,
            minSegmentDurationUs = 0L,
        )

        val timeline = PresenceStateMachine().evaluate(
            solvedTrack(ptsUs, listOf(b0, null, b2)),
            config,
        )

        assertEquals(
            listOf(
                PresenceState.LOCKED,
                PresenceState.ABSENT,
                PresenceState.LOCKED,
            ),
            timeline.states,
        )
        assertArrayEquals(booleanArrayOf(true, false, true), timeline.keepMask)
        assertEquals(listOf<BoxPx?>(b0, null, b2), timeline.heldBoxes)
    }

    @Test
    fun acquireHoldRetroactivelyKeepsSpanAndResetsOnDrop() {
        val config = PipelineConfig(
            acquireHoldUs = 90_000L,
            graceHoldUs = 0L,
            minSegmentDurationUs = 0L,
        )

        val ptsA = longArrayOf(0L, 45_000L, 100_000L, 145_000L)
        val b0 = presenceBox(0)
        val b1 = presenceBox(1)
        val b2 = presenceBox(2)
        val timelineA = PresenceStateMachine().evaluate(
            solvedTrack(ptsA, listOf(b0, b1, b2, null)),
            config,
        )
        assertEquals(
            listOf(
                PresenceState.ACQUIRING,
                PresenceState.ACQUIRING,
                PresenceState.LOCKED,
                PresenceState.ABSENT,
            ),
            timelineA.states,
        )
        assertArrayEquals(booleanArrayOf(true, true, true, false), timelineA.keepMask)
        assertEquals(listOf<BoxPx?>(b0, b1, b2, null), timelineA.heldBoxes)

        val ptsB = longArrayOf(0L, 45_000L, 60_000L, 120_000L)
        val c2 = presenceBox(2)
        val c3 = presenceBox(3)
        val timelineB = PresenceStateMachine().evaluate(
            solvedTrack(ptsB, listOf(presenceBox(0), null, c2, c3)),
            config,
        )
        assertEquals(
            listOf(
                PresenceState.ABSENT,
                PresenceState.ABSENT,
                PresenceState.ABSENT,
                PresenceState.ABSENT,
            ),
            timelineB.states,
        )
        assertArrayEquals(booleanArrayOf(false, false, false, false), timelineB.keepMask)
        assertEquals(listOf<BoxPx?>(null, null, null, null), timelineB.heldBoxes)
    }

    @Test
    fun trailingGraceHoldAndTrailingAcquireAreRetroactivelyCleared() {
        val gracePts = longArrayOf(0L, 50_000L, 90_000L, 140_000L)
        val g0 = presenceBox(0)
        val g1 = presenceBox(1)
        val graceConfig = PipelineConfig(
            acquireHoldUs = 0L,
            graceHoldUs = 100_000L,
            minSegmentDurationUs = 0L,
        )
        val graceTimeline = PresenceStateMachine().evaluate(
            solvedTrack(gracePts, listOf(g0, g1, null, null)),
            graceConfig,
        )
        assertEquals(
            listOf(
                PresenceState.LOCKED,
                PresenceState.LOCKED,
                PresenceState.ABSENT,
                PresenceState.ABSENT,
            ),
            graceTimeline.states,
        )
        assertArrayEquals(
            booleanArrayOf(true, true, false, false),
            graceTimeline.keepMask,
        )
        assertEquals(listOf<BoxPx?>(g0, g1, null, null), graceTimeline.heldBoxes)

        val acquirePts = longArrayOf(0L, 50_000L, 90_000L)
        val acquireConfig = PipelineConfig(
            acquireHoldUs = 100_000L,
            graceHoldUs = 100_000L,
            minSegmentDurationUs = 0L,
        )
        val acquireTimeline = PresenceStateMachine().evaluate(
            solvedTrack(acquirePts, listOf(presenceBox(0), presenceBox(1), null)),
            acquireConfig,
        )
        assertEquals(
            listOf(
                PresenceState.ABSENT,
                PresenceState.ABSENT,
                PresenceState.ABSENT,
            ),
            acquireTimeline.states,
        )
        assertArrayEquals(
            booleanArrayOf(false, false, false),
            acquireTimeline.keepMask,
        )
        assertEquals(listOf<BoxPx?>(null, null, null), acquireTimeline.heldBoxes)
    }

    @Test
    fun microSegmentPruningIsDurationBasedOnPtsUs() {
        val ptsUs = longArrayOf(
            0L, 150_000L, 300_000L,
            500_000L,
            520_000L, 540_000L, 560_000L, 580_000L, 600_000L,
            620_000L, 640_000L, 660_000L, 680_000L, 700_000L,
        )
        val boxes = listOf<BoxPx?>(
            presenceBox(0), presenceBox(1), presenceBox(2),
            null,
            presenceBox(4), presenceBox(5), presenceBox(6), presenceBox(7), presenceBox(8),
            presenceBox(9), presenceBox(10), presenceBox(11), presenceBox(12), presenceBox(13),
        )
        val config = PipelineConfig(
            acquireHoldUs = 0L,
            graceHoldUs = 0L,
            minSegmentDurationUs = 250_000L,
        )

        val timeline = PresenceStateMachine().evaluate(solvedTrack(ptsUs, boxes), config)

        // First segment: 3 frames over 320ms -> kept despite low frame count.
        // Second segment: 10 frames over 200ms -> pruned despite high frame count.
        assertArrayEquals(
            booleanArrayOf(
                true, true, true,
                false,
                false, false, false, false, false,
                false, false, false, false, false,
            ),
            timeline.keepMask,
        )
        assertEquals(presenceBox(0), timeline.heldBoxes[0])
        assertNull(timeline.heldBoxes[4])
        for (i in 0..2) assertEquals(PresenceState.LOCKED, timeline.states[i])
        for (i in 3..13) assertEquals(PresenceState.ABSENT, timeline.states[i])
    }

    @Test
    fun microSegmentPruningKeepsLongestSegmentWhenAllWouldBePruned() {
        val ptsUs = longArrayOf(
            0L, 50_000L, 100_000L, 150_000L,
            200_000L,
            250_000L, 300_000L, 350_000L, 400_000L,
        )
        val boxes = listOf<BoxPx?>(
            presenceBox(0), presenceBox(1), presenceBox(2), null,
            null,
            presenceBox(5), presenceBox(6), presenceBox(7), presenceBox(8),
        )
        val config = PipelineConfig(
            acquireHoldUs = 0L,
            graceHoldUs = 0L,
            minSegmentDurationUs = 250_000L,
        )

        val timeline = PresenceStateMachine().evaluate(solvedTrack(ptsUs, boxes), config)

        assertArrayEquals(
            booleanArrayOf(
                false, false, false, false,
                false,
                true, true, true, true,
            ),
            timeline.keepMask,
        )
        assertNull(timeline.heldBoxes[0])
        assertEquals(presenceBox(5), timeline.heldBoxes[5])
        assertEquals(presenceBox(8), timeline.heldBoxes[8])
        for (i in 0..4) assertEquals(PresenceState.ABSENT, timeline.states[i])
        for (i in 5..8) assertEquals(PresenceState.LOCKED, timeline.states[i])
    }

    // ---------------------------------------------------------------------
    // TrackletSolver tests
    // ---------------------------------------------------------------------

    @Test
    fun emptyCacheReturnsEmptySolvedTrack() {
        val result = TrackletSolver().solve(
            cache(emptyList()),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )
        assertArrayEquals(LongArray(0), result.ptsUs)
        assertTrue(result.boxes.isEmpty())
        assertArrayEquals(FloatArray(0), result.confidences)
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun classAgnosticAnchorLocksAnyClassTracklet() {
        val embeddingA = triplet(basis(0))
        val frames = (0..8).map { index ->
            frame(
                index * FRAME_US,
                detection(trackId = 1, classId = 5, box = boxA(), embedding = embeddingA),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in frames.indices) {
            assertEquals(boxA(), result.boxes[i])
            assertEquals(0.9f, result.confidences[i], 0.0001f)
        }
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun anchorClassIdFiltersCandidateDetections() {
        val dogBox = boxA()
        val personBox = BoxPx(120f, 100f, 220f, 200f)
        val anchorBox = BoxPx(105f, 100f, 205f, 200f)
        val frames = (0..8).map { index ->
            frame(
                index * FRAME_US,
                detection(trackId = 1, classId = 5, box = dogBox, embedding = triplet(basis(0))),
                detection(trackId = 2, classId = 0, box = personBox, embedding = triplet(basis(1))),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, anchorBox, classId = 0)),
            PipelineConfig(),
        )

        for (i in frames.indices) {
            assertEquals(personBox, result.boxes[i])
        }
    }

    @Test
    fun multiAnchorKeepsAllAnchoredTrackletsEvenWithDissimilarEmbeddings() {
        val frames = (0..11).map { index ->
            if (index <= 5) {
                frame(
                    index * 50_000L,
                    detection(trackId = 1, classId = 0, box = boxA(), embedding = triplet(basis(0))),
                )
            } else {
                frame(
                    index * 50_000L,
                    detection(trackId = 2, classId = 0, box = boxB(), embedding = triplet(basis(1))),
                )
            }
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(
                TargetAnchor(0L, boxA(), classId = null),
                TargetAnchor(300_000L, boxB(), classId = null),
            ),
            PipelineConfig(),
        )

        for (i in 0..5) assertEquals(boxA(), result.boxes[i])
        for (i in 6..11) assertEquals(boxB(), result.boxes[i])
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun unmatchedAnchorInjectsBoxDirectlyOnNearestFrame() {
        val frames = (0..5).map { index ->
            frame(
                index * 50_000L,
                detection(trackId = 1, classId = 0, box = boxB(), embedding = triplet(basis(0))),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(100_000L, boxA(), classId = null)),
            PipelineConfig(),
        )

        assertEquals(6, result.boxes.size)
        assertNull(result.boxes[0])
        assertNull(result.boxes[1])
        assertEquals(boxA(), result.boxes[2])
        assertNull(result.boxes[3])
        assertEquals(1f, result.confidences[2], 0.0001f)
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun distractorBanningReLinkAndDoubleBoxFragmentRejection() {
        val embeddingA = triplet(basis(0))
        val embeddingB = triplet(basis(1))
        val innerDistractorBox = BoxPx(420f, 120f, 480f, 180f)
        val frames = (0..30).map { index ->
            val detections = ArrayList<Detection>()
            if (index in 0..5) {
                detections.add(
                    detection(trackId = 1, classId = 0, box = boxA(), embedding = embeddingA),
                )
            }
            detections.add(
                detection(trackId = 2, classId = 0, box = boxB(), embedding = embeddingB),
            )
            if (index in 6..9) {
                detections.add(
                    detection(trackId = 4, classId = 0, box = innerDistractorBox, embedding = embeddingA),
                )
            }
            if (index in 10..25) {
                detections.add(
                    detection(trackId = 3, classId = 0, box = boxA(), embedding = embeddingA),
                )
            }
            frame(index * FRAME_US, *detections.toTypedArray())
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in 0..5) assertEquals(boxA(), result.boxes[i])
        for (i in 6..9) assertNull(result.boxes[i])
        for (i in 10..25) assertEquals(boxA(), result.boxes[i])
        for (i in 26..30) assertNull(result.boxes[i])
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun occludedHeadMatchRelinksAndEmitsLowConfidenceAnomaly() {
        val embeddingA = triplet(basis(0))
        val embeddingB = triplet(basis(1))
        val occludedCandidate = triplet(
            upper = basis(0),
            head = basis(2),
            full = basis(2),
        )
        val frames = (0..30).map { index ->
            val detections = ArrayList<Detection>()
            if (index in 0..5) {
                detections.add(
                    detection(trackId = 1, classId = 0, box = boxA(), embedding = embeddingA),
                )
            }
            detections.add(
                detection(trackId = 2, classId = 0, box = boxB(), embedding = embeddingB),
            )
            if (index in 10..20) {
                detections.add(
                    detection(trackId = 3, classId = 0, box = boxA(), embedding = occludedCandidate),
                )
            }
            frame(index * FRAME_US, *detections.toTypedArray())
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in 0..5) assertEquals(boxA(), result.boxes[i])
        for (i in 6..9) assertNull(result.boxes[i])
        for (i in 10..20) assertEquals(boxA(), result.boxes[i])
        for (i in 21..30) assertNull(result.boxes[i])

        assertEquals(1, result.anomalies.size)
        val anomaly = result.anomalies[0]
        assertEquals(AnomalyKind.LOW_CONFIDENCE_RELINK, anomaly.kind)
        assertEquals(330_000L, anomaly.ptsUs)
        assertEquals(0.55f, anomaly.confidence, 0.02f)
    }

    @Test
    fun nearContinuationLinksShortGapTracklet() {
        val ptsUs = longArrayOf(0L, 50_000L, 100_000L, 200_000L, 250_000L, 300_000L)
        val embeddingA = triplet(basis(0))
        val similarEmbedding = triplet(tilted(0.50f))
        val frames = ptsUs.mapIndexed { index, pts ->
            if (index <= 2) {
                frame(
                    pts,
                    detection(trackId = 1, classId = 0, box = boxA(), embedding = embeddingA),
                )
            } else {
                frame(
                    pts,
                    detection(trackId = 2, classId = 0, box = boxA(), embedding = similarEmbedding),
                )
            }
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in frames.indices) assertEquals(boxA(), result.boxes[i])
        assertEquals(1, result.anomalies.size)
        assertEquals(AnomalyKind.LOW_CONFIDENCE_RELINK, result.anomalies[0].kind)
        assertEquals(200_000L, result.anomalies[0].ptsUs)
    }

    @Test
    fun nearbyCrossoverAnomalyIsGeneratedAndDeduplicatedWithinOneSecond() {
        val targetBox = BoxPx(100f, 100f, 200f, 200f)
        val overlappingDistractorBox = BoxPx(140f, 100f, 240f, 200f)
        val frames = (0..10).map { index ->
            frame(
                index * FRAME_US,
                detection(
                    trackId = 1,
                    classId = 0,
                    box = targetBox,
                    embedding = triplet(basis(0)),
                ),
                detection(
                    trackId = 2,
                    classId = 0,
                    box = overlappingDistractorBox,
                    embedding = triplet(basis(1)),
                ),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, targetBox, classId = null)),
            PipelineConfig(),
        )

        for (i in frames.indices) assertEquals(targetBox, result.boxes[i])
        assertEquals(1, result.anomalies.size)
        val anomaly = result.anomalies[0]
        assertEquals(AnomalyKind.NEARBY_CROSSOVER, anomaly.kind)
        assertEquals(0L, anomaly.ptsUs)
        assertEquals(0.4286f, anomaly.confidence, 0.02f)
    }

    @Test
    fun targetLeftFrameAnomaliesAreSortedAndDeduplicatedPerSecond() {
        val embeddingA = triplet(basis(0))
        val presentIndices = setOf(0, 1, 2, 7, 12, 18)
        val frames = (0..20).map { index ->
            if (index in presentIndices) {
                frame(
                    index * 100_000L,
                    detection(trackId = 1, classId = 0, box = boxA(), embedding = embeddingA),
                )
            } else {
                frame(index * 100_000L)
            }
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in 0..20) {
            if (i in presentIndices) {
                assertEquals(boxA(), result.boxes[i])
            } else {
                assertNull(result.boxes[i])
            }
        }
        assertEquals(2, result.anomalies.size)
        assertEquals(AnomalyKind.TARGET_LEFT_FRAME, result.anomalies[0].kind)
        assertEquals(300_000L, result.anomalies[0].ptsUs)
        assertEquals(AnomalyKind.TARGET_LEFT_FRAME, result.anomalies[1].kind)
        assertEquals(1_300_000L, result.anomalies[1].ptsUs)
        assertTrue(result.anomalies[0].ptsUs < result.anomalies[1].ptsUs)
    }

    @Test
    fun negativeTrackIdDetectionsAreStandaloneTracklets() {
        val frames = (0..5).map { index ->
            frame(
                index * 50_000L,
                detection(trackId = -1, classId = 0, box = boxA()),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        assertEquals(boxA(), result.boxes[0])
        for (i in 1..5) assertNull(result.boxes[i])
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun sameFrameDuplicateTrackIdSplitsWithoutOverwritingEntries() {
        val embeddingA = triplet(basis(0))
        val embeddingB = triplet(basis(1))
        val frames = (0..3).map { index ->
            frame(
                index * FRAME_US,
                detection(
                    trackId = 1,
                    classId = 0,
                    box = boxA(),
                    confidence = 0.9f,
                    embedding = embeddingA,
                ),
                detection(
                    trackId = 1,
                    classId = 0,
                    box = boxA(),
                    confidence = 0.5f,
                    embedding = embeddingB,
                ),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in frames.indices) {
            assertEquals(boxA(), result.boxes[i])
            assertEquals(0.9f, result.confidences[i], 0.0001f)
        }
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun shortFlickerDoesNotPoisonNegativeGalleries() {
        val embeddingA = triplet(basis(0))
        val frames = (0..20).map { index ->
            val detections = ArrayList<Detection>()
            if (index in 0..5) {
                detections.add(
                    detection(trackId = 1, classId = 0, box = boxA(), embedding = embeddingA),
                )
            }
            if (index in 0..1) {
                detections.add(
                    detection(trackId = 2, classId = 0, box = boxB(), embedding = embeddingA),
                )
            }
            if (index in 10..15) {
                detections.add(
                    detection(trackId = 3, classId = 0, box = boxA(), embedding = embeddingA),
                )
            }
            frame(index * FRAME_US, *detections.toTypedArray())
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(0L, boxA(), classId = null)),
            PipelineConfig(),
        )

        for (i in 0..5) assertEquals(boxA(), result.boxes[i])
        for (i in 6..9) assertNull(result.boxes[i])
        for (i in 10..15) assertEquals(boxA(), result.boxes[i])
        for (i in 16..20) assertNull(result.boxes[i])
        assertTrue(result.anomalies.isEmpty())
    }

    @Test
    fun anchorSnapsToNearestFrameByPtsUs() {
        val frames = (0..2).map { index ->
            frame(
                index * 100_000L,
                detection(
                    trackId = 1,
                    classId = 0,
                    box = boxA(),
                    embedding = triplet(basis(0)),
                ),
            )
        }
        val result = TrackletSolver().solve(
            cache(frames),
            listOf(TargetAnchor(140_000L, boxB(), classId = null)),
            PipelineConfig(),
        )

        assertNull(result.boxes[0])
        assertEquals(boxB(), result.boxes[1])
        assertNull(result.boxes[2])
        assertEquals(1f, result.confidences[1], 0.0001f)
        assertTrue(result.anomalies.isEmpty())
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun solvedTrack(
        ptsUs: LongArray,
        boxes: List<BoxPx?>,
        confidences: FloatArray = FloatArray(ptsUs.size) { 0.9f },
    ): SolvedTrack = SolvedTrack(
        ptsUs = ptsUs,
        boxes = boxes,
        confidences = confidences,
        anomalies = emptyList(),
    )

    private fun presenceBox(index: Int): BoxPx {
        val offset = index * 5f
        return BoxPx(10f + offset, 20f, 110f + offset, 220f)
    }

    private fun boxA(): BoxPx = BoxPx(100f, 100f, 200f, 200f)

    private fun boxB(): BoxPx = BoxPx(400f, 100f, 500f, 200f)

    private fun detection(
        trackId: Int,
        classId: Int,
        box: BoxPx,
        confidence: Float = 0.9f,
        embedding: EmbeddingTriplet? = null,
    ): Detection = Detection(
        trackId = trackId,
        classId = classId,
        box = box,
        confidence = confidence,
        embedding = embedding,
    )

    private fun frame(ptsUs: Long, vararg detections: Detection): FrameDetections =
        FrameDetections(ptsUs, detections.toList())

    private fun cache(frames: List<FrameDetections>): TrackCache = TrackCache(
        metadata = VideoMetadata(
            sourceUri = "test://snapshot/video.mp4",
            uprightWidth = 1080,
            uprightHeight = 1920,
            durationUs = 10_000_000L,
            nominalFps = 30f,
            rotationDegrees = 0,
            hasAudio = false,
            audioSampleRate = 48_000,
            audioChannelCount = 2,
            isHdr = false,
            colorTransfer = 0,
        ),
        embeddingDim = EMBED_DIM,
        frames = frames,
    )

    private fun basis(index: Int): ShortArray {
        val values = FloatArray(EMBED_DIM)
        values[index] = 1f
        return Float16.encodeNormalized(values)
    }

    private fun tilted(cosine: Float): ShortArray {
        val values = FloatArray(EMBED_DIM)
        values[0] = cosine
        values[1] = kotlin.math.sqrt((1f - cosine * cosine).coerceAtLeast(0f))
        return Float16.encodeNormalized(values)
    }

    private fun triplet(
        upper: ShortArray,
        head: ShortArray = upper,
        full: ShortArray = upper,
    ): EmbeddingTriplet = EmbeddingTriplet(
        dim = EMBED_DIM,
        upperFp16 = upper,
        headFp16 = head,
        fullFp16 = full,
    )

    private companion object {
        const val EMBED_DIM: Int = 8
        const val FRAME_US: Long = 33_000L
    }
}
