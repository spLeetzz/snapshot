package app.snapshot.engine

import app.snapshot.model.BoxPx
import app.snapshot.model.PipelineConfig
import app.snapshot.model.PresenceEvaluator
import app.snapshot.model.PresenceState
import app.snapshot.model.PresenceTimeline
import app.snapshot.model.SolvedTrack

/**
 * Deterministic Pass-2 presence state machine driven strictly by microsecond presentation
 * timestamps (never frame indices or nominal fps).
 *
 * State graph:
 *   ABSENT -> ACQUIRING -> LOCKED -> GRACE_HOLD -> ABSENT
 *
 * ACQUIRING spans are only committed when the lock persists for [PipelineConfig.acquireHoldUs].
 * GRACE_HOLD spans are bridged when the target reappears, and retroactively discarded when the
 * target never returns (including at end of stream), so dead air is never padded at segment tails.
 */
class PresenceStateMachine : PresenceEvaluator {

    override fun evaluate(
        solved: SolvedTrack,
        config: PipelineConfig,
    ): PresenceTimeline {
        val n = solved.ptsUs.size
        if (n == 0) {
            return PresenceTimeline(
                ptsUs = LongArray(0),
                states = emptyList(),
                keepMask = BooleanArray(0),
                heldBoxes = emptyList(),
            )
        }

        val ptsUs = solved.ptsUs.copyOf()
        val states = Array(n) { PresenceState.ABSENT }
        val keepMask = BooleanArray(n)
        val heldBoxes = arrayOfNulls<BoxPx>(n)

        var state = PresenceState.ABSENT
        var acquireStartPtsUs = 0L
        var acquireStartIdx = -1
        var graceStartIdx = -1
        var lastBox: BoxPx? = null
        var lastSeenPtsUs = 0L

        for (i in 0 until n) {
            val pts = ptsUs[i]
            val box = solved.boxes[i]

            when (state) {
                PresenceState.ABSENT -> {
                    if (box != null) {
                        if (config.acquireHoldUs <= 0L) {
                            state = PresenceState.LOCKED
                            lastBox = box
                            lastSeenPtsUs = pts
                            states[i] = PresenceState.LOCKED
                            keepMask[i] = true
                            heldBoxes[i] = box
                        } else {
                            state = PresenceState.ACQUIRING
                            acquireStartPtsUs = pts
                            acquireStartIdx = i
                            states[i] = PresenceState.ACQUIRING
                        }
                    } else {
                        states[i] = PresenceState.ABSENT
                    }
                }

                PresenceState.ACQUIRING -> {
                    if (box == null) {
                        val start = if (acquireStartIdx >= 0) acquireStartIdx else i
                        for (j in start..i) {
                            states[j] = PresenceState.ABSENT
                            keepMask[j] = false
                            heldBoxes[j] = null
                        }
                        state = PresenceState.ABSENT
                        acquireStartIdx = -1
                        acquireStartPtsUs = 0L
                    } else if (pts - acquireStartPtsUs >= config.acquireHoldUs) {
                        state = PresenceState.LOCKED
                        val start = if (acquireStartIdx >= 0) acquireStartIdx else i
                        for (j in start..i) {
                            keepMask[j] = true
                            heldBoxes[j] = solved.boxes[j]
                        }
                        states[i] = PresenceState.LOCKED
                        acquireStartIdx = -1
                        acquireStartPtsUs = 0L
                        lastBox = box
                        lastSeenPtsUs = pts
                    } else {
                        states[i] = PresenceState.ACQUIRING
                    }
                }

                PresenceState.LOCKED -> {
                    if (box != null) {
                        lastBox = box
                        lastSeenPtsUs = pts
                        states[i] = PresenceState.LOCKED
                        keepMask[i] = true
                        heldBoxes[i] = box
                    } else if (config.graceHoldUs <= 0L || (pts - lastSeenPtsUs) > config.graceHoldUs) {
                        state = PresenceState.ABSENT
                        lastBox = null
                        states[i] = PresenceState.ABSENT
                    } else {
                        state = PresenceState.GRACE_HOLD
                        graceStartIdx = i
                        states[i] = PresenceState.GRACE_HOLD
                        keepMask[i] = true
                        heldBoxes[i] = lastBox
                    }
                }

                PresenceState.GRACE_HOLD -> {
                    if (box != null) {
                        state = PresenceState.LOCKED
                        graceStartIdx = -1
                        lastBox = box
                        lastSeenPtsUs = pts
                        states[i] = PresenceState.LOCKED
                        keepMask[i] = true
                        heldBoxes[i] = box
                    } else if (pts - lastSeenPtsUs > config.graceHoldUs) {
                        val start = if (graceStartIdx >= 0) graceStartIdx else i
                        for (j in start..i) {
                            states[j] = PresenceState.ABSENT
                            keepMask[j] = false
                            heldBoxes[j] = null
                        }
                        state = PresenceState.ABSENT
                        graceStartIdx = -1
                        lastBox = null
                    } else {
                        states[i] = PresenceState.GRACE_HOLD
                        keepMask[i] = true
                        heldBoxes[i] = lastBox
                    }
                }
            }
        }

        when (state) {
            PresenceState.GRACE_HOLD -> {
                val start = if (graceStartIdx >= 0) graceStartIdx else n - 1
                for (j in start until n) {
                    states[j] = PresenceState.ABSENT
                    keepMask[j] = false
                    heldBoxes[j] = null
                }
            }

            PresenceState.ACQUIRING -> {
                val start = if (acquireStartIdx >= 0) acquireStartIdx else n - 1
                for (j in start until n) {
                    states[j] = PresenceState.ABSENT
                    keepMask[j] = false
                    heldBoxes[j] = null
                }
            }

            else -> Unit
        }

        pruneMicroSegments(
            ptsUs = ptsUs,
            keepMask = keepMask,
            heldBoxes = heldBoxes,
            states = states,
            minSegmentDurationUs = config.minSegmentDurationUs,
        )

        return PresenceTimeline(
            ptsUs = ptsUs,
            states = states.toList(),
            keepMask = keepMask,
            heldBoxes = heldBoxes.toList(),
        )
    }

    private fun pruneMicroSegments(
        ptsUs: LongArray,
        keepMask: BooleanArray,
        heldBoxes: Array<BoxPx?>,
        states: Array<PresenceState>,
        minSegmentDurationUs: Long,
    ) {
        val n = ptsUs.size
        if (n == 0) return

        val frameDurationUs = medianPositiveDeltaUs(ptsUs)
        val originalKeep = keepMask.copyOf()
        val originalHeld = heldBoxes.copyOf()
        val originalStates = states.copyOf()

        val segStarts = ArrayList<Int>()
        val segEnds = ArrayList<Int>()
        var i = 0
        while (i < n) {
            if (!keepMask[i]) {
                i++
                continue
            }
            val start = i
            while (i + 1 < n && keepMask[i + 1]) {
                i++
            }
            segStarts.add(start)
            segEnds.add(i)
            i++
        }
        if (segStarts.isEmpty()) return

        var longestSegIdx = -1
        var longestDurationUs = Long.MIN_VALUE
        var prunedAny = false

        for (segIdx in segStarts.indices) {
            val start = segStarts[segIdx]
            val end = segEnds[segIdx]
            val durationUs = (ptsUs[end] + frameDurationUs) - ptsUs[start]
            if (durationUs > longestDurationUs) {
                longestDurationUs = durationUs
                longestSegIdx = segIdx
            }
            if (durationUs < minSegmentDurationUs) {
                for (j in start..end) {
                    states[j] = PresenceState.ABSENT
                    keepMask[j] = false
                    heldBoxes[j] = null
                }
                prunedAny = true
            }
        }

        if (!prunedAny) return

        var remainingKept = 0
        for (kept in keepMask) {
            if (kept) remainingKept++
        }
        if (remainingKept == 0 && longestSegIdx >= 0) {
            var hadLockedFrame = false
            for (s in originalStates) {
                if (s == PresenceState.LOCKED) {
                    hadLockedFrame = true
                    break
                }
            }
            if (hadLockedFrame) {
                val start = segStarts[longestSegIdx]
                val end = segEnds[longestSegIdx]
                for (j in start..end) {
                    keepMask[j] = originalKeep[j]
                    heldBoxes[j] = originalHeld[j]
                    states[j] = originalStates[j]
                }
            }
        }
    }

    private fun medianPositiveDeltaUs(ptsUs: LongArray): Long {
        if (ptsUs.size < 2) return DEFAULT_FRAME_DURATION_US
        val deltas = ArrayList<Long>(ptsUs.size - 1)
        for (i in 1 until ptsUs.size) {
            val delta = ptsUs[i] - ptsUs[i - 1]
            if (delta > 0L) deltas.add(delta)
        }
        if (deltas.isEmpty()) return DEFAULT_FRAME_DURATION_US
        deltas.sort()
        val mid = deltas.size / 2
        return if (deltas.size % 2 == 1) {
            deltas[mid]
        } else {
            (deltas[mid - 1] + deltas[mid]) / 2L
        }
    }

    private companion object {
        const val DEFAULT_FRAME_DURATION_US: Long = 33_333L
    }
}
