package app.snapshot.worker

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import app.snapshot.model.BoxPx
import app.snapshot.model.JobStage
import app.snapshot.model.OutputSpec
import app.snapshot.model.PipelineConfig
import app.snapshot.model.TargetAnchor
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/**
 * Immutable export request handed to the worker. Serialized into WorkManager input data as a
 * compact JSON string so retries and process restarts keep the exact user intent.
 */
data class JobRequest(
    val sourceUri: String,
    val displayName: String,
    val anchors: List<TargetAnchor>,
    val config: PipelineConfig = PipelineConfig(),
    val publishToGallery: Boolean = true,
) {
    internal fun toJson(): String = MiniJson.stringify(
        linkedMapOf(
            "sourceUri" to sourceUri,
            "displayName" to displayName,
            "publishToGallery" to publishToGallery,
            "anchors" to anchors.map { anchor ->
                linkedMapOf(
                    "ptsUs" to anchor.ptsUs,
                    "x1" to anchor.box.x1,
                    "y1" to anchor.box.y1,
                    "x2" to anchor.box.x2,
                    "y2" to anchor.box.y2,
                    "classId" to anchor.classId,
                )
            },
            "config" to config.toJsonMap(),
        )
    )

    internal companion object {
        fun fromJson(json: String): JobRequest {
            val root = MiniJson.parse(json) as? Map<*, *>
                ?: throw IllegalArgumentException("Job request must be a JSON object")
            val anchors = (root["anchors"] as? List<*>)?.mapNotNull { item ->
                val map = item as? Map<*, *> ?: return@mapNotNull null
                TargetAnchor(
                    ptsUs = map.optLong("ptsUs") ?: throw IllegalArgumentException("Anchor missing ptsUs"),
                    box = BoxPx(
                        x1 = map.optFloat("x1") ?: throw IllegalArgumentException("Anchor missing x1"),
                        y1 = map.optFloat("y1") ?: throw IllegalArgumentException("Anchor missing y1"),
                        x2 = map.optFloat("x2") ?: throw IllegalArgumentException("Anchor missing x2"),
                        y2 = map.optFloat("y2") ?: throw IllegalArgumentException("Anchor missing y2"),
                    ),
                    classId = map.optInt("classId"),
                )
            } ?: emptyList()
            return JobRequest(
                sourceUri = root.reqString("sourceUri"),
                displayName = root.optString("displayName") ?: "clip.mp4",
                anchors = anchors,
                config = (root["config"] as? Map<*, *>)?.toPipelineConfig() ?: PipelineConfig(),
                publishToGallery = root.optBool("publishToGallery") ?: true,
            )
        }
    }
}

/**
 * Serial FIFO export queue backed by a single unique WorkManager chain.
 *
 * Users can queue many clips; `APPEND_OR_REPLACE` guarantees exactly one
 * [SnapshotPipelineWorker] executes at a time, so hardware MediaCodec/VPU instances are never
 * exhausted by concurrent renders. Cancellation is cooperative through [JobStateStore] so a
 * cancelled clip never breaks the chain for the jobs queued behind it.
 */
class SnapshotWorkQueue private constructor(context: Context) {
    private val appContext: Context = context.applicationContext
    val stateStore: JobStateStore = JobStateStore(File(appContext.filesDir, STATE_DIR_NAME))

    fun observeJobs(): StateFlow<List<QueuedJobRecord>> = stateStore.jobs

    fun enqueue(request: JobRequest): String {
        val jobId = UUID.randomUUID().toString()
        val workRequest = OneTimeWorkRequest.Builder(SnapshotPipelineWorker::class.java)
            .setInputData(
                Data.Builder()
                    .putString(SnapshotPipelineWorker.KEY_JOB_ID, jobId)
                    .putString(SnapshotPipelineWorker.KEY_REQUEST_JSON, request.toJson())
                    .build()
            )
            .addTag(TAG_JOB_PREFIX + jobId)
            .build()
        val nowMs = System.currentTimeMillis()
        stateStore.upsert(
            QueuedJobRecord(
                jobId = jobId,
                workRequestId = workRequest.id.toString(),
                sourceUri = request.sourceUri,
                displayName = request.displayName,
                stage = JobStage.QUEUED,
                progress = 0f,
                createdAtEpochMs = nowMs,
                updatedAtEpochMs = nowMs,
            )
        )
        try {
            WorkManager.getInstance(appContext)
                .beginUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, workRequest)
                .enqueue()
        } catch (t: Throwable) {
            runCatching {
                stateStore.update(jobId) {
                    it.copy(
                        stage = JobStage.FAILED,
                        etaSeconds = null,
                        errorMessage = "Unable to schedule export",
                        updatedAtEpochMs = System.currentTimeMillis(),
                    )
                }
            }
            throw t
        }
        return jobId
    }

    fun cancelJob(jobId: String) {
        stateStore.cancel(jobId)
    }

    companion object {
        const val UNIQUE_WORK_NAME = "snapshot_pipeline_queue"
        private const val STATE_DIR_NAME = "snapshot_jobs"
        private const val TAG_JOB_PREFIX = "snapshot_job:"

        @Volatile
        private var instance: SnapshotWorkQueue? = null

        fun get(context: Context): SnapshotWorkQueue =
            instance ?: synchronized(this) {
                instance ?: SnapshotWorkQueue(context).also { instance = it }
            }
    }
}

private fun PipelineConfig.toJsonMap(): Map<String, Any?> = linkedMapOf(
    "trackingMode" to trackingMode.name,
    "absentPolicy" to absentPolicy.name,
    "fallbackBackground" to fallbackBackground.name,
    "strictSolo" to strictSolo,
    "strictMinAspectRatio" to strictMinAspectRatio,
    "strictDeadbandFraction" to strictDeadbandFraction,
    "bodyMargin" to bodyMargin,
    "reelsSafeZoneShiftY" to reelsSafeZoneShiftY,
    "reidThreshold" to reidThreshold,
    "smoothSigmaUs" to smoothSigmaUs,
    "maxWidthRatePerSec" to maxWidthRatePerSec,
    "acquireHoldUs" to acquireHoldUs,
    "graceHoldUs" to graceHoldUs,
    "minSegmentDurationUs" to minSegmentDurationUs,
    "transitionDurationUs" to transitionDurationUs,
    "detectionConfThreshold" to detectionConfThreshold,
    "intruderConfThreshold" to intruderConfThreshold,
    "outputSpec" to linkedMapOf(
        "width" to outputSpec.width,
        "height" to outputSpec.height,
        "targetBitrateBps" to outputSpec.targetBitrateBps,
        "iFrameIntervalSec" to outputSpec.iFrameIntervalSec,
        "audioBitrateBps" to outputSpec.audioBitrateBps,
        "preferHevc" to outputSpec.preferHevc,
    ),
)

private fun Map<*, *>.toPipelineConfig(): PipelineConfig {
    val defaults = PipelineConfig()
    val specMap = this["outputSpec"] as? Map<*, *>
    val defaultSpec = defaults.outputSpec
    val outputSpec = if (specMap == null) {
        defaultSpec
    } else {
        OutputSpec(
            width = specMap.optInt("width") ?: defaultSpec.width,
            height = specMap.optInt("height") ?: defaultSpec.height,
            targetBitrateBps = specMap.optInt("targetBitrateBps") ?: defaultSpec.targetBitrateBps,
            iFrameIntervalSec = specMap.optInt("iFrameIntervalSec") ?: defaultSpec.iFrameIntervalSec,
            audioBitrateBps = specMap.optInt("audioBitrateBps") ?: defaultSpec.audioBitrateBps,
            preferHevc = specMap.optBool("preferHevc") ?: defaultSpec.preferHevc,
        )
    }
    return PipelineConfig(
        trackingMode = enumOrDefault(optString("trackingMode"), defaults.trackingMode),
        absentPolicy = enumOrDefault(optString("absentPolicy"), defaults.absentPolicy),
        fallbackBackground = enumOrDefault(optString("fallbackBackground"), defaults.fallbackBackground),
        strictSolo = optBool("strictSolo") ?: defaults.strictSolo,
        strictMinAspectRatio = optFloat("strictMinAspectRatio") ?: defaults.strictMinAspectRatio,
        strictDeadbandFraction = optFloat("strictDeadbandFraction") ?: defaults.strictDeadbandFraction,
        bodyMargin = optFloat("bodyMargin") ?: defaults.bodyMargin,
        reelsSafeZoneShiftY = optFloat("reelsSafeZoneShiftY") ?: defaults.reelsSafeZoneShiftY,
        reidThreshold = optFloat("reidThreshold") ?: defaults.reidThreshold,
        smoothSigmaUs = optLong("smoothSigmaUs") ?: defaults.smoothSigmaUs,
        maxWidthRatePerSec = optFloat("maxWidthRatePerSec") ?: defaults.maxWidthRatePerSec,
        acquireHoldUs = optLong("acquireHoldUs") ?: defaults.acquireHoldUs,
        graceHoldUs = optLong("graceHoldUs") ?: defaults.graceHoldUs,
        minSegmentDurationUs = optLong("minSegmentDurationUs") ?: defaults.minSegmentDurationUs,
        transitionDurationUs = optLong("transitionDurationUs") ?: defaults.transitionDurationUs,
        detectionConfThreshold = optFloat("detectionConfThreshold") ?: defaults.detectionConfThreshold,
        intruderConfThreshold = optFloat("intruderConfThreshold") ?: defaults.intruderConfThreshold,
        outputSpec = outputSpec,
    )
}

private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T =
    if (name == null) default else runCatching { enumValueOf<T>(name) }.getOrDefault(default)
