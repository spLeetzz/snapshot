package app.snapshot.media

import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import app.snapshot.media.io.VideoMetadataProber
import app.snapshot.media.pass1.Pass1StridePolicy
import app.snapshot.media.pass3.ClippingRange
import app.snapshot.media.pass3.Pass3RenderPipeline
import app.snapshot.model.AbsentPolicy
import app.snapshot.model.BoxPx
import app.snapshot.model.Detection
import app.snapshot.model.EdlPlan
import app.snapshot.model.EdlSegment
import app.snapshot.model.FallbackBackground
import app.snapshot.model.OutputSpec
import app.snapshot.model.TrackingMode
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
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
    fun adaptiveStridePolicyCruisesAt10HzAndBoostsOnMotionOrCrowds() {
        val policy = Pass1StridePolicy.adaptive()
        assertEquals(Pass1StridePolicy.ADAPTIVE_CRUISE_STEP_US, policy.minStepUs)
        assertFalse(policy.isMotionBoosted)

        // Steady solo subject stays at cruise cadence (~10 Hz).
        val solo1 = listOf(Detection(trackId = 1, classId = 0, box = BoxPx(100f, 100f, 200f, 400f), confidence = 0.9f))
        policy.observeDetections(solo1, 1080, 1920)
        assertFalse(policy.isMotionBoosted)
        policy.observeDetections(solo1, 1080, 1920)
        assertFalse(policy.isMotionBoosted)

        // Second subject entering triggers motion boost (~20 Hz).
        val crowd = solo1 + Detection(trackId = 2, classId = 0, box = BoxPx(600f, 100f, 700f, 400f), confidence = 0.9f)
        policy.observeDetections(crowd, 1080, 1920)
        assertTrue(policy.isMotionBoosted)
        assertEquals(Pass1StridePolicy.ADAPTIVE_BOOST_STEP_US, policy.minStepUs)

        // Returning to steady solo decays boost after hold frames.
        repeat(4) { policy.observeDetections(solo1, 1080, 1920) }
        assertFalse(policy.isMotionBoosted)
        assertEquals(Pass1StridePolicy.ADAPTIVE_CRUISE_STEP_US, policy.minStepUs)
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
    fun videoMetadataProberDetectsHdrColorTransfers() {
        assertTrue(VideoMetadataProber.isHdrColorTransfer(MediaFormat.COLOR_TRANSFER_ST2084))
        assertTrue(VideoMetadataProber.isHdrColorTransfer(MediaFormat.COLOR_TRANSFER_HLG))
        assertFalse(VideoMetadataProber.isHdrColorTransfer(MediaFormat.COLOR_TRANSFER_SDR_VIDEO))
        assertFalse(VideoMetadataProber.isHdrColorTransfer(0))
    }

    @Test
    fun buildClippingRangesForTrimAvMultiSegment() {
        val edl = trimAvEdl()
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
        val edl = snapWideEdl()
        assertTrue(edl.canDirectCopyAudio)
        assertEquals(
            listOf(ClippingRange(0L, 6_000_000L)),
            Pass3RenderPipeline.buildClippingRanges(edl),
        )
    }

    @Test
    fun buildClippingRangesForHoldFallbackKeepAudio() {
        val edl = EdlPlan(
            sourceWidth = 1080,
            sourceHeight = 1920,
            sourceDurationUs = 6_000_000L,
            outputDurationUs = 5_000_000L,
            outputSpec = OutputSpec(),
            absentPolicy = AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO,
            fallbackBackground = FallbackBackground.BLACK,
            trackingMode = TrackingMode.INVERSE_REDACT,
            segments = listOf(EdlSegment(inPtsUs = 250_000L, outPtsUs = 5_250_000L, outOffsetUs = 0L)),
            keyframes = emptyList(),
            anomalies = emptyList(),
        )

        assertTrue(edl.canDirectCopyAudio)
        assertEquals(
            listOf(ClippingRange(250_000L, 5_250_000L)),
            Pass3RenderPipeline.buildClippingRanges(edl),
        )
    }

    @Test
    fun pass3TrimAvAttachesSpliceAudioProcessorAndAacMime() {
        val edl = trimAvEdl()
        var factorySegments: List<EdlSegment>? = null
        val audioProcessor = FakeAudioProcessor()
        val effects = Pass3RenderPipeline.buildEffects(
            edl = edl,
            videoEffectFactory = { NoOpEffect },
            audioProcessorFactory = { segments ->
                factorySegments = segments
                audioProcessor
            },
        )

        assertEquals(edl.segments, factorySegments)
        assertEquals(1, effects.audioProcessors.size)
        assertSame(audioProcessor, effects.audioProcessors[0])
        assertEquals(1, effects.videoEffects.size)
        assertEquals(MimeTypes.AUDIO_AAC, Pass3RenderPipeline.audioMimeTypeFor(edl))
        assertEquals(MimeTypes.VIDEO_H264, Pass3RenderPipeline.videoMimeTypeFor(edl))
    }

    @Test
    fun pass3SnapWideDirectCopiesAudioWithoutAudioProcessorOrMime() {
        val edl = snapWideEdl()
        var factoryInvoked = false
        val effects = Pass3RenderPipeline.buildEffects(
            edl = edl,
            videoEffectFactory = { NoOpEffect },
            audioProcessorFactory = {
                factoryInvoked = true
                FakeAudioProcessor()
            },
        )

        assertFalse(factoryInvoked)
        assertTrue(effects.audioProcessors.isEmpty())
        assertEquals(1, effects.videoEffects.size)
        assertNull(Pass3RenderPipeline.audioMimeTypeFor(edl))
        assertEquals(MimeTypes.VIDEO_H265, Pass3RenderPipeline.videoMimeTypeFor(edl))
    }

    @Test
    fun pass3AttachesEffectsAtCompositionLevelNotPerItem() {
        val mediaItem = MediaItem.Builder()
            .setMediaId("clip")
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionUs(0L)
                    .setEndPositionUs(1_000_000L)
                    .build(),
            )
            .build()
        val editedMediaItem = EditedMediaItem.Builder(mediaItem).build()
        assertTrue(editedMediaItem.effects.audioProcessors.isEmpty())
        assertTrue(editedMediaItem.effects.videoEffects.isEmpty())
        val sequence = EditedMediaItemSequence.Builder(listOf(editedMediaItem)).build()

        val trimEdl = trimAvEdl()
        val trimEffects = Pass3RenderPipeline.buildEffects(
            edl = trimEdl,
            videoEffectFactory = { NoOpEffect },
            audioProcessorFactory = { FakeAudioProcessor() },
        )
        val trimComposition = Pass3RenderPipeline.buildComposition(
            edl = trimEdl,
            effects = trimEffects,
            sequences = listOf(sequence),
        )
        assertSame(trimEffects, trimComposition.effects)
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            trimComposition.hdrMode,
        )
        assertFalse(trimComposition.transmuxAudio)

        val snapEdl = snapWideEdl()
        val snapEffects = Pass3RenderPipeline.buildEffects(
            edl = snapEdl,
            videoEffectFactory = { NoOpEffect },
            audioProcessorFactory = { error("audio processor must not be created") },
        )
        val snapComposition = Pass3RenderPipeline.buildComposition(
            edl = snapEdl,
            effects = snapEffects,
            sequences = listOf(sequence),
        )
        assertSame(snapEffects, snapComposition.effects)
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            snapComposition.hdrMode,
        )
        assertTrue(snapComposition.transmuxAudio)
    }

    private fun trimAvEdl(): EdlPlan = EdlPlan(
        sourceWidth = 1920,
        sourceHeight = 1080,
        sourceDurationUs = 6_000_000L,
        outputDurationUs = 4_550_000L,
        outputSpec = OutputSpec(),
        absentPolicy = AbsentPolicy.TRIM_AV,
        fallbackBackground = FallbackBackground.BLACK,
        trackingMode = TrackingMode.LOCK_FOLLOW,
        segments = listOf(
            EdlSegment(inPtsUs = 0L, outPtsUs = 1_500_000L, outOffsetUs = 0L),
            EdlSegment(inPtsUs = 2_000_000L, outPtsUs = 4_250_000L, outOffsetUs = 1_500_000L),
            EdlSegment(inPtsUs = 5_000_000L, outPtsUs = 5_800_000L, outOffsetUs = 3_750_000L),
        ),
        keyframes = emptyList(),
        anomalies = emptyList(),
    )

    private fun snapWideEdl(): EdlPlan = EdlPlan(
        sourceWidth = 1080,
        sourceHeight = 1920,
        sourceDurationUs = 6_000_000L,
        outputDurationUs = 6_000_000L,
        outputSpec = OutputSpec(preferHevc = true),
        absentPolicy = AbsentPolicy.SNAP_WIDE_KEEP_AUDIO,
        fallbackBackground = FallbackBackground.FAINT_BLUR,
        trackingMode = TrackingMode.LOCK_FOLLOW,
        segments = listOf(EdlSegment(inPtsUs = 0L, outPtsUs = 6_000_000L, outOffsetUs = 0L)),
        keyframes = emptyList(),
        anomalies = emptyList(),
    )

    private object NoOpEffect : Effect

    private class FakeAudioProcessor : AudioProcessor {
        override fun configure(
            inputAudioFormat: AudioProcessor.AudioFormat,
        ): AudioProcessor.AudioFormat = inputAudioFormat

        override fun isActive(): Boolean = true

        override fun queueInput(inputBuffer: ByteBuffer) {
            inputBuffer.position(inputBuffer.limit())
        }

        override fun queueEndOfStream() {}

        override fun getOutput(): ByteBuffer = AudioProcessor.EMPTY_BUFFER

        override fun isEnded(): Boolean = false

        override fun flush() {}

        override fun reset() {}
    }
}
