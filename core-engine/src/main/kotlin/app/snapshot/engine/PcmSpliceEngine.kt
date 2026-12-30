package app.snapshot.engine

import app.snapshot.model.EdlSegment
import app.snapshot.model.PtsUs
import app.snapshot.model.Timebase
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Sample-accurate mapping from output audio frames to source audio frames for one EDL segment.
 */
data class AudioSampleSpan(
    val inStartFrame: Long,
    val inEndFrame: Long,
    val outStartFrame: Long,
    val frameCount: Long = inEndFrame - inStartFrame,
) {
    init {
        require(inStartFrame >= 0L) { "inStartFrame must be >= 0, got $inStartFrame" }
        require(inEndFrame >= inStartFrame) {
            "inEndFrame ($inEndFrame) must be >= inStartFrame ($inStartFrame)"
        }
        require(outStartFrame >= 0L) { "outStartFrame must be >= 0, got $outStartFrame" }
        require(frameCount >= 0L) { "frameCount must be >= 0, got $frameCount" }
        require(frameCount == inEndFrame - inStartFrame) {
            "frameCount ($frameCount) must equal inEndFrame - inStartFrame (${inEndFrame - inStartFrame})"
        }
    }

    val outEndFrame: Long get() = outStartFrame + frameCount
}

/**
 * Pure PCM_16BIT splice & 3 ms raised-cosine boundary fade engine.
 *
 * Hot loops operate in-place on interleaved [ShortArray] or little-endian [ByteBuffer] buffers
 * with zero heap allocations. Fade curve is `gain(u) = 0.5 * (1 - cos(PI * u))`, `u in [0, 1]`.
 */
class PcmSpliceEngine(
    val sampleRate: Int,
    val channels: Int,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be > 0, got $sampleRate" }
        require(channels > 0) { "channels must be > 0, got $channels" }
    }

    /** 3 ms fade length per channel: `round(0.003 * sampleRate)` frames. */
    val fadeSamples: Int = round(0.003 * sampleRate.toDouble()).toInt().coerceAtLeast(0)

    private val bytesPerFrame: Int = channels * 2

    /** Converts EDL segments into sample-accurate source/output frame spans. */
    fun buildSampleSpans(segments: List<EdlSegment>): List<AudioSampleSpan> =
        buildSampleSpans(segments, sampleRate)

    /** Total output duration in microseconds from the sample-count master clock. */
    fun outputDurationUs(spans: List<AudioSampleSpan>): PtsUs =
        Timebase.samplesToPtsUs(totalOutputFrames(spans), sampleRate)

    /**
     * Applies fade-in/fade-out gains in-place to an output PCM chunk of [frameCount] frames
     * starting at output frame [currentFrameIndex].
     *
     * Internal segment boundaries always fade (`segmentIndex > 0` fade-in,
     * `segmentIndex < lastIndex` fade-out); outer timeline edges fade only when
     * [outerFadeIn] / [outerFadeOut] are enabled. Middle frames stay bit-exact untouched.
     */
    fun applyFadesInPlace(
        pcm: ShortArray,
        frameCount: Int,
        spans: List<AudioSampleSpan>,
        currentFrameIndex: Long,
        outerFadeIn: Boolean = false,
        outerFadeOut: Boolean = false,
    ) {
        require(frameCount >= 0) { "frameCount must be >= 0, got $frameCount" }
        require(frameCount.toLong() * channels.toLong() <= pcm.size.toLong()) {
            "Buffer too small: need ${frameCount * channels} samples, have ${pcm.size}"
        }
        if (frameCount == 0 || spans.isEmpty()) return

        val chunkStart = currentFrameIndex
        val chunkEnd = currentFrameIndex + frameCount.toLong()
        val lastSpanIndex = spans.lastIndex
        var spanIdx = findFirstSpan(spans, chunkStart)
        var outFrame = chunkStart
        while (outFrame < chunkEnd) {
            while (spanIdx < spans.size && spans[spanIdx].outEndFrame <= outFrame) {
                spanIdx++
            }
            if (spanIdx >= spans.size) break
            val span = spans[spanIdx]
            val spanStart = span.outStartFrame
            val spanEnd = span.outEndFrame
            if (outFrame < spanStart) {
                outFrame = min(chunkEnd, spanStart)
                continue
            }
            val segEnd = min(chunkEnd, spanEnd)
            applySpanFadesShort(pcm, chunkStart, span, spanIdx, lastSpanIndex, outFrame, segEnd, outerFadeIn, outerFadeOut)
            outFrame = segEnd
            spanIdx++
        }
    }

    /**
     * Applies fade-in/fade-out gains in-place to a little-endian PCM_16BIT [ByteBuffer].
     * Frames start at the buffer's current position; position/limit are left untouched.
     */
    fun applyFadesInPlace(
        pcm: ByteBuffer,
        frameCount: Int,
        spans: List<AudioSampleSpan>,
        currentFrameIndex: Long,
        outerFadeIn: Boolean = false,
        outerFadeOut: Boolean = false,
    ) {
        require(frameCount >= 0) { "frameCount must be >= 0, got $frameCount" }
        require(frameCount.toLong() * bytesPerFrame.toLong() <= pcm.remaining().toLong()) {
            "Buffer too small: need ${frameCount * bytesPerFrame} bytes, have ${pcm.remaining()}"
        }
        if (frameCount == 0 || spans.isEmpty()) return
        if (pcm.order() != ByteOrder.LITTLE_ENDIAN) pcm.order(ByteOrder.LITTLE_ENDIAN)

        val baseByte = pcm.position()
        val chunkStart = currentFrameIndex
        val chunkEnd = currentFrameIndex + frameCount.toLong()
        val lastSpanIndex = spans.lastIndex
        var spanIdx = findFirstSpan(spans, chunkStart)
        var outFrame = chunkStart
        while (outFrame < chunkEnd) {
            while (spanIdx < spans.size && spans[spanIdx].outEndFrame <= outFrame) {
                spanIdx++
            }
            if (spanIdx >= spans.size) break
            val span = spans[spanIdx]
            val spanStart = span.outStartFrame
            val spanEnd = span.outEndFrame
            if (outFrame < spanStart) {
                outFrame = min(chunkEnd, spanStart)
                continue
            }
            val segEnd = min(chunkEnd, spanEnd)
            applySpanFadesBuffer(pcm, baseByte, chunkStart, span, spanIdx, lastSpanIndex, outFrame, segEnd, outerFadeIn, outerFadeOut)
            outFrame = segEnd
            spanIdx++
        }
    }

    /**
     * Copies spliced output frames [outputStartFrame, outputStartFrame + frameCount) from [input]
     * (which holds source frames starting at [inputStartFrame]) into [output], applying boundary
     * fades while copying. Zero heap allocations; supports in-place compaction when `input === output`
     * and `outputStartFrame == inputStartFrame` (source frame index is always >= output frame index
     * for monotonic EDL segments).
     */
    fun spliceInto(
        input: ShortArray,
        inputStartFrame: Long,
        output: ShortArray,
        outputStartFrame: Long,
        frameCount: Int,
        spans: List<AudioSampleSpan>,
        outerFadeIn: Boolean = false,
        outerFadeOut: Boolean = false,
    ) {
        require(inputStartFrame >= 0L) { "inputStartFrame must be >= 0, got $inputStartFrame" }
        require(outputStartFrame >= 0L) { "outputStartFrame must be >= 0, got $outputStartFrame" }
        require(frameCount >= 0) { "frameCount must be >= 0, got $frameCount" }
        require(frameCount.toLong() * channels.toLong() <= output.size.toLong()) {
            "Output buffer too small: need ${frameCount * channels} samples, have ${output.size}"
        }
        if (frameCount == 0) return
        val inputFrames = (input.size / channels).toLong()
        val inputEndFrame = inputStartFrame + inputFrames
        val chunkStart = outputStartFrame
        val chunkEnd = outputStartFrame + frameCount.toLong()
        val lastSpanIndex = spans.lastIndex
        var spanIdx = findFirstSpan(spans, chunkStart)
        var outFrame = chunkStart
        while (outFrame < chunkEnd) {
            while (spanIdx < spans.size && spans[spanIdx].outEndFrame <= outFrame) {
                spanIdx++
            }
            if (spanIdx >= spans.size) {
                zeroShort(output, outFrame - chunkStart, chunkEnd - chunkStart)
                break
            }
            val span = spans[spanIdx]
            if (outFrame < span.outStartFrame) {
                val gapEnd = min(chunkEnd, span.outStartFrame)
                zeroShort(output, outFrame - chunkStart, gapEnd - chunkStart)
                outFrame = gapEnd
                continue
            }
            val spanStart = span.outStartFrame
            val spanEnd = span.outEndFrame
            val segEnd = min(chunkEnd, spanEnd)
            val fade = fadeLength(span.frameCount)
            val fadeInActive = spanIdx > 0 || (spanIdx == 0 && outerFadeIn)
            val fadeOutActive = spanIdx < lastSpanIndex || (spanIdx == lastSpanIndex && outerFadeOut)
            var f = outFrame
            while (f < segEnd) {
                val local = f - spanStart
                val srcFrame = span.inStartFrame + local
                val outBase = ((f - chunkStart) * channels).toInt()
                if (srcFrame < inputStartFrame || srcFrame >= inputEndFrame) {
                    var c = 0
                    while (c < channels) {
                        output[outBase + c] = 0
                        c++
                    }
                    f++
                    continue
                }
                val srcBase = ((srcFrame - inputStartFrame) * channels).toInt()
                val gain = frameGain(local, span, fade, fadeInActive, fadeOutActive)
                if (gain >= 1.0) {
                    var c = 0
                    while (c < channels) {
                        output[outBase + c] = input[srcBase + c]
                        c++
                    }
                } else {
                    var c = 0
                    while (c < channels) {
                        output[outBase + c] = scaleSample(input[srcBase + c], gain)
                        c++
                    }
                }
                f++
            }
            outFrame = segEnd
            spanIdx++
        }
    }

    /** Little-endian [ByteBuffer] counterpart of [spliceInto] (see ShortArray overload). */
    fun spliceInto(
        input: ByteBuffer,
        inputStartFrame: Long,
        output: ByteBuffer,
        outputStartFrame: Long,
        frameCount: Int,
        spans: List<AudioSampleSpan>,
        outerFadeIn: Boolean = false,
        outerFadeOut: Boolean = false,
    ) {
        require(inputStartFrame >= 0L) { "inputStartFrame must be >= 0, got $inputStartFrame" }
        require(outputStartFrame >= 0L) { "outputStartFrame must be >= 0, got $outputStartFrame" }
        require(frameCount >= 0) { "frameCount must be >= 0, got $frameCount" }
        require(frameCount.toLong() * bytesPerFrame.toLong() <= output.remaining().toLong()) {
            "Output buffer too small: need ${frameCount * bytesPerFrame} bytes, have ${output.remaining()}"
        }
        if (frameCount == 0) return
        if (input.order() != ByteOrder.LITTLE_ENDIAN) input.order(ByteOrder.LITTLE_ENDIAN)
        if (output.order() != ByteOrder.LITTLE_ENDIAN) output.order(ByteOrder.LITTLE_ENDIAN)

        val inputBase = input.position()
        val outputBase = output.position()
        val inputFrames = (input.remaining() / bytesPerFrame).toLong()
        val inputEndFrame = inputStartFrame + inputFrames
        val chunkStart = outputStartFrame
        val chunkEnd = outputStartFrame + frameCount.toLong()
        val lastSpanIndex = spans.lastIndex
        var spanIdx = findFirstSpan(spans, chunkStart)
        var outFrame = chunkStart
        while (outFrame < chunkEnd) {
            while (spanIdx < spans.size && spans[spanIdx].outEndFrame <= outFrame) {
                spanIdx++
            }
            if (spanIdx >= spans.size) {
                zeroBuffer(output, outputBase, outFrame - chunkStart, chunkEnd - chunkStart)
                break
            }
            val span = spans[spanIdx]
            if (outFrame < span.outStartFrame) {
                val gapEnd = min(chunkEnd, span.outStartFrame)
                zeroBuffer(output, outputBase, outFrame - chunkStart, gapEnd - chunkStart)
                outFrame = gapEnd
                continue
            }
            val spanStart = span.outStartFrame
            val spanEnd = span.outEndFrame
            val segEnd = min(chunkEnd, spanEnd)
            val fade = fadeLength(span.frameCount)
            val fadeInActive = spanIdx > 0 || (spanIdx == 0 && outerFadeIn)
            val fadeOutActive = spanIdx < lastSpanIndex || (spanIdx == lastSpanIndex && outerFadeOut)
            var f = outFrame
            while (f < segEnd) {
                val local = f - spanStart
                val srcFrame = span.inStartFrame + local
                val outByte = outputBase + ((f - chunkStart) * bytesPerFrame).toInt()
                if (srcFrame < inputStartFrame || srcFrame >= inputEndFrame) {
                    var c = 0
                    while (c < channels) {
                        output.putShort(outByte + c * 2, 0)
                        c++
                    }
                    f++
                    continue
                }
                val srcByte = inputBase + ((srcFrame - inputStartFrame) * bytesPerFrame).toInt()
                val gain = frameGain(local, span, fade, fadeInActive, fadeOutActive)
                if (gain >= 1.0) {
                    var c = 0
                    while (c < channels) {
                        val idx = c * 2
                        output.putShort(outByte + idx, input.getShort(srcByte + idx))
                        c++
                    }
                } else {
                    var c = 0
                    while (c < channels) {
                        val idx = c * 2
                        output.putShort(outByte + idx, scaleSample(input.getShort(srcByte + idx), gain))
                        c++
                    }
                }
                f++
            }
            outFrame = segEnd
            spanIdx++
        }
    }

    private fun applySpanFadesShort(
        pcm: ShortArray,
        chunkStart: Long,
        span: AudioSampleSpan,
        spanIndex: Int,
        lastSpanIndex: Int,
        rangeStart: Long,
        rangeEnd: Long,
        outerFadeIn: Boolean,
        outerFadeOut: Boolean,
    ) {
        val fade = fadeLength(span.frameCount)
        if (fade <= 0L) return
        val spanStart = span.outStartFrame
        val spanEnd = span.outEndFrame
        val fadeInActive = spanIndex > 0 || (spanIndex == 0 && outerFadeIn)
        val fadeOutActive = spanIndex < lastSpanIndex || (spanIndex == lastSpanIndex && outerFadeOut)
        val denom = if (fade > 1L) (fade - 1L).toDouble() else 1.0

        if (fadeInActive) {
            val start = max(rangeStart, spanStart)
            val end = min(rangeEnd, spanStart + fade)
            var f = start
            while (f < end) {
                val local = f - spanStart
                val gain = raisedCosineGain(local.toDouble() / denom)
                if (gain < 1.0) {
                    applyGainShort(pcm, ((f - chunkStart) * channels).toInt(), gain)
                }
                f++
            }
        }
        if (fadeOutActive) {
            val start = max(rangeStart, spanEnd - fade)
            val end = min(rangeEnd, spanEnd)
            var f = start
            while (f < end) {
                val remaining = spanEnd - 1L - f
                val gain = raisedCosineGain(remaining.toDouble() / denom)
                if (gain < 1.0) {
                    applyGainShort(pcm, ((f - chunkStart) * channels).toInt(), gain)
                }
                f++
            }
        }
    }

    private fun applySpanFadesBuffer(
        pcm: ByteBuffer,
        baseByte: Int,
        chunkStart: Long,
        span: AudioSampleSpan,
        spanIndex: Int,
        lastSpanIndex: Int,
        rangeStart: Long,
        rangeEnd: Long,
        outerFadeIn: Boolean,
        outerFadeOut: Boolean,
    ) {
        val fade = fadeLength(span.frameCount)
        if (fade <= 0L) return
        val spanStart = span.outStartFrame
        val spanEnd = span.outEndFrame
        val fadeInActive = spanIndex > 0 || (spanIndex == 0 && outerFadeIn)
        val fadeOutActive = spanIndex < lastSpanIndex || (spanIndex == lastSpanIndex && outerFadeOut)
        val denom = if (fade > 1L) (fade - 1L).toDouble() else 1.0

        if (fadeInActive) {
            val start = max(rangeStart, spanStart)
            val end = min(rangeEnd, spanStart + fade)
            var f = start
            while (f < end) {
                val local = f - spanStart
                val gain = raisedCosineGain(local.toDouble() / denom)
                if (gain < 1.0) {
                    applyGainBuffer(pcm, baseByte + ((f - chunkStart) * bytesPerFrame).toInt(), gain)
                }
                f++
            }
        }
        if (fadeOutActive) {
            val start = max(rangeStart, spanEnd - fade)
            val end = min(rangeEnd, spanEnd)
            var f = start
            while (f < end) {
                val remaining = spanEnd - 1L - f
                val gain = raisedCosineGain(remaining.toDouble() / denom)
                if (gain < 1.0) {
                    applyGainBuffer(pcm, baseByte + ((f - chunkStart) * bytesPerFrame).toInt(), gain)
                }
                f++
            }
        }
    }

    private fun applyGainShort(pcm: ShortArray, baseSampleIndex: Int, gain: Double) {
        var c = 0
        while (c < channels) {
            val idx = baseSampleIndex + c
            pcm[idx] = scaleSample(pcm[idx], gain)
            c++
        }
    }

    private fun applyGainBuffer(pcm: ByteBuffer, frameByteIndex: Int, gain: Double) {
        var c = 0
        while (c < channels) {
            val idx = frameByteIndex + c * 2
            pcm.putShort(idx, scaleSample(pcm.getShort(idx), gain))
            c++
        }
    }

    private fun zeroShort(pcm: ShortArray, startFrameInChunk: Long, endFrameInChunk: Long) {
        var idx = (startFrameInChunk * channels).toInt()
        val end = (endFrameInChunk * channels).toInt()
        while (idx < end) {
            pcm[idx] = 0
            idx++
        }
    }

    private fun zeroBuffer(
        pcm: ByteBuffer,
        baseByte: Int,
        startFrameInChunk: Long,
        endFrameInChunk: Long,
    ) {
        var byteIdx = baseByte + (startFrameInChunk * bytesPerFrame).toInt()
        val endByte = baseByte + (endFrameInChunk * bytesPerFrame).toInt()
        while (byteIdx < endByte) {
            pcm.putShort(byteIdx, 0)
            byteIdx += 2
        }
    }

    private fun fadeLength(spanFrames: Long): Long {
        if (spanFrames <= 0L) return 0L
        val base = fadeSamples.toLong()
        if (base <= 0L) return 0L
        return if (spanFrames < 2L * base) spanFrames / 2L else base
    }

    private fun frameGain(
        localFrame: Long,
        span: AudioSampleSpan,
        fade: Long,
        fadeInActive: Boolean,
        fadeOutActive: Boolean,
    ): Double {
        if (fade <= 0L) return 1.0
        val denom = if (fade > 1L) (fade - 1L).toDouble() else 1.0
        if (fadeInActive && localFrame < fade) {
            return raisedCosineGain(localFrame.toDouble() / denom)
        }
        if (fadeOutActive) {
            val remaining = span.frameCount - 1L - localFrame
            if (remaining < fade) {
                return raisedCosineGain(remaining.toDouble() / denom)
            }
        }
        return 1.0
    }

    private fun raisedCosineGain(u: Double): Double = 0.5 * (1.0 - cos(PI * u))

    private fun scaleSample(sample: Short, gain: Double): Short {
        if (gain >= 1.0) return sample
        if (gain <= 0.0) return 0
        val scaled = Math.round(sample.toDouble() * gain)
        return scaled.coerceIn(-32768L, 32767L).toShort()
    }

    private fun findFirstSpan(spans: List<AudioSampleSpan>, outputFrame: Long): Int {
        var lo = 0
        var hi = spans.size - 1
        var ans = spans.size
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (spans[mid].outEndFrame > outputFrame) {
                ans = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return ans
    }

    companion object {
        /** Converts EDL segments into sample-accurate spans using the sample-count master clock. */
        fun buildSampleSpans(segments: List<EdlSegment>, sampleRate: Int): List<AudioSampleSpan> {
            require(sampleRate > 0) { "sampleRate must be > 0, got $sampleRate" }
            if (segments.isEmpty()) return emptyList()
            val spans = ArrayList<AudioSampleSpan>(segments.size)
            var outCursor = 0L
            for (segment in segments) {
                val inStart = Timebase.ptsUsToSamples(segment.inPtsUs, sampleRate)
                val inEnd = Timebase.ptsUsToSamples(segment.outPtsUs, sampleRate)
                val frameCount = (inEnd - inStart).coerceAtLeast(0L)
                spans.add(
                    AudioSampleSpan(
                        inStartFrame = inStart,
                        inEndFrame = inStart + frameCount,
                        outStartFrame = outCursor,
                        frameCount = frameCount,
                    ),
                )
                outCursor += frameCount
            }
            return spans
        }

        /** Total output frames across spans (sum of frame counts). */
        fun totalOutputFrames(spans: List<AudioSampleSpan>): Long {
            var total = 0L
            for (span in spans) total += span.frameCount
            return total
        }

        /** Master-clock output duration: `Timebase.samplesToPtsUs(totalOutFrames, sampleRate)`. */
        fun outputDurationUs(spans: List<AudioSampleSpan>, sampleRate: Int): PtsUs =
            Timebase.samplesToPtsUs(totalOutputFrames(spans), sampleRate)
    }
}
