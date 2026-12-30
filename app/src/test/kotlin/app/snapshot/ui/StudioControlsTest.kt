package app.snapshot.ui

import app.snapshot.model.AbsentPolicy
import app.snapshot.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
