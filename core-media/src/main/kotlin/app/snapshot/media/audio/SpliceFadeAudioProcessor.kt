package app.snapshot.media.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import app.snapshot.model.EdlSegment
import app.snapshot.model.Timebase
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.roundToLong

/**
 * Applies sample-accurate raised-cosine fade-out / fade-in at every EDL splice boundary.
 *
 * The output timeline is the concatenation of [segments], so boundary frame positions are the
 * cumulative sample counts of each segment derived through [Timebase.ptsUsToSamples]. Each splice
 * gets a [fadeDurationMs] fade (3 ms by default) that reaches exact zero on the final frame of the
 * outgoing segment and the first frame of the incoming segment, preventing DC clicks/pops.
 *
 * With zero or one segment the processor reports [AudioFormat.NOT_SET] from [onConfigure] and
 * stays inactive for zero-overhead pass-through. Processing is done in-place on 16-bit PCM shorts
 * with no per-buffer heap allocations.
 */
@UnstableApi
class SpliceFadeAudioProcessor(
    private val segments: List<EdlSegment>,
    private val fadeDurationMs: Float = 3.0f,
) : BaseAudioProcessor() {

    /** Number of output PCM sample frames consumed since the last flush. */
    var outputFrameCursor: Long = 0L
        private set

    private var sampleRate = 0
    private var channelCount = 0
    private var bytesPerFrame = 0
    private var fadeFrames = 0
    private var segmentFrameCounts: LongArray = EMPTY_LONG_ARRAY
    private var boundaries: LongArray = EMPTY_LONG_ARRAY
    private var fadeOutFrames: IntArray = EMPTY_INT_ARRAY
    private var fadeInFrames: IntArray = EMPTY_INT_ARRAY
    private var nextBoundaryIndex = 0

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        bytesPerFrame = inputAudioFormat.bytesPerFrame

        if (segments.size <= 1) {
            fadeFrames = 0
            segmentFrameCounts = EMPTY_LONG_ARRAY
            boundaries = EMPTY_LONG_ARRAY
            fadeOutFrames = EMPTY_INT_ARRAY
            fadeInFrames = EMPTY_INT_ARRAY
            nextBoundaryIndex = 0
            outputFrameCursor = 0L
            return AudioFormat.NOT_SET
        }

        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0 ||
            inputAudioFormat.bytesPerFrame <= 0
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }

        val fadeUs = (fadeDurationMs.coerceAtLeast(0f) * 1000f).roundToLong()
        fadeFrames = Timebase.ptsUsToSamples(fadeUs, inputAudioFormat.sampleRate)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        computeTimeline()
        outputFrameCursor = 0L
        nextBoundaryIndex = 0
        return AudioFormat(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_16BIT)
    }

    private fun computeTimeline() {
        val segmentCount = segments.size
        if (segmentFrameCounts.size != segmentCount) {
            segmentFrameCounts = LongArray(segmentCount)
        }
        for (i in 0 until segmentCount) {
            val segment = segments[i]
            val startFrame = Timebase.ptsUsToSamples(segment.inPtsUs, sampleRate)
            val endFrame = Timebase.ptsUsToSamples(segment.outPtsUs, sampleRate)
            segmentFrameCounts[i] = (endFrame - startFrame).coerceAtLeast(0L)
        }

        val boundaryCount = segmentCount - 1
        if (boundaries.size != boundaryCount) {
            boundaries = LongArray(boundaryCount)
            fadeOutFrames = IntArray(boundaryCount)
            fadeInFrames = IntArray(boundaryCount)
        }
        var cumulativeFrames = 0L
        for (i in 0 until boundaryCount) {
            cumulativeFrames += segmentFrameCounts[i]
            boundaries[i] = cumulativeFrames
            val outgoingHalf = (segmentFrameCounts[i] / 2L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            val incomingHalf = (segmentFrameCounts[i + 1] / 2L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            fadeOutFrames[i] = minOf(fadeFrames, outgoingHalf)
            fadeInFrames[i] = minOf(fadeFrames, incomingHalf)
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (bytesPerFrame <= 0 || remaining < bytesPerFrame) {
            if (remaining > 0 && bytesPerFrame <= 0) {
                inputBuffer.position(inputBuffer.limit())
            }
            return
        }

        val frames = remaining / bytesPerFrame
        val outputBytes = frames * bytesPerFrame
        val outputBuffer = replaceOutputBuffer(outputBytes)
        val startFrame = outputFrameCursor
        val endFrame = startFrame + frames.toLong()

        while (nextBoundaryIndex < boundaries.size && boundaries[nextBoundaryIndex] < startFrame) {
            nextBoundaryIndex++
        }

        val boundaryNearBuffer =
            (nextBoundaryIndex < boundaries.size &&
                boundaries[nextBoundaryIndex] - fadeOutFrames[nextBoundaryIndex].toLong() < endFrame) ||
                (nextBoundaryIndex > 0 &&
                    boundaries[nextBoundaryIndex - 1] + fadeInFrames[nextBoundaryIndex - 1].toLong() > startFrame)

        if (fadeFrames <= 0 || !boundaryNearBuffer) {
            copyFrames(inputBuffer, outputBuffer, outputBytes)
            outputFrameCursor = endFrame
            return
        }

        var frame = startFrame
        var framesRemaining = frames
        while (framesRemaining > 0) {
            while (nextBoundaryIndex < boundaries.size && boundaries[nextBoundaryIndex] < frame) {
                nextBoundaryIndex++
            }

            var gain = 1f
            if (nextBoundaryIndex < boundaries.size) {
                val fadeOut = fadeOutFrames[nextBoundaryIndex]
                if (fadeOut > 0) {
                    val distanceToBoundary = boundaries[nextBoundaryIndex] - frame
                    if (distanceToBoundary > 0L && distanceToBoundary <= fadeOut.toLong()) {
                        val fadeIndex = distanceToBoundary - 1L
                        gain = raisedCosine(fadeIndex, fadeOut)
                    }
                }
            }

            val boundaryIndexAtOrBefore = when {
                nextBoundaryIndex < boundaries.size && boundaries[nextBoundaryIndex] == frame ->
                    nextBoundaryIndex
                nextBoundaryIndex > 0 -> nextBoundaryIndex - 1
                else -> -1
            }
            if (boundaryIndexAtOrBefore >= 0) {
                val fadeIn = fadeInFrames[boundaryIndexAtOrBefore]
                if (fadeIn > 0) {
                    val framesSinceBoundary = frame - boundaries[boundaryIndexAtOrBefore]
                    if (framesSinceBoundary >= 0L && framesSinceBoundary < fadeIn.toLong()) {
                        gain *= raisedCosine(framesSinceBoundary, fadeIn)
                    }
                }
            }

            if (gain == 1f) {
                for (channel in 0 until channelCount) {
                    outputBuffer.putShort(inputBuffer.getShort())
                }
            } else {
                for (channel in 0 until channelCount) {
                    val sample = inputBuffer.getShort().toInt()
                    val scaled = round(sample.toFloat() * gain).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    outputBuffer.putShort(scaled.toShort())
                }
            }
            frame++
            framesRemaining--
        }
        outputBuffer.flip()
        outputFrameCursor = frame
    }

    private fun copyFrames(inputBuffer: ByteBuffer, outputBuffer: ByteBuffer, bytes: Int) {
        val remaining = inputBuffer.remaining()
        if (remaining == bytes) {
            outputBuffer.put(inputBuffer)
        } else {
            val oldLimit = inputBuffer.limit()
            inputBuffer.limit(inputBuffer.position() + bytes)
            outputBuffer.put(inputBuffer)
            inputBuffer.limit(oldLimit)
        }
        outputBuffer.flip()
    }

    private fun raisedCosine(frameOffset: Long, effectiveFadeFrames: Int): Float {
        if (effectiveFadeFrames <= 1) {
            return 0f
        }
        if (frameOffset <= 0L) {
            return 0f
        }
        if (frameOffset >= (effectiveFadeFrames - 1).toLong()) {
            return 1f
        }
        val u = frameOffset.toFloat() / (effectiveFadeFrames - 1).toFloat()
        return 0.5f * (1f - cos(PI_F * u))
    }

    override fun onFlush() {
        outputFrameCursor = 0L
        nextBoundaryIndex = 0
    }

    override fun onReset() {
        outputFrameCursor = 0L
        nextBoundaryIndex = 0
        fadeFrames = 0
        segmentFrameCounts = EMPTY_LONG_ARRAY
        boundaries = EMPTY_LONG_ARRAY
        fadeOutFrames = EMPTY_INT_ARRAY
        fadeInFrames = EMPTY_INT_ARRAY
        sampleRate = 0
        channelCount = 0
        bytesPerFrame = 0
    }

    companion object {
        private const val PI_F = 3.1415927f
        private val EMPTY_LONG_ARRAY = LongArray(0)
        private val EMPTY_INT_ARRAY = IntArray(0)
    }
}
