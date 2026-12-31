package app.snapshot.ui

import app.snapshot.model.AbsentPolicy
import app.snapshot.model.BoxPx
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioControlsTest {

    @Test
    fun `default studio controls map to strict solo trim-av lock-follow config`() {
        val cfg = StudioControls().toPipelineConfig()
        assertEquals(TrackingMode.LOCK_FOLLOW, cfg.trackingMode)
        assertEquals(AbsentPolicy.TRIM_AV, cfg.absentPolicy)
        assertTrue(cfg.strictSolo)
        assertEquals(0f, cfg.reelsSafeZoneShiftY, 1e-6f)
        assertFalse(cfg.outputSpec.preferHevc)
    }

    @Test
    fun `reels safe-zone and inverse redact map cleanly into PipelineConfig`() {
        val cfg = StudioControls(
            absentPolicy = AbsentPolicy.SNAP_WIDE_KEEP_AUDIO,
            strictSolo = false,
            reelsSafeZone = true,
            inverseRedact = true,
            preferHevc = true,
        ).toPipelineConfig()
        assertEquals(TrackingMode.INVERSE_REDACT, cfg.trackingMode)
        assertEquals(AbsentPolicy.SNAP_WIDE_KEEP_AUDIO, cfg.absentPolicy)
        assertFalse(cfg.strictSolo)
        assertEquals(StudioControls.REELS_SAFE_ZONE_SHIFT_Y, cfg.reelsSafeZoneShiftY, 1e-6f)
        assertTrue(cfg.outputSpec.preferHevc)
    }

    @Test
    fun `edit history supports undo redo and clears redo on new edit`() {
        val history = StudioEditHistory()
        val anchor1 = TargetAnchor(1_000_000L, BoxPx(10f, 20f, 110f, 220f), 0)
        val s0 = StudioEditSnapshot(emptyList(), StudioControls())
        val s1 = StudioEditSnapshot(listOf(anchor1), StudioControls())
        val s2 = StudioEditSnapshot(listOf(anchor1), StudioControls(strictSolo = false))

        assertFalse(history.canUndo)
        assertFalse(history.canRedo)
        assertNull(history.undo(s0))

        history.recordBeforeChange(s0, nowMs = 1000L)
        history.recordBeforeChange(s1, nowMs = 2000L)
        assertTrue(history.canUndo)
        assertFalse(history.canRedo)

        val u1 = history.undo(s2)
        assertEquals(s1, u1)
        assertTrue(history.canUndo)
        assertTrue(history.canRedo)

        val u0 = history.undo(s1)
        assertEquals(s0, u0)
        assertFalse(history.canUndo)
        assertTrue(history.canRedo)

        val r1 = history.redo(s0)
        assertEquals(s1, r1)

        // New edit clears redo stack.
        history.recordBeforeChange(s1, nowMs = 3000L)
        assertFalse(history.canRedo)
        assertTrue(history.canUndo)
    }

    @Test
    fun `edit history coalesces continuous slider drags within window`() {
        val history = StudioEditHistory(coalesceWindowMs = 800L)
        val start = StudioEditSnapshot(emptyList(), StudioControls(bodyMargin = 0.20f))
        val mid = StudioEditSnapshot(emptyList(), StudioControls(bodyMargin = 0.28f))
        val end = StudioEditSnapshot(emptyList(), StudioControls(bodyMargin = 0.35f))

        history.recordBeforeChange(start, coalesceKey = "bodyMargin", nowMs = 1000L)
        history.recordBeforeChange(mid, coalesceKey = "bodyMargin", nowMs = 1200L)
        history.recordBeforeChange(end, coalesceKey = "bodyMargin", nowMs = 1500L)

        // A single undo jumps straight back to start instead of stepping through every slider tick.
        val undone = history.undo(StudioEditSnapshot(emptyList(), StudioControls(bodyMargin = 0.40f)))
        assertNotNull(undone)
        assertEquals(0.20f, undone!!.controls.bodyMargin, 1e-6f)
        assertFalse(history.canUndo)
    }
}
