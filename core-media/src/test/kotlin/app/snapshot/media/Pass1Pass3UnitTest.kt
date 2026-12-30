package app.snapshot.media

import app.snapshot.media.io.VideoMetadataProber
import app.snapshot.media.pass1.Pass1StridePolicy
import app.snapshot.media.pass3.ClippingRange
import app.snapshot.media.pass3.Pass3RenderPipeline
import app.snapshot.model.AbsentPolicy
import app.snapshot.model.EdlPlan
import app.snapshot.model.EdlSegment
import app.snapshot.model.FallbackBackground
import app.snapshot.model.OutputSpec
import app.snapshot.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Pass1Pass3UnitTest {

    @Test
    fun stridePolicy60FpsSkipsTo30Hz() {
        val policy = Pass1StridePolicy()
        assertEquals(33_000L, policy.minStepUs)

        val processed = ArrayList<Long>()
        for (frameIndex in 0 until 60) {
            val ptsUs = frameIndex * 16_666L
            if (policy.shouldProcess(ptsUs)) processed.add(ptsUs)
        }

        assertEquals(30, processed.size)
        assertEquals(0L, processed.first())
        for (i in 1 until processed.size) {
            assertTrue(processed[i] > processed[i - 1])
            assertTrue(processed[i] - processed[i - 1] >= policy.minStepUs)
        }
    }

    @Test
    fun stridePolicyThermalPacing() {
        assertEquals(49_500L, Pass1StridePolicy(thermalStrideMultiplier = 1.5f).minStepUs)
        assertEquals(66_000L, Pass1StridePolicy(thermalStrideMultiplier = 2.0f).minStepUs)

        fun countProcessed(policy: Pass1StridePolicy): Int {
            var count = 0
            for (frameIndex in 0 until 60) {
                if (policy.shouldProcess(frameIndex * 16_666L)) count++
            }
            return count
        }

        assertEquals(30, countProcessed(Pass1StridePolicy(thermalStrideMultiplier = 1.0f)))
        assertEquals(20, countProcessed(Pass1StridePolicy(thermalStrideMultiplier = 1.5f)))
        assertEquals(15, countProcessed(Pass1StridePolicy(thermalStrideMultiplier = 2.0f)))
    }

    @Test
    fun stridePolicyAppliesThermalUpdateDynamically() {
        val policy = Pass1StridePolicy()
        assertTrue(policy.shouldProcess(0L))
        assertFalse(policy.shouldProcess(16_666L))

        policy.thermalStrideMultiplier = 2.0f
        assertEquals(66_000L, policy.minStepUs)
        assertFalse(policy.shouldProcess(33_332L))
        assertFalse(policy.shouldProcess(49_998L))
        assertTrue(policy.shouldProcess(66_664L))

        policy.thermalStrideMultiplier = 0.25f
        assertEquals(33_000L, policy.minStepUs)
    }

    @Test
    fun stridePolicyEnforcesStrictlyMonotonicPtsUs() {
        val policy = Pass1StridePolicy()
        assertTrue(policy.shouldProcess(0L))
        assertFalse(policy.shouldProcess(0L))
        assertFalse(policy.shouldProcess(16_666L))
        assertTrue(policy.shouldProcess(33_000L))
        assertFalse(policy.shouldProcess(20_000L))
        assertFalse(policy.shouldProcess(33_000L))
        assertTrue(policy.shouldProcess(66_000L))

        policy.reset()
        assertTrue(policy.shouldProcess(100L))
    }

    @Test
    fun computeUprightDimensionsHandlesRotation() {
        assertEquals(1920 to 1080, VideoMetadataProber.computeUprightDimensions(1920, 1080, 0))
        assertEquals(1080 to 1920, VideoMetadataProber.computeUprightDimensions(1920, 1080, 90))
        assertEquals(1920 to 1080, VideoMetadataProber.computeUprightDimensions(1920, 1080, 180))
        assertEquals(1080 to 1920, VideoMetadataProber.computeUprightDimensions(1920, 1080, 270))
        assertEquals(1080 to 1920, VideoMetadataProber.computeUprightDimensions(1920, 1080, -90))
        assertEquals(1080 to 1920, VideoMetadataProber.computeUprightDimensions(1920, 1080, 450))
        assertEquals(1920 to 1080, VideoMetadataProber.computeUprightDimensions(1080, 1920, 90))
    }

    @Test
    fun buildClippingRangesForTrimAvMultiSegment() {
        val segments = listOf(
            EdlSegment(inPtsUs = 0L, outPtsUs = 1_500_000L, outOffsetUs = 0L),
            EdlSegment(inPtsUs = 2_000_000L, outPtsUs = 4_250_000L, outOffsetUs = 1_500_000L),
            EdlSegment(inPtsUs = 5_000_000L, outPtsUs = 5_800_000L, outOffsetUs = 3_750_000L),
        )
        val edl = EdlPlan(
            sourceWidth = 1920,
            sourceHeight = 1080,
            sourceDurationUs = 6_000_000L,
            outputDurationUs = 4_550_000L,
            outputSpec = OutputSpec(),
            absentPolicy = AbsentPolicy.TRIM_AV,
            fallbackBackground = FallbackBackground.BLACK,
            trackingMode = TrackingMode.LOCK_FOLLOW,
            segments = segments,
            keyframes = emptyList(),
            anomalies = emptyList(),
        )

        assertFalse(edl.canDirectCopyAudio)
        assertEquals(
            listOf(
                ClippingRange(0L, 1_500_000L),
                ClippingRange(2_000_000L, 4_250_000L),
                ClippingRange(5_000_000L, 5_800_000L),
            ),
            Pass3RenderPipeline.buildClippingRanges(edl),
        )
    }

    @Test
    fun buildClippingRangesForSnapWideKeepAudio() {
        val segments = listOf(EdlSegment(inPtsUs = 0L, outPtsUs = 6_000_000L, outOffsetUs = 0L))
        val edl = EdlPlan(
            sourceWidth = 1080,
            sourceHeight = 1920,
            sourceDurationUs = 6_000_000L,
            outputDurationUs = 6_000_000L,
            outputSpec = OutputSpec(preferHevc = true),
            absentPolicy = AbsentPolicy.SNAP_WIDE_KEEP_AUDIO,
            fallbackBackground = FallbackBackground.FAINT_BLUR,
            trackingMode = TrackingMode.LOCK_FOLLOW,
            segments = segments,
            keyframes = emptyList(),
            anomalies = emptyList(),
        )

        assertTrue(edl.canDirectCopyAudio)
        assertEquals(
            listOf(ClippingRange(0L, 6_000_000L)),
            Pass3RenderPipeline.buildClippingRanges(edl),
        )
    }

    @Test
    fun buildClippingRangesForHoldFallbackKeepAudio() {
        val segments = listOf(EdlSegment(inPtsUs = 250_000L, outPtsUs = 5_250_000L, outOffsetUs = 0L))
        val edl = EdlPlan(
            sourceWidth = 1080,
            sourceHeight = 1920,
            sourceDurationUs = 6_000_000L,
            outputDurationUs = 5_000_000L,
            outputSpec = OutputSpec(),
            absentPolicy = AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO,
            fallbackBackground = FallbackBackground.BLACK,
            trackingMode = TrackingMode.INVERSE_REDACT,
            segments = segments,
            keyframes = emptyList(),
            anomalies = emptyList(),
        )

        assertTrue(edl.canDirectCopyAudio)
        assertEquals(
            listOf(ClippingRange(250_000L, 5_250_000L)),
            Pass3RenderPipeline.buildClippingRanges(edl),
        )
    }
}
