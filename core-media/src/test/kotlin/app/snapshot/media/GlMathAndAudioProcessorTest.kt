@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.snapshot.media

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import app.snapshot.media.audio.SpliceFadeAudioProcessor
import app.snapshot.media.gl.MutableShaderUniforms
import app.snapshot.media.gl.ShaderUniformMath
import app.snapshot.model.EdlSegment
import app.snapshot.model.FallbackBackground
import app.snapshot.model.FrameRenderMode
import app.snapshot.model.MutableKeyframeSample
import app.snapshot.model.Timebase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GlMathAndAudioProcessorTest {

    @Test
    fun `full 9-16 crop maps source full frame to full output without blur or feather`() {
        val sample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.LOCKED_CROP
            cropCx = 540f
            cropCy = 960f
            cropCw = 1080f
            cropCh = 1920f
        }
        val out = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.FAINT_BLUR, out,
        )

        assertEquals(ShaderUniformMath.MODE_LOCKED_CROP, out.modeInt)
        assertEquals(0f, out.srcU0, 1e-6f)
        assertEquals(0f, out.srcV0, 1e-6f)
        assertEquals(1f, out.srcU1, 1e-6f)
        assertEquals(1f, out.srcV1, 1e-6f)
        assertEquals(0f, out.dstX0, 1e-6f)
        assertEquals(0f, out.dstY0, 1e-6f)
        assertEquals(1f, out.dstX1, 1e-6f)
        assertEquals(1f, out.dstY1, 1e-6f)
        assertEquals(0f, out.featherNorm, 0f)
        assertFalse(out.useBlurBg)
        assertEquals(0f, out.rX0, 0f)
        assertEquals(0f, out.rY0, 0f)
        assertEquals(0f, out.rX1, 0f)
        assertEquals(0f, out.rY1, 0f)
    }

    @Test
    fun `narrowed 7-16 strict solo crop is pillarboxed centered and feathered`() {
        val cropWidth = 1920f * 7f / 16f
        val sample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.LOCKED_CROP
            cropCx = 540f
            cropCy = 960f
            cropCw = cropWidth
            cropCh = 1920f
        }
        val out = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.FAINT_BLUR, out,
        )

        assertEquals(ShaderUniformMath.MODE_LOCKED_CROP, out.modeInt)
        assertEquals(1f / 9f, out.srcU0, 1e-5f)
        assertEquals(8f / 9f, out.srcU1, 1e-5f)
        assertEquals(0f, out.srcV0, 1e-5f)
        assertEquals(1f, out.srcV1, 1e-5f)

        assertEquals(1f / 9f, out.dstX0, 1e-5f)
        assertEquals(8f / 9f, out.dstX1, 1e-5f)
        assertEquals(0f, out.dstY0, 1e-5f)
        assertEquals(1f, out.dstY1, 1e-5f)

        assertTrue(out.useBlurBg)
        assertEquals(10f / 1080f, out.featherNorm, 1e-6f)

        // Black fallback keeps the pillarbox geometry but disables blur and feather.
        val blackOut = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.BLACK, blackOut,
        )
        assertEquals(out.dstX0, blackOut.dstX0, 1e-6f)
        assertEquals(out.dstX1, blackOut.dstX1, 1e-6f)
        assertFalse(blackOut.useBlurBg)
        assertEquals(0f, blackOut.featherNorm, 0f)
    }

    @Test
    fun `full frame letterboxes landscape source into portrait output`() {
        val sample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.FULL_FRAME
        }
        val out = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1920, 1080, 1080, 1920, FallbackBackground.FAINT_BLUR, out,
        )

        assertEquals(ShaderUniformMath.MODE_FULL_FRAME, out.modeInt)
        assertEquals(0f, out.srcU0, 0f)
        assertEquals(0f, out.srcV0, 0f)
        assertEquals(1f, out.srcU1, 0f)
        assertEquals(1f, out.srcV1, 0f)
        assertEquals(0f, out.dstX0, 1e-6f)
        assertEquals(1f, out.dstX1, 1e-6f)
        val expectedHeight = (1080f / 1920f) / (1920f / 1080f)
        val expectedY0 = (1f - expectedHeight) * 0.5f
        assertEquals(expectedY0, out.dstY0, 1e-5f)
        assertEquals(1f - expectedY0, out.dstY1, 1e-5f)
        assertTrue(out.useBlurBg)
        assertEquals(0f, out.featherNorm, 0f)

        val sameAspect = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.FAINT_BLUR, sameAspect,
        )
        assertEquals(0f, sameAspect.dstX0, 0f)
        assertEquals(0f, sameAspect.dstY0, 0f)
        assertEquals(1f, sameAspect.dstX1, 0f)
        assertEquals(1f, sameAspect.dstY1, 0f)
        assertFalse(sameAspect.useBlurBg)
    }

    @Test
    fun `fallback hold fills output with blur or black based on fallback background`() {
        val sample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.FALLBACK_HOLD
        }
        val blurOut = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.FAINT_BLUR, blurOut,
        )
        assertEquals(ShaderUniformMath.MODE_FALLBACK_HOLD, blurOut.modeInt)
        assertEquals(0f, blurOut.dstX0, 0f)
        assertEquals(0f, blurOut.dstY0, 0f)
        assertEquals(1f, blurOut.dstX1, 0f)
        assertEquals(1f, blurOut.dstY1, 0f)
        assertEquals(0f, blurOut.featherNorm, 0f)
        assertTrue(blurOut.useBlurBg)
        assertEquals(0f, blurOut.rX0, 0f)
        assertEquals(0f, blurOut.rY0, 0f)
        assertEquals(0f, blurOut.rX1, 0f)
        assertEquals(0f, blurOut.rY1, 0f)

        val blackOut = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.BLACK, blackOut,
        )
        assertEquals(ShaderUniformMath.MODE_FALLBACK_HOLD, blackOut.modeInt)
        assertFalse(blackOut.useBlurBg)
    }

    @Test
    fun `redact target maps top-left source box into bottom-left normalized output coords`() {
        val sample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.REDACT_TARGET
            hasTargetBox = true
            targetX1 = 100f
            targetY1 = 200f
            targetX2 = 500f
            targetY2 = 800f
        }
        val out = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            sample, 1080, 1920, 1080, 1920, FallbackBackground.FAINT_BLUR, out,
        )

        assertEquals(ShaderUniformMath.MODE_REDACT_TARGET, out.modeInt)
        assertEquals(0f, out.dstX0, 0f)
        assertEquals(0f, out.dstY0, 0f)
        assertEquals(1f, out.dstX1, 0f)
        assertEquals(1f, out.dstY1, 0f)
        assertEquals(100f / 1080f, out.rX0, 1e-5f)
        assertEquals(500f / 1080f, out.rX1, 1e-5f)
        assertEquals(1f - 800f / 1920f, out.rY0, 1e-5f)
        assertEquals(1f - 200f / 1920f, out.rY1, 1e-5f)
        assertTrue(out.useBlurBg)
        assertEquals(0f, out.featherNorm, 0f)

        // Letterboxed landscape source: box coordinates map inside the fitted destination rect.
        val letterboxed = MutableShaderUniforms()
        val landscapeSample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.REDACT_TARGET
            hasTargetBox = true
            targetX1 = 960f
            targetY1 = 270f
            targetX2 = 1440f
            targetY2 = 810f
        }
        ShaderUniformMath.computeInto(
            landscapeSample, 1920, 1080, 1080, 1920, FallbackBackground.FAINT_BLUR, letterboxed,
        )
        val dstHeight = (1080f / 1920f) / (1920f / 1080f)
        val dstY0 = (1f - dstHeight) * 0.5f
        val dstY1 = 1f - dstY0
        assertEquals(0.5f, letterboxed.rX0, 1e-5f)
        assertEquals(0.75f, letterboxed.rX1, 1e-5f)
        assertEquals(dstY1 - (810f / 1080f) * dstHeight, letterboxed.rY0, 1e-5f)
        assertEquals(dstY1 - (270f / 1080f) * dstHeight, letterboxed.rY1, 1e-5f)

        // Missing target box produces an empty redact rect.
        val noBoxSample = MutableKeyframeSample().apply {
            mode = FrameRenderMode.REDACT_TARGET
            hasTargetBox = false
        }
        val noBox = MutableShaderUniforms()
        ShaderUniformMath.computeInto(
            noBoxSample, 1080, 1920, 1080, 1920, FallbackBackground.BLACK, noBox,
        )
        assertEquals(0f, noBox.rX0, 0f)
        assertEquals(0f, noBox.rY0, 0f)
        assertEquals(0f, noBox.rX1, 0f)
        assertEquals(0f, noBox.rY1, 0f)
    }

    @Test
    fun `splice fade applies raised cosine to both sides of a two segment boundary`() {
        val segmentFrames = 4800
        val segments = listOf(
            EdlSegment(inPtsUs = 0L, outPtsUs = 100_000L, outOffsetUs = 0L),
            EdlSegment(inPtsUs = 200_000L, outPtsUs = 300_000L, outOffsetUs = 100_000L),
        )
        val processor = SpliceFadeAudioProcessor(segments, fadeDurationMs = 3.0f)
        val format = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        assertTrue(processor.isActive())
        processor.flush()

        val amplitude = (Short.MAX_VALUE / 2).toShort()
        val boundary = segmentFrames
        val fadeFrames = Timebase.ptsUsToSamples(3_000L, 48_000).toInt()
        assertEquals(144, fadeFrames)

        val input = pcm16StereoBuffer(segmentFrames * 2, amplitude)
        processor.queueInput(input)
        val output = processor.getOutput()
        assertEquals(segmentFrames * 2 * 4, output.remaining())
        assertEquals((segmentFrames * 2).toLong(), processor.outputFrameCursor)

        // Last frame of segment 1 and first frame of segment 2 fade to exact zero.
        assertEquals(0, readSample(output, boundary - 1, 0))
        assertEquals(0, readSample(output, boundary - 1, 1))
        assertEquals(0, readSample(output, boundary, 0))
        assertEquals(0, readSample(output, boundary, 1))

        // Mid-segment frames are bit-exact unchanged.
        assertEquals(amplitude.toInt(), readSample(output, segmentFrames / 2, 0))
        assertEquals(amplitude.toInt(), readSample(output, segmentFrames / 2, 1))
        assertEquals(amplitude.toInt(), readSample(output, segmentFrames + segmentFrames / 2, 0))
        assertEquals(amplitude.toInt(), readSample(output, segmentFrames + segmentFrames / 2, 1))

        // Frames just outside the fade windows and the stream end are bit-exact.
        assertEquals(amplitude.toInt(), readSample(output, boundary - fadeFrames - 1, 0))
        assertEquals(amplitude.toInt(), readSample(output, boundary + fadeFrames, 0))
        assertEquals(amplitude.toInt(), readSample(output, segmentFrames * 2 - 1, 0))

        // Raised-cosine fade-out is monotonic toward the boundary; fade-in is symmetric.
        val fadeOutNear = readSample(output, boundary - 10, 0)
        val fadeOutMid = readSample(output, boundary - 100, 0)
        val fadeOutEdge = readSample(output, boundary - 2, 0)
        assertTrue(fadeOutMid > fadeOutNear)
        assertTrue(fadeOutNear > fadeOutEdge)
        assertTrue(fadeOutEdge >= 0)
        assertEquals(fadeOutNear, readSample(output, boundary + 9, 0))
        assertEquals(fadeOutMid, readSample(output, boundary + 99, 0))
    }

    @Test
    fun `splice fade preserves cursor and fades across streaming buffers and multiple splices`() {
        val segments = listOf(
            EdlSegment(0L, 100_000L, 0L),
            EdlSegment(200_000L, 300_000L, 100_000L),
            EdlSegment(400_000L, 500_000L, 200_000L),
        )
        val processor = SpliceFadeAudioProcessor(segments)
        val format = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        processor.flush()

        val amplitude = (Short.MAX_VALUE / 2).toShort()
        val totalFrames = 14_400

        val firstChunkFrames = 4750
        processor.queueInput(pcm16StereoBuffer(firstChunkFrames, amplitude))
        val firstOutput = processor.getOutput()
        assertEquals(firstChunkFrames * 4, firstOutput.remaining())
        assertEquals(firstChunkFrames.toLong(), processor.outputFrameCursor)
        assertEquals(amplitude.toInt(), readSample(firstOutput, 0, 0))
        assertTrue(readSample(firstOutput, firstChunkFrames - 1, 0) in 1 until amplitude.toInt())

        val secondChunkFrames = totalFrames - firstChunkFrames
        processor.queueInput(pcm16StereoBuffer(secondChunkFrames, amplitude))
        val secondOutput = processor.getOutput()
        assertEquals(secondChunkFrames * 4, secondOutput.remaining())
        assertEquals(totalFrames.toLong(), processor.outputFrameCursor)

        // Global frame 4799 (last of segment 1) is index 49 in the second chunk.
        assertEquals(0, readSample(secondOutput, 4799 - firstChunkFrames, 0))
        assertEquals(0, readSample(secondOutput, 4800 - firstChunkFrames, 0))
        assertEquals(0, readSample(secondOutput, 9599 - firstChunkFrames, 0))
        assertEquals(0, readSample(secondOutput, 9600 - firstChunkFrames, 0))
        assertEquals(amplitude.toInt(), readSample(secondOutput, 2400 - firstChunkFrames, 0))
        assertEquals(amplitude.toInt(), readSample(secondOutput, 7200 - firstChunkFrames, 0))
        assertEquals(amplitude.toInt(), readSample(secondOutput, 12_000 - firstChunkFrames, 0))
        assertEquals(amplitude.toInt(), readSample(secondOutput, 14_399 - firstChunkFrames, 0))

        // Flush resets the output cursor for a fresh render.
        processor.flush()
        assertEquals(0L, processor.outputFrameCursor)
        processor.queueInput(pcm16StereoBuffer(4800, amplitude))
        val flushedOutput = processor.getOutput()
        assertEquals(0, readSample(flushedOutput, 4799, 0))
        assertEquals(amplitude.toInt(), readSample(flushedOutput, 2400, 0))
    }

    @Test
    fun `splice fade clamps effective fade for ultra short segments`() {
        val segments = listOf(
            EdlSegment(inPtsUs = 0L, outPtsUs = 100_000L, outOffsetUs = 0L),
            EdlSegment(inPtsUs = 200_000L, outPtsUs = 204_000L, outOffsetUs = 100_000L),
            EdlSegment(inPtsUs = 300_000L, outPtsUs = 400_000L, outOffsetUs = 104_000L),
        )
        val processor = SpliceFadeAudioProcessor(segments, fadeDurationMs = 3.0f)
        val format = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        assertTrue(processor.isActive())
        processor.flush()

        val amplitude = (Short.MAX_VALUE / 2).toShort()
        val firstSegmentFrames = 4800
        val shortSegmentFrames = 192
        val secondBoundary = firstSegmentFrames + shortSegmentFrames
        val totalFrames = firstSegmentFrames + shortSegmentFrames + 4800

        processor.queueInput(pcm16StereoBuffer(totalFrames, amplitude))
        val output = processor.getOutput()
        assertEquals(totalFrames * 4, output.remaining())
        assertEquals(totalFrames.toLong(), processor.outputFrameCursor)

        // Fades on both sides of the ultra-short middle segment still reach exact zero.
        assertEquals(0, readSample(output, firstSegmentFrames - 1, 0))
        assertEquals(0, readSample(output, firstSegmentFrames, 0))
        assertEquals(0, readSample(output, secondBoundary - 1, 0))
        assertEquals(0, readSample(output, secondBoundary, 0))

        // Effective fade clamps to shortSegmentFrames / 2 = 96 frames on both sides.
        val shortFadeFrames = shortSegmentFrames / 2
        assertEquals(
            amplitude.toInt(),
            readSample(output, firstSegmentFrames + shortFadeFrames - 1, 0),
        )
        assertEquals(
            amplitude.toInt(),
            readSample(output, firstSegmentFrames + shortFadeFrames, 0),
        )
        val shortFadeMid = readSample(output, firstSegmentFrames + shortFadeFrames / 2, 0)
        assertTrue(shortFadeMid > 0 && shortFadeMid < amplitude.toInt())

        // Long segments and the stream end remain bit-exact.
        assertEquals(amplitude.toInt(), readSample(output, firstSegmentFrames / 2, 0))
        assertEquals(amplitude.toInt(), readSample(output, firstSegmentFrames - 145, 0))
        assertEquals(amplitude.toInt(), readSample(output, secondBoundary + 2400, 0))
        assertEquals(amplitude.toInt(), readSample(output, totalFrames - 1, 0))
    }

    @Test
    fun `splice fade is inactive for zero or one segment`() {
        val format = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        val singleSegment = listOf(EdlSegment(0L, 100_000L, 0L))

        val single = SpliceFadeAudioProcessor(singleSegment)
        assertSame(AudioFormat.NOT_SET, single.configure(format))
        assertFalse(single.isActive())

        val empty = SpliceFadeAudioProcessor(emptyList())
        assertSame(AudioFormat.NOT_SET, empty.configure(format))
        assertFalse(empty.isActive())
    }

    @Test
    fun `splice fade rejects non PCM16 input when active`() {
        val segments = listOf(
            EdlSegment(0L, 100_000L, 0L),
            EdlSegment(200_000L, 300_000L, 100_000L),
        )
        val processor = SpliceFadeAudioProcessor(segments)
        val floatFormat = AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        assertThrows(UnhandledAudioFormatException::class.java) {
            processor.configure(floatFormat)
        }
    }

    private fun pcm16StereoBuffer(frames: Int, value: Short): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
        val totalSamples = frames * 2
        for (i in 0 until totalSamples) {
            buffer.putShort(value)
        }
        buffer.flip()
        return buffer
    }

    private fun readSample(buffer: ByteBuffer, frame: Int, channel: Int): Int {
        val byteIndex = (frame * 2 + channel) * 2
        return buffer.getShort(byteIndex).toInt()
    }
}
