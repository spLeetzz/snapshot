package app.snapshot.model

import java.io.File

enum class JobStage {
    QUEUED,
    ANALYZING_PASS1,
    PLANNING_PASS2,
    RENDERING_PASS3,
    PUBLISHING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class JobProgress(
    val jobId: String,
    val stage: JobStage,
    /** 0f..1f progress within current stage. */
    val fraction: Float,
    val etaSeconds: Int? = null,
    val outputUri: String? = null,
    val errorMessage: String? = null,
)

data class RenderResult(
    val outputFile: File,
    val publishedUri: String?,
    val outputDurationUs: PtsUs,
    val encodeWallTimeMs: Long,
    val usedAudioDirectCopy: Boolean,
)

/**
 * Contract for Pass 1 Proxy Analyzer (implemented in :core-media + :core-ml).
 * Must release all ML delegates and MediaCodec instances before returning.
 */
interface ProxyAnalyzer {
    suspend fun analyze(
        sourceUri: String,
        cacheFile: File,
        config: PipelineConfig,
        onProgress: (processedPtsUs: PtsUs, durationUs: PtsUs) -> Unit = { _, _ -> },
    ): VideoMetadata
}

/**
 * Contract for Pass 2 Pure-Math EDL Compiler (implemented in :core-engine).
 */
interface EdlPlanner {
    fun plan(
        cache: TrackCache,
        anchors: List<TargetAnchor>,
        config: PipelineConfig,
    ): EdlPlan
}

/**
 * Contract for Pass 3 Zero-Copy Render Pipeline (implemented in :core-media).
 */
interface RenderPipeline {
    suspend fun render(
        sourceUri: String,
        edl: EdlPlan,
        tempOutputFile: File,
        publishToGallery: Boolean,
        displayName: String,
        onProgress: (fraction: Float) -> Unit = {},
    ): RenderResult
}
