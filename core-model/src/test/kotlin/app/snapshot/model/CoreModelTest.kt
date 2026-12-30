package app.snapshot.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs

class CoreModelTest {

    @Test
    fun `sample-count master clock converts without overflow on long streams`() {
        // 10 hours @ 48 kHz = 1,728,000,000 samples
        val samples = 10L * 3600L * 48_000L
        assertEquals(10L * 3600L * 1_000_000L, Timebase.samplesToPtsUs(samples, 48_000))
        // 3ms fade @ 48 kHz = 144 samples
        assertEquals(144L, Timebase.ptsUsToSamples(3_000L, 48_000))
    }

    @Test
    fun `box iou and containment detect partial-body duplicates`() {
        val full = BoxPx(100f, 100f, 300f, 700f)
        val headInside = BoxPx(140f, 110f, 260f, 260f)
        assertTrue(BoxPx.iou(full, headInside) < 0.20f)
        assertEquals(1.0f, BoxPx.containment(full, headInside), 1e-4f)
    }

    @Test
    fun `fp16 encode and dot product preserve L2-normalized cosine similarity`() {
        val a = FloatArray(128) { i -> kotlin.math.sin(i * 0.13).toFloat() }
        val b = FloatArray(128) { i -> kotlin.math.cos(i * 0.13).toFloat() }
        val ha = Float16.encodeNormalized(a)
        val hb = Float16.encodeNormalized(b)
        assertEquals(1.0f, Float16.dotFp16(ha, ha), 0.01f)
        val dot = Float16.dotFp16(ha, hb)
        assertTrue(abs(dot) < 0.25f)
    }

    @Test
    fun `binary TrackCacheCodec round-trips and enforces monotonic ptsUs`() {
        val meta = VideoMetadata(
            sourceUri = "content://media/external/video/media/42",
            uprightWidth = 1080,
            uprightHeight = 1920,
            durationUs = 10_000_000L,
            nominalFps = 29.97f,
            rotationDegrees = 90,
            hasAudio = true,
            audioSampleRate = 48_000,
            audioChannelCount = 2,
            isHdr = true,
            colorTransfer = 7,
        )
        val emb = EmbeddingTriplet(
            dim = 4,
            upperFp16 = Float16.encodeNormalized(floatArrayOf(1f, 0f, 0f, 0f)),
            headFp16 = Float16.encodeNormalized(floatArrayOf(0f, 1f, 0f, 0f)),
            fullFp16 = Float16.encodeNormalized(floatArrayOf(0f, 0f, 1f, 0f)),
        )
        val frames = listOf(
            FrameDetections(0L, listOf(Detection(1, 0, BoxPx(10f, 20f, 110f, 320f), 0.92f, emb))),
            FrameDetections(33_367L, listOf(Detection(1, 0, BoxPx(12f, 20f, 112f, 320f), 0.88f, null))),
        )
        val baos = ByteArrayOutputStream()
        TrackCacheCodec.StreamWriter(baos, meta, 4).use { w ->
            frames.forEach(w::writeFrame)
        }
        val decoded = TrackCacheCodec.read(ByteArrayInputStream(baos.toByteArray()))
        assertEquals(meta, decoded.metadata)
        assertEquals(4, decoded.embeddingDim)
        assertEquals(frames, decoded.frames)

        // Non-monotonic ptsUs must be rejected
        assertThrows(IllegalArgumentException::class.java) {
            TrackCacheCodec.StreamWriter(ByteArrayOutputStream(), meta, 4).use { w ->
                w.writeFrame(FrameDetections(50_000L, emptyList()))
                w.writeFrame(FrameDetections(50_000L, emptyList()))
            }
        }
    }

    @Test
    fun `EdlPlan interpolates smoothly within segment and never interpolates across hard cuts`() {
        val kf0 = CropKeyframe(0L, 0L, CropRectPx(200f, 500f, 400f, 800f), null, FrameRenderMode.LOCKED_CROP)
        val kf1 = CropKeyframe(100_000L, 100_000L, CropRectPx(300f, 500f, 400f, 800f), null, FrameRenderMode.LOCKED_CROP)
        // Hard cut: source jumps from 100ms to 2_000ms, output continues at 133ms
        val kf2 = CropKeyframe(2_000_000L, 133_333L, CropRectPx(800f, 500f, 400f, 800f), null, FrameRenderMode.LOCKED_CROP)

        val plan = EdlPlan(
            sourceWidth = 1080,
            sourceHeight = 1920,
            sourceDurationUs = 3_000_000L,
            outputDurationUs = 1_133_333L,
            outputSpec = OutputSpec(),
            absentPolicy = AbsentPolicy.TRIM_AV,
            fallbackBackground = FallbackBackground.FAINT_BLUR,
            trackingMode = TrackingMode.LOCK_FOLLOW,
            segments = listOf(
                EdlSegment(0L, 133_333L, 0L),
                EdlSegment(2_000_000L, 3_000_000L, 133_333L),
            ),
            keyframes = listOf(kf0, kf1, kf2),
            anomalies = emptyList(),
        )

        assertFalse(plan.canDirectCopyAudio)
        val mid = plan.evaluateAtOutputPtsUs(50_000L)
        assertEquals(250f, mid.crop.cx, 1e-2f)

        // Across hard cut, must snap cleanly without smearing cx to 550
        val nearBeforeCut = plan.evaluateAtOutputPtsUs(110_000L)
        assertEquals(300f, nearBeforeCut.crop.cx, 1e-2f)
        val nearAfterCut = plan.evaluateAtOutputPtsUs(130_000L)
        assertEquals(800f, nearAfterCut.crop.cx, 1e-2f)

        // Zero-allocation path matches allocating wrapper exactly
        val reusable = MutableKeyframeSample()
        plan.evaluateOutputInto(50_000L, reusable)
        assertEquals(250f, reusable.cropCx, 1e-2f)
        assertEquals(FrameRenderMode.LOCKED_CROP, reusable.mode)
    }
}
