package app.snapshot.worker

import android.os.PowerManager
import app.snapshot.model.AbsentPolicy
import app.snapshot.model.BoxPx
import app.snapshot.model.FallbackBackground
import app.snapshot.model.JobStage
import app.snapshot.model.OutputSpec
import app.snapshot.model.PipelineConfig
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkerQueueTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `thermal pacing stays normal for none and light statuses`() {
        assertEquals(ThermalPacing(1.0f, 0L), ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_NONE, null))
        assertEquals(ThermalPacing(1.0f, 0L), ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_LIGHT, 0.45f))
        assertEquals(ThermalPacing(1.0f, 0L), ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_LIGHT, 0.799f))
    }

    @Test
    fun `thermal pacing throttles at moderate status or moderate headroom`() {
        assertEquals(
            ThermalPacing(1.5f, 5L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_MODERATE, null),
        )
        assertEquals(
            ThermalPacing(1.5f, 5L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_NONE, 0.80f),
        )
        assertEquals(
            ThermalPacing(1.5f, 5L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_LIGHT, 0.949f),
        )
    }

    @Test
    fun `thermal pacing goes severe at severe status or high headroom`() {
        assertEquals(
            ThermalPacing(2.0f, 20L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_SEVERE, 0.10f),
        )
        assertEquals(
            ThermalPacing(2.0f, 20L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_NONE, 0.95f),
        )
        assertEquals(
            ThermalPacing(2.0f, 20L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_CRITICAL, null),
        )
        assertEquals(
            ThermalPacing(2.0f, 20L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_EMERGENCY, 0.0f),
        )
        assertEquals(
            ThermalPacing(2.0f, 20L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_SHUTDOWN, 0.0f),
        )
    }

    @Test
    fun `thermal pacing treats NaN headroom as unavailable`() {
        assertEquals(
            ThermalPacing(1.0f, 0L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_NONE, Float.NaN),
        )
        assertEquals(
            ThermalPacing(2.0f, 20L),
            ThermalPacer.computePacing(PowerManager.THERMAL_STATUS_SEVERE, Float.NaN),
        )
    }

    @Test
    fun `job state store persists and reloads records atomically`() {
        val dir = tempFolder.newFolder("jobs")
        val store = JobStateStore(dir)
        assertTrue(store.jobs.value.isEmpty())

        val first = QueuedJobRecord(
            jobId = "job-1",
            workRequestId = "work-1",
            sourceUri = "content://media/external/video/media/1",
            displayName = "clip one.mp4",
            stage = JobStage.QUEUED,
            progress = 0f,
            createdAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        store.upsert(first)
        assertEquals(listOf(first), store.jobs.value)
        assertTrue(store.persistedFile.isFile)
        assertFalse(File(dir, JobStateStore.TMP_FILE_NAME).exists())

        val reloaded = JobStateStore(dir)
        assertEquals(listOf(first), reloaded.jobs.value)
        assertEquals(first, reloaded.find("job-1"))
        assertNull(reloaded.find("missing"))
    }

    @Test
    fun `job state store updates progress and terminal output`() {
        val dir = tempFolder.newFolder("updates")
        val store = JobStateStore(dir)
        store.upsert(
            QueuedJobRecord(
                jobId = "job-2",
                workRequestId = "work-2",
                sourceUri = "content://video/2",
                displayName = "dance.mov",
                stage = JobStage.QUEUED,
                createdAtEpochMs = 10L,
                updatedAtEpochMs = 10L,
            )
        )

        val analyzing = store.update("job-2") {
            it.copy(stage = JobStage.RENDERING_PASS3, progress = 0.68f, etaSeconds = 12, updatedAtEpochMs = 20L)
        }
        assertNotNull(analyzing)
        assertEquals(JobStage.RENDERING_PASS3, analyzing?.stage)
        assertEquals(0.68f, analyzing?.progress ?: 0f, 0f)
        assertEquals(12, analyzing?.etaSeconds)

        val completed = store.update("job-2") {
            it.copy(
                stage = JobStage.COMPLETED,
                progress = 1f,
                etaSeconds = 0,
                outputUri = "content://media/external/video/media/99",
                updatedAtEpochMs = 30L,
            )
        }
        assertEquals(JobStage.COMPLETED, completed?.stage)
        assertEquals("content://media/external/video/media/99", completed?.outputUri)
        assertNull(store.update("missing") { it })

        val reloaded = JobStateStore(dir).find("job-2")
        assertEquals(completed, reloaded)
    }

    @Test
    fun `job state store cancel marks active jobs and leaves terminal jobs intact`() {
        val dir = tempFolder.newFolder("cancel")
        val store = JobStateStore(dir)
        store.upsert(
            QueuedJobRecord(
                jobId = "active",
                workRequestId = "w-active",
                sourceUri = "content://video/active",
                displayName = "active.mp4",
                stage = JobStage.RENDERING_PASS3,
                progress = 0.4f,
                etaSeconds = 8,
            )
        )
        store.upsert(
            QueuedJobRecord(
                jobId = "done",
                workRequestId = "w-done",
                sourceUri = "content://video/done",
                displayName = "done.mp4",
                stage = JobStage.COMPLETED,
                progress = 1f,
                outputUri = "content://video/out",
            )
        )

        val cancelled = store.cancel("active")
        assertEquals(JobStage.CANCELLED, cancelled?.stage)
        assertNull(cancelled?.etaSeconds)
        assertTrue(store.isCancelled("active"))
        assertFalse(store.isCancelled("done"))

        val untouched = store.cancel("done")
        assertEquals(JobStage.COMPLETED, untouched?.stage)
        assertNull(store.cancel("unknown"))

        val reloaded = JobStateStore(dir)
        assertEquals(JobStage.CANCELLED, reloaded.find("active")?.stage)
        assertEquals(JobStage.COMPLETED, reloaded.find("done")?.stage)
    }

    @Test
    fun `job state store round-trips escapes unicode and nullable fields`() {
        val dir = tempFolder.newFolder("roundtrip")
        val store = JobStateStore(dir)
        val tricky = QueuedJobRecord(
            jobId = "job-\"quoted\"",
            workRequestId = "work-\\slash",
            sourceUri = "content://media/external/video/media/7?name=a&b=c",
            displayName = "Café 🎬 \"take 2\"\nline\tbreak",
            stage = JobStage.FAILED,
            progress = 0.33333334f,
            etaSeconds = null,
            outputUri = null,
            errorMessage = "Encoder busy: \"try again\" \\ later",
            createdAtEpochMs = Long.MAX_VALUE - 5,
            updatedAtEpochMs = Long.MAX_VALUE - 1,
        )
        store.upsert(tricky)

        val reloaded = JobStateStore(dir).find(tricky.jobId)
        assertEquals(tricky, reloaded)
        assertFalse(File(dir, JobStateStore.TMP_FILE_NAME).exists())
    }

    @Test
    fun `job state store upsert replaces existing record without duplicating and preserves order`() {
        val dir = tempFolder.newFolder("order")
        val store = JobStateStore(dir)
        val a = QueuedJobRecord("a", "wa", "uri:a", "a.mp4", createdAtEpochMs = 1L)
        val b = QueuedJobRecord("b", "wb", "uri:b", "b.mp4", createdAtEpochMs = 2L)
        val c = QueuedJobRecord("c", "wc", "uri:c", "c.mp4", createdAtEpochMs = 3L)
        store.upsert(a)
        store.upsert(b)
        store.upsert(c)
        store.upsert(a.copy(stage = JobStage.ANALYZING_PASS1, progress = 0.2f))

        assertEquals(listOf("a", "b", "c"), store.jobs.value.map { it.jobId })
        assertEquals(JobStage.ANALYZING_PASS1, store.find("a")?.stage)

        val reloaded = JobStateStore(dir)
        assertEquals(listOf("a", "b", "c"), reloaded.jobs.value.map { it.jobId })
        assertEquals(0.2f, reloaded.find("a")?.progress ?: 0f, 0f)
    }

    @Test
    fun `job state store loads empty state when file is missing or corrupt`() {
        val missingDir = tempFolder.newFolder("missing")
        assertTrue(JobStateStore(missingDir).jobs.value.isEmpty())

        val corruptDir = tempFolder.newFolder("corrupt")
        File(corruptDir, JobStateStore.STATE_FILE_NAME).writeText("{not valid json")
        assertTrue(JobStateStore(corruptDir).jobs.value.isEmpty())
    }

    @Test
    fun `job request json round-trips full pipeline config and anchors`() {
        val config = PipelineConfig(
            trackingMode = TrackingMode.INVERSE_REDACT,
            absentPolicy = AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO,
            fallbackBackground = FallbackBackground.BLACK,
            strictSolo = false,
            strictMinAspectRatio = 0.5f,
            strictDeadbandFraction = 0.85f,
            bodyMargin = 0.3f,
            reelsSafeZoneShiftY = 0.08f,
            reidThreshold = 0.71f,
            smoothSigmaUs = 220_000L,
            maxWidthRatePerSec = 0.2f,
            acquireHoldUs = 40_000L,
            graceHoldUs = 150_000L,
            minSegmentDurationUs = 300_000L,
            transitionDurationUs = 50_000L,
            detectionConfThreshold = 0.4f,
            intruderConfThreshold = 0.45f,
            outputSpec = OutputSpec(
                width = 720,
                height = 1280,
                targetBitrateBps = 8_000_000,
                iFrameIntervalSec = 1,
                audioBitrateBps = 128_000,
                preferHevc = true,
            ),
        )
        val request = JobRequest(
            sourceUri = "content://media/external/video/media/42",
            displayName = "skate \"final\".mp4",
            anchors = listOf(
                TargetAnchor(
                    ptsUs = 1_250_000L,
                    box = BoxPx(100f, 200f, 500f, 900f),
                    classId = null,
                ),
                TargetAnchor(
                    ptsUs = 4_500_000L,
                    box = BoxPx(80.5f, 180.25f, 420f, 880f),
                    classId = 0,
                ),
            ),
            config = config,
            publishToGallery = false,
        )

        val restored = JobRequest.fromJson(request.toJson())
        assertEquals(request, restored)
    }
}
