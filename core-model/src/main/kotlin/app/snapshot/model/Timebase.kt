package app.snapshot.model

/**
 * Microsecond presentation timestamp (1 / 1,000,000 s).
 * All tracking, smoothing, FSM transitions, and EDL cut boundaries use ptsUs strictly —
 * NEVER frameIndex / fps — so VFR phone footage never drifts.
 */
typealias PtsUs = Long

object Timebase {
    const val US_PER_MS: Long = 1_000L
    const val US_PER_SEC: Long = 1_000_000L
    const val UNSET_PTS: PtsUs = Long.MIN_VALUE

    fun msToUs(ms: Long): PtsUs = ms * US_PER_MS
    fun secToUs(sec: Double): PtsUs = kotlin.math.round(sec * US_PER_SEC).toLong()
    fun usToSec(us: PtsUs): Double = us.toDouble() / US_PER_SEC.toDouble()

    /**
     * Exact sample-count master clock for audio splice PTS rebasing:
     * outPtsUs = (samplesWritten * 1_000_000L) / sampleRate
     */
    fun samplesToPtsUs(samples: Long, sampleRate: Int): PtsUs {
        require(sampleRate > 0) { "sampleRate must be > 0, got $sampleRate" }
        require(samples >= 0L) { "samples must be >= 0, got $samples" }
        // Avoid overflow for long streams: divide whole seconds first
        val wholeSec = samples / sampleRate
        val rem = samples % sampleRate
        return wholeSec * US_PER_SEC + (rem * US_PER_SEC) / sampleRate
    }

    fun ptsUsToSamples(ptsUs: PtsUs, sampleRate: Int): Long {
        require(sampleRate > 0) { "sampleRate must be > 0, got $sampleRate" }
        require(ptsUs >= 0L) { "ptsUs must be >= 0, got $ptsUs" }
        val wholeSec = ptsUs / US_PER_SEC
        val remUs = ptsUs % US_PER_SEC
        return wholeSec * sampleRate + kotlin.math.round(remUs.toDouble() * sampleRate / US_PER_SEC).toLong()
    }
}
