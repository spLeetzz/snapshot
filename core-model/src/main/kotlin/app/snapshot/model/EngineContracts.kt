package app.snapshot.model

/**
 * Deterministic Presence State Machine states (strictly ptsUs-driven).
 */
enum class PresenceState {
    ABSENT,
    ACQUIRING,
    LOCKED,
    GRACE_HOLD,
}

/**
 * Output of TrackletSolver: per-frame resolved target box (aligned 1:1 with TrackCache.frames)
 * plus QA anomalies detected during tracklet linking.
 */
data class SolvedTrack(
    val ptsUs: LongArray,
    val boxes: List<BoxPx?>,
    val confidences: FloatArray,
    val anomalies: List<ConfidenceAnomaly>,
) {
    init {
        require(ptsUs.size == boxes.size && ptsUs.size == confidences.size) {
            "SolvedTrack arrays must have identical length"
        }
    }
}

/**
 * Output of PresenceStateMachine: deterministic state & keep-mask aligned 1:1 with SolvedTrack.
 */
data class PresenceTimeline(
    val ptsUs: LongArray,
    val states: List<PresenceState>,
    val keepMask: BooleanArray,
    /** Filled boxes (during GRACE_HOLD, last known box is held smoothly for continuity). */
    val heldBoxes: List<BoxPx?>,
) {
    init {
        require(ptsUs.size == states.size && ptsUs.size == keepMask.size && ptsUs.size == heldBoxes.size) {
            "PresenceTimeline arrays must have identical length"
        }
    }
}

interface TargetTrackSolver {
    fun solve(
        cache: TrackCache,
        anchors: List<TargetAnchor>,
        config: PipelineConfig,
    ): SolvedTrack
}

interface PresenceEvaluator {
    fun evaluate(
        solved: SolvedTrack,
        config: PipelineConfig,
    ): PresenceTimeline
}
