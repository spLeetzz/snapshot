package app.snapshot.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.media3.common.Effect
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import app.snapshot.model.EdlPlan
import app.snapshot.model.EdlPlanner
import app.snapshot.model.JobStage
import app.snapshot.model.ProxyAnalyzer
import app.snapshot.model.RenderPipeline
import app.snapshot.model.TrackCache
import app.snapshot.model.TrackCacheCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Wiring seam between `:core-worker` and the concrete Pass 1/2/3 implementations that live in
 * `:core-ml`, `:core-engine`, and `:core-media`. `:app` assigns [PipelineRegistry.factory] once
 * at startup so this module compiles and tests completely independently.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PipelineBundle(
    val proxyAnalyzer: ProxyAnalyzer,
    val edlPlanner: EdlPlanner,
    val renderPipeline: RenderPipeline,
    /** Builds the live Media3 [Effect] for the studio preview from the current [EdlPlan]. */
    val previewEffectFactory: ((EdlPlan) -> Effect)? = null,
    /** Builds a live-updating Media3 [Effect] that reads the latest [EdlPlan] per frame without rebuilding ExoPlayer's GL pipeline. */
    val livePreviewEffectFactory: ((() -> EdlPlan) -> Effect)? = null,
    /** Receives thermal pacing changes so Pass 1 stride can adapt dynamically on hot devices. */
    val onThermalPacingChanged: ((ThermalPacing) -> Unit)? = null,
)

object PipelineRegistry {
    @Volatile
    var factory: ((Context) -> PipelineBundle)? = null
}

/**
 * Content-addressed TrackCache checkpoint files shared between the studio's live preview
 * analysis and the worker, so Pass 1 runs at most once per source video.
 */
object TrackCacheFiles {
    private const val DIR_NAME = "trackcache"
    private val HEX = "0123456789abcdef".toCharArray()

    fun fileFor(context: Context, sourceUri: String): File {
        val dir = File(context.cacheDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "track_${hashPrefix(sourceUri)}.bin")
    }

    fun readValid(file: File, sourceUri: String): TrackCache? {
        if (!file.isFile || file.length() <= 0L) return null
        val cache = runCatching { TrackCacheCodec.readFromFile(file) }.getOrNull() ?: return null
        if (cache.metadata.sourceUri != sourceUri) return null
        if (cache.frames.isEmpty()) return null
        if (cache.metadata.uprightWidth <= 0 || cache.metadata.uprightHeight <= 0) return null
        return cache
    }

    private fun hashPrefix(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
        }
        return sb.toString()
    }
}

/**
 * Serial FIFO export worker. Runs as a foreground service (MEDIA_PROCESSING on API 35+,
 * DATA_SYNC on API 29-34), reuses a valid Pass 1 TrackCache when present, plans the EDL with
 * Pass 2, renders through Pass 3, and always deletes `part_<jobId>.mp4` on failure/cancellation.
 */
class SnapshotPipelineWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val requestJson = inputData.getString(KEY_REQUEST_JSON)
        val request = requestJson?.let { runCatching { JobRequest.fromJson(it) }.getOrNull() }
        val store = SnapshotWorkQueue.get(applicationContext).stateStore
        val context = applicationContext
        val tempFile = File(context.cacheDir, "part_$jobId.mp4")

        if (request == null) {
            runCatching {
                store.update(jobId) {
                    it.copy(
                        stage = JobStage.FAILED,
                        etaSeconds = null,
                        errorMessage = "Invalid export request",
                        updatedAtEpochMs = System.currentTimeMillis(),
                    )
                }
            }
            deleteTempFile(tempFile)
            return Result.success()
        }

        val nowMs = System.currentTimeMillis()
        if (store.find(jobId) == null) {
            runCatching {
                store.upsert(
                    QueuedJobRecord(
                        jobId = jobId,
                        workRequestId = id.toString(),
                        sourceUri = request.sourceUri,
                        displayName = request.displayName,
                        stage = JobStage.QUEUED,
                        createdAtEpochMs = nowMs,
                        updatedAtEpochMs = nowMs,
                    )
                )
            }
        }
        if (store.isCancelled(jobId)) {
            deleteTempFile(tempFile)
            return Result.success()
        }

        val bundle = PipelineRegistry.factory?.invoke(context)
        if (bundle == null) {
            deleteTempFile(tempFile)
            failJob(store, jobId, "Processing pipeline is not configured")
            return Result.success()
        }

        ensureNotificationChannel(context)
        val cacheFile = TrackCacheFiles.fileFor(context, request.sourceUri)
        val startedAtMs = SystemClock.elapsedRealtime()
        val reporter = JobProgressReporter(context, store, jobId, startedAtMs, bundle.onThermalPacingChanged)
        reporter.setStage(JobStage.ANALYZING_PASS1)
        val notifyMutex = Mutex()
        var foregroundStarted = false

        val updateForeground: suspend (QueuedJobRecord) -> Unit = { record ->
            notifyMutex.withLock {
                if (foregroundStarted) {
                    val percent = (record.progress.coerceIn(0f, 1f) * 100f).toInt()
                    val notification = buildProgressNotification(context, request.displayName, percent, record.etaSeconds)
                    runCatching { setForeground(createForegroundInfo(NOTIFICATION_ID_PROGRESS, notification)) }
                }
            }
        }

        suspend fun publishStage(stage: JobStage, fraction: Float) {
            reporter.setStage(stage)
            reporter.setFraction(fraction)
            if (reporter.isCancelled()) throw JobCancelledException()
            val overall = overallProgress(stage, fraction)
            val updated = runCatching {
                store.update(jobId) { record ->
                    if (record.stage == JobStage.CANCELLED) {
                        record
                    } else {
                        record.copy(
                            stage = stage,
                            progress = overall,
                            etaSeconds = estimateEtaSeconds(
                                (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L),
                                overall,
                            ),
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                    }
                }
            }.getOrNull()
            if (updated == null || updated.stage == JobStage.CANCELLED) throw JobCancelledException()
            updateForeground(updated)
        }

        val workerCtx = currentCoroutineContext()
        val pumpSupervisor = SupervisorJob(workerCtx[Job])
        val pumpScope = CoroutineScope(workerCtx + pumpSupervisor)
        val pumpJob = reporter.startPump(pumpScope, updateForeground)
        try {
            val initialRecord = runCatching {
                store.update(jobId) { record ->
                    if (record.stage == JobStage.CANCELLED) {
                        record
                    } else {
                        record.copy(
                            stage = JobStage.ANALYZING_PASS1,
                            progress = 0f,
                            etaSeconds = null,
                            errorMessage = null,
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                    }
                }
            }.getOrNull()
            if (initialRecord == null || initialRecord.stage == JobStage.CANCELLED) throw JobCancelledException()

            try {
                setForeground(
                    createForegroundInfo(
                        NOTIFICATION_ID_PROGRESS,
                        buildProgressNotification(context, request.displayName, 0, null),
                    )
                )
                foregroundStarted = true
            } catch (_: IllegalStateException) {
                foregroundStarted = false
            } catch (_: SecurityException) {
                foregroundStarted = false
            }

            // Pass 1 — skip when a valid immutable TrackCache checkpoint already exists.
            var track = withContext(Dispatchers.IO) { TrackCacheFiles.readValid(cacheFile, request.sourceUri) }
            if (track == null) {
                publishStage(JobStage.ANALYZING_PASS1, 0f)
                withContext(Dispatchers.IO) { if (cacheFile.exists()) cacheFile.delete() }
                bundle.proxyAnalyzer.analyze(
                    sourceUri = request.sourceUri,
                    cacheFile = cacheFile,
                    config = request.config,
                    onProgress = { processedPtsUs, durationUs ->
                        if (reporter.isCancelled()) throw JobCancelledException()
                        if (durationUs > 0L) {
                            reporter.setFraction((processedPtsUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f))
                        }
                    },
                )
                if (reporter.isCancelled()) throw JobCancelledException()
                publishStage(JobStage.ANALYZING_PASS1, 1f)
                track = withContext(Dispatchers.IO) { TrackCacheFiles.readValid(cacheFile, request.sourceUri) }
                    ?: throw IllegalStateException("Pass 1 did not produce a valid track cache")
            } else {
                publishStage(JobStage.ANALYZING_PASS1, 1f)
            }

            // Pass 2 — pure-math EDL compile, fast enough to stay on the worker thread.
            if (reporter.isCancelled()) throw JobCancelledException()
            publishStage(JobStage.PLANNING_PASS2, 0f)
            val edl = withContext(Dispatchers.Default) {
                bundle.edlPlanner.plan(track, request.anchors, request.config)
            }
            if (reporter.isCancelled()) throw JobCancelledException()
            publishStage(JobStage.PLANNING_PASS2, 1f)

            // Pass 3 — zero-copy hardware render to atomic temp output.
            if (tempFile.exists()) withContext(Dispatchers.IO) { tempFile.delete() }
            publishStage(JobStage.RENDERING_PASS3, 0f)
            val result = bundle.renderPipeline.render(
                sourceUri = request.sourceUri,
                edl = edl,
                tempOutputFile = tempFile,
                publishToGallery = request.publishToGallery,
                displayName = request.displayName,
                onProgress = { fraction ->
                    if (reporter.isCancelled()) throw JobCancelledException()
                    reporter.setFraction(fraction)
                },
            )
            if (reporter.isCancelled()) throw JobCancelledException()
            publishStage(JobStage.PUBLISHING, 0f)
            val outputUri = result.publishedUri ?: Uri.fromFile(result.outputFile).toString()
            publishStage(JobStage.PUBLISHING, 1f)
            if (request.publishToGallery) {
                withContext(Dispatchers.IO) { if (tempFile.exists()) tempFile.delete() }
            }

            pumpJob.cancel(); pumpSupervisor.cancel()
            withContext(NonCancellable) { pumpJob.join() }
            val finalRecord = runCatching {
                store.update(jobId) { record ->
                    if (record.stage == JobStage.CANCELLED) {
                        record
                    } else {
                        record.copy(
                            stage = JobStage.COMPLETED,
                            progress = 1f,
                            etaSeconds = 0,
                            outputUri = outputUri,
                            errorMessage = null,
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                    }
                }
            }.getOrNull()
            if (finalRecord == null || finalRecord.stage == JobStage.CANCELLED) {
                cleanupCancelled(store, jobId, tempFile)
                return Result.success()
            }
            notifyCompletion(context, finalRecord)
            return Result.success()
        } catch (_: JobCancelledException) {
            withContext(NonCancellable) {
                pumpJob.cancel(); pumpSupervisor.cancel()
                pumpJob.join()
                cleanupCancelled(store, jobId, tempFile)
            }
            return Result.success()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                pumpJob.cancel(); pumpSupervisor.cancel()
                pumpJob.join()
                cleanupCancelled(store, jobId, tempFile)
            }
            throw e
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                pumpJob.cancel(); pumpSupervisor.cancel()
                pumpJob.join()
                deleteTempFile(tempFile)
                failJob(store, jobId, e.message ?: "Export failed")
            }
            return Result.success()
        }
    }

    private fun createForegroundInfo(notificationId: Int, notification: Notification): ForegroundInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_REQUEST_JSON = "request_json"
        const val CHANNEL_ID = "snapshot_pipeline"

        private const val NOTIFICATION_ID_PROGRESS = 4201
        internal const val NOTIFICATION_ID_COMPLETION_BASE = 4300
    }
}

private class JobCancelledException : Exception("Export cancelled")

private const val BASE_NOTIFY_INTERVAL_MS = 400L
private const val THERMAL_POLL_INTERVAL_MS = 1_000L

private fun overallProgress(stage: JobStage, fraction: Float): Float {
    val f = fraction.coerceIn(0f, 1f)
    return when (stage) {
        JobStage.QUEUED -> 0f
        JobStage.ANALYZING_PASS1 -> f * 0.55f
        JobStage.PLANNING_PASS2 -> 0.55f + f * 0.05f
        JobStage.RENDERING_PASS3 -> 0.60f + f * 0.38f
        JobStage.PUBLISHING -> 0.98f + f * 0.02f
        JobStage.COMPLETED -> 1f
        JobStage.FAILED, JobStage.CANCELLED -> 0f
    }
}

private fun estimateEtaSeconds(elapsedMs: Long, overall: Float): Int? {
    if (overall <= 0.02f || elapsedMs < 400L) return null
    if (overall >= 0.995f) return 0
    val remainingMs = (elapsedMs.toDouble() / overall.toDouble()) * (1.0 - overall.toDouble())
    return (remainingMs / 1000.0).toInt().coerceIn(0, 86_400)
}

/**
 * Lock-free progress handoff from synchronous analyzer/render callbacks to a single throttled
 * coroutine that persists state and refreshes the foreground notification. Callbacks only write
 * primitive volatile fields, keeping the GL/audio hot path allocation-free.
 */
private class JobProgressReporter(
    private val context: Context,
    private val store: JobStateStore,
    private val jobId: String,
    private val startedAtMs: Long,
    private val onThermalPacingChanged: ((ThermalPacing) -> Unit)? = null,
) {
    @Volatile
    private var stage: JobStage = JobStage.QUEUED

    @Volatile
    private var stageFraction: Float = 0f

    @Volatile
    private var cancelledFlag: Boolean = false

    fun setStage(stage: JobStage) {
        this.stage = stage
        this.stageFraction = 0f
    }

    fun setFraction(fraction: Float) {
        this.stageFraction = fraction.coerceIn(0f, 1f)
    }

    fun isCancelled(): Boolean {
        if (cancelledFlag) return true
        if (store.find(jobId)?.stage == JobStage.CANCELLED) {
            cancelledFlag = true
            return true
        }
        return false
    }

    fun startPump(scope: CoroutineScope, updateForeground: suspend (QueuedJobRecord) -> Unit): Job = scope.launch {
        var lastThermalPollMs = SystemClock.elapsedRealtime()
        var pacing = ThermalPacer.currentPacing(context)
        var reportedPacing: ThermalPacing? = null
        fun reportPacing(current: ThermalPacing) {
            if (current != reportedPacing) {
                reportedPacing = current
                runCatching { onThermalPacingChanged?.invoke(current) }
            }
        }
        reportPacing(pacing)
        var lastStage = JobStage.QUEUED
        var lastPercent = -1
        var lastEta: Int? = null
        while (isActive) {
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastThermalPollMs >= THERMAL_POLL_INTERVAL_MS) {
                pacing = ThermalPacer.currentPacing(context)
                lastThermalPollMs = nowMs
                reportPacing(pacing)
            }
            val currentStage = stage
            val overall = overallProgress(currentStage, stageFraction)
            val percent = (overall * 100f).toInt().coerceIn(0, 100)
            val etaSeconds = estimateEtaSeconds((nowMs - startedAtMs).coerceAtLeast(0L), overall)
            if (currentStage != lastStage || percent != lastPercent || etaSeconds != lastEta) {
                val updated = runCatching {
                    store.update(jobId) { record ->
                        if (record.stage == JobStage.CANCELLED) {
                            cancelledFlag = true
                            record
                        } else {
                            record.copy(
                                stage = currentStage,
                                progress = overall,
                                etaSeconds = etaSeconds,
                                updatedAtEpochMs = System.currentTimeMillis(),
                            )
                        }
                    }
                }.getOrNull()
                if (updated != null && updated.stage != JobStage.CANCELLED) {
                    updateForeground(updated)
                }
                lastStage = currentStage
                lastPercent = percent
                lastEta = etaSeconds
            }
            val intervalMs = (BASE_NOTIFY_INTERVAL_MS * pacing.strideMultiplier).toLong() + pacing.interBatchSleepMs
            delay(intervalMs)
        }
    }
}

private fun deleteTempFile(tempFile: File) {
    runCatching { if (tempFile.exists()) tempFile.delete() }
}

private fun cleanupCancelled(store: JobStateStore, jobId: String, tempFile: File) {
    deleteTempFile(tempFile)
    runCatching {
        store.update(jobId) { record ->
            if (record.stage == JobStage.CANCELLED || record.stage == JobStage.COMPLETED) {
                record
            } else {
                record.copy(
                    stage = JobStage.CANCELLED,
                    etaSeconds = null,
                    updatedAtEpochMs = System.currentTimeMillis(),
                )
            }
        }
    }
}

private fun failJob(store: JobStateStore, jobId: String, message: String) {
    runCatching {
        store.update(jobId) { record ->
            if (record.stage == JobStage.CANCELLED || record.stage == JobStage.COMPLETED) {
                record
            } else {
                record.copy(
                    stage = JobStage.FAILED,
                    etaSeconds = null,
                    errorMessage = message,
                    updatedAtEpochMs = System.currentTimeMillis(),
                )
            }
        }
    }
}

private fun ensureNotificationChannel(context: Context) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
    if (manager.getNotificationChannel(SnapshotPipelineWorker.CHANNEL_ID) == null) {
        val channel = NotificationChannel(
            SnapshotPipelineWorker.CHANNEL_ID,
            "Snapshot exports",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Progress while Snapshot renders your clip"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}

private fun buildProgressNotification(
    context: Context,
    displayName: String,
    percent: Int,
    etaSeconds: Int?,
): Notification {
    val safePercent = percent.coerceIn(0, 100)
    val etaSuffix = if (etaSeconds != null && etaSeconds > 0) " · ${etaSeconds}s left" else ""
    val text = "Focusing $displayName · $safePercent%$etaSuffix"
    val builder = NotificationCompat.Builder(context, SnapshotPipelineWorker.CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Snapshot")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setProgress(100, safePercent, false)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
    val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
    if (launchIntent != null) {
        builder.setContentIntent(
            PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        )
    }
    return builder.build()
}

private fun notifyCompletion(context: Context, record: QueuedJobRecord) {
    val uriString = record.outputUri ?: return
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val uri = Uri.parse(uriString)
    val requestBase = record.jobId.hashCode() and 0x7FFF

    val openIntent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "video/mp4")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    val openPending = PendingIntent.getActivity(context, requestBase, openIntent, flags)

    val shareIntent = Intent(Intent.ACTION_SEND)
        .setType("video/mp4")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val chooser = Intent.createChooser(shareIntent, "Share export")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val sharePending = PendingIntent.getActivity(context, requestBase + 1, chooser, flags)

    val notification = NotificationCompat.Builder(context, SnapshotPipelineWorker.CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Export ready")
        .setContentText("${record.displayName} is ready to share")
        .setContentIntent(openPending)
        .setAutoCancel(true)
        .addAction(android.R.drawable.ic_menu_share, "Share", sharePending)
        .addAction(android.R.drawable.ic_menu_view, "Open", openPending)
        .build()
    val notificationId = SnapshotPipelineWorker.NOTIFICATION_ID_COMPLETION_BASE + requestBase
    runCatching { manager.notify(notificationId, notification) }
}
