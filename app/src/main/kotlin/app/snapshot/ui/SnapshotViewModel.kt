package app.snapshot.ui

import android.Manifest
import android.app.Application
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.snapshot.model.AbsentPolicy
import app.snapshot.model.Detection
import app.snapshot.model.EdlPlan
import app.snapshot.model.OutputSpec
import app.snapshot.model.PipelineConfig
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TrackCache
import app.snapshot.model.TrackCacheCodec
import app.snapshot.model.TrackingMode
import app.snapshot.worker.JobRequest
import app.snapshot.worker.PipelineRegistry
import app.snapshot.worker.QueuedJobRecord
import app.snapshot.worker.SnapshotWorkQueue
import app.snapshot.worker.TrackCacheFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class GalleryVideo(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val dateModifiedMs: Long,
    val sizeBytes: Long,
)

sealed interface GalleryUiState {
    data object PermissionRequired : GalleryUiState
    data object Loading : GalleryUiState
    data class Ready(val videos: List<GalleryVideo>) : GalleryUiState
    data class Error(val message: String) : GalleryUiState
}

data class StudioControls(
    val absentPolicy: AbsentPolicy = AbsentPolicy.TRIM_AV,
    val strictSolo: Boolean = true,
    val reelsSafeZone: Boolean = false,
    val inverseRedact: Boolean = false,
    val bodyMargin: Float = 0.20f,
    val reidThreshold: Float = 0.62f,
    val graceHoldUs: Long = 150_000L,
    val strictMinAspectRatio: Float = 0.4375f,
    val preferHevc: Boolean = false,
) {
    fun toPipelineConfig(): PipelineConfig = PipelineConfig(
        trackingMode = if (inverseRedact) TrackingMode.INVERSE_REDACT else TrackingMode.LOCK_FOLLOW,
        absentPolicy = absentPolicy,
        strictSolo = strictSolo,
        strictMinAspectRatio = strictMinAspectRatio,
        bodyMargin = bodyMargin,
        reelsSafeZoneShiftY = if (reelsSafeZone) REELS_SAFE_ZONE_SHIFT_Y else 0f,
        reidThreshold = reidThreshold,
        graceHoldUs = graceHoldUs,
        outputSpec = OutputSpec(preferHevc = preferHevc),
    )

    companion object {
        const val REELS_SAFE_ZONE_SHIFT_Y = 0.08f
    }
}

sealed interface StudioAnalysis {
    data object Idle : StudioAnalysis
    data class Analyzing(val progress: Float?) : StudioAnalysis
    data class Ready(val edl: EdlPlan, val frameCount: Int) : StudioAnalysis
    data class Unavailable(val reason: String) : StudioAnalysis
    data class Failed(val message: String) : StudioAnalysis
}

data class StudioEditSnapshot(
    val anchors: List<TargetAnchor>,
    val controls: StudioControls,
)

/**
 * Bounded Undo/Redo stack for Focus Studio edits.
 * Continuous slider adjustments sharing the same [coalesceKey] within [coalesceWindowMs]
 * collapse into a single undo entry so dragging a slider undoes cleanly in one tap.
 */
internal class StudioEditHistory(
    private val maxEntries: Int = MAX_ENTRIES,
    private val coalesceWindowMs: Long = COALESCE_WINDOW_MS,
) {
    private val undoStack = ArrayDeque<StudioEditSnapshot>()
    private val redoStack = ArrayDeque<StudioEditSnapshot>()
    private var lastCoalesceKey: String? = null
    private var lastEditTimeMs: Long = 0L

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun recordBeforeChange(
        before: StudioEditSnapshot,
        coalesceKey: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val shouldCoalesce = coalesceKey != null &&
            coalesceKey == lastCoalesceKey &&
            undoStack.isNotEmpty() &&
            nowMs - lastEditTimeMs <= coalesceWindowMs
        if (!shouldCoalesce) {
            if (undoStack.size >= maxEntries) {
                undoStack.removeFirst()
            }
            undoStack.addLast(before)
        }
        redoStack.clear()
        lastCoalesceKey = coalesceKey
        lastEditTimeMs = nowMs
    }

    fun undo(current: StudioEditSnapshot): StudioEditSnapshot? {
        if (undoStack.isEmpty()) return null
        val previous = undoStack.removeLast()
        if (redoStack.size >= maxEntries) {
            redoStack.removeFirst()
        }
        redoStack.addLast(current)
        lastCoalesceKey = null
        return previous
    }

    fun redo(current: StudioEditSnapshot): StudioEditSnapshot? {
        if (redoStack.isEmpty()) return null
        val next = redoStack.removeLast()
        if (undoStack.size >= maxEntries) {
            undoStack.removeFirst()
        }
        undoStack.addLast(current)
        lastCoalesceKey = null
        return next
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        lastCoalesceKey = null
        lastEditTimeMs = 0L
    }

    companion object {
        const val MAX_ENTRIES = 50
        const val COALESCE_WINDOW_MS = 800L
    }
}

data class StudioUiState(
    val video: GalleryVideo,
    val anchors: List<TargetAnchor> = emptyList(),
    val controls: StudioControls = StudioControls(),
    val analysis: StudioAnalysis = StudioAnalysis.Idle,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
)

class SnapshotViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext: Application = application
    private val queue: SnapshotWorkQueue = SnapshotWorkQueue.get(appContext)

    val jobs: StateFlow<List<QueuedJobRecord>> = queue.observeJobs()

    private val _galleryState = MutableStateFlow<GalleryUiState>(GalleryUiState.Loading)
    val galleryState: StateFlow<GalleryUiState> = _galleryState.asStateFlow()

    private val _studio = MutableStateFlow<StudioUiState?>(null)
    val studio: StateFlow<StudioUiState?> = _studio.asStateFlow()

    @Volatile
    private var cachedTrack: TrackCache? = null
    private val editHistory = StudioEditHistory()
    private var analysisJob: Job? = null
    private var planJob: Job? = null
    private var planGeneration: Long = 0L

    fun mediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
        )
        else -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
        )
    }

    private fun hasMediaPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ) == PackageManager.PERMISSION_GRANTED
    }

    fun refreshGallery(silent: Boolean = false) {
        if (!hasMediaPermission()) {
            _galleryState.value = GalleryUiState.PermissionRequired
            return
        }
        if (!silent || _galleryState.value !is GalleryUiState.Ready) {
            _galleryState.value = GalleryUiState.Loading
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { queryVideos() } }
            _galleryState.value = result.fold(
                onSuccess = { videos -> GalleryUiState.Ready(videos) },
                onFailure = { error ->
                    if (error is SecurityException) {
                        GalleryUiState.PermissionRequired
                    } else {
                        GalleryUiState.Error(error.message ?: "Unable to load videos")
                    }
                },
            )
        }
    }

    fun onMediaPermissionResult(granted: Boolean) {
        if (granted) {
            refreshGallery()
        } else {
            _galleryState.value = GalleryUiState.PermissionRequired
        }
    }

    fun onSharedVideo(uri: Uri) {
        viewModelScope.launch {
            val video = withContext(Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                readSharedVideo(uri)
            }
            openVideo(video)
        }
    }

    fun openVideo(video: GalleryVideo) {
        analysisJob?.cancel()
        planJob?.cancel()
        cachedTrack = null
        editHistory.clear()
        planGeneration++
        _studio.value = StudioUiState(video = video)
        startAnalysis(video)
    }

    fun closeStudio() {
        analysisJob?.cancel()
        planJob?.cancel()
        planGeneration++
        cachedTrack = null
        editHistory.clear()
        _studio.value = null
    }

    fun retryAnalysis() {
        val current = _studio.value ?: return
        cachedTrack = null
        startAnalysis(current.video)
    }

    fun addAnchor(anchor: TargetAnchor) {
        val current = _studio.value ?: return
        val remaining = current.anchors.filter { abs(it.ptsUs - anchor.ptsUs) > ANCHOR_MERGE_WINDOW_US }
        val anchors = (remaining + anchor).sortedBy { it.ptsUs }
        if (anchors == current.anchors) return
        editHistory.recordBeforeChange(StudioEditSnapshot(current.anchors, current.controls))
        _studio.value = current.copy(
            anchors = anchors,
            canUndo = editHistory.canUndo,
            canRedo = editHistory.canRedo,
        )
        if (cachedTrack != null) replanNow(current.video.uri)
    }

    fun removeAnchor(index: Int) {
        val current = _studio.value ?: return
        if (index !in current.anchors.indices) return
        editHistory.recordBeforeChange(StudioEditSnapshot(current.anchors, current.controls))
        val anchors = current.anchors.filterIndexed { idx, _ -> idx != index }
        _studio.value = current.copy(
            anchors = anchors,
            canUndo = editHistory.canUndo,
            canRedo = editHistory.canRedo,
        )
        if (cachedTrack != null) replanNow(current.video.uri)
    }

    fun clearAnchors() {
        val current = _studio.value ?: return
        if (current.anchors.isEmpty()) return
        editHistory.recordBeforeChange(StudioEditSnapshot(current.anchors, current.controls))
        _studio.value = current.copy(
            anchors = emptyList(),
            canUndo = editHistory.canUndo,
            canRedo = editHistory.canRedo,
        )
        if (cachedTrack != null) replanNow(current.video.uri)
    }

    fun updateControls(
        coalesceKey: String? = null,
        transform: (StudioControls) -> StudioControls,
    ) {
        val current = _studio.value ?: return
        val nextControls = transform(current.controls)
        if (nextControls == current.controls) return
        editHistory.recordBeforeChange(
            before = StudioEditSnapshot(current.anchors, current.controls),
            coalesceKey = coalesceKey,
        )
        val updated = current.copy(
            controls = nextControls,
            canUndo = editHistory.canUndo,
            canRedo = editHistory.canRedo,
        )
        _studio.value = updated
        if (cachedTrack != null) {
            replanNow(updated.video.uri, debounceMs = if (coalesceKey != null) SLIDER_REPLAN_DEBOUNCE_MS else 0L)
        }
    }

    fun undo() {
        val current = _studio.value ?: return
        val previous = editHistory.undo(StudioEditSnapshot(current.anchors, current.controls)) ?: return
        _studio.value = current.copy(
            anchors = previous.anchors,
            controls = previous.controls,
            canUndo = editHistory.canUndo,
            canRedo = editHistory.canRedo,
        )
        if (cachedTrack != null) replanNow(current.video.uri)
    }

    fun redo() {
        val current = _studio.value ?: return
        val next = editHistory.redo(StudioEditSnapshot(current.anchors, current.controls)) ?: return
        _studio.value = current.copy(
            anchors = next.anchors,
            controls = next.controls,
            canUndo = editHistory.canUndo,
            canRedo = editHistory.canRedo,
        )
        if (cachedTrack != null) replanNow(current.video.uri)
    }

    fun detectionsAt(sourcePtsUs: Long): List<Detection> {
        val frames = cachedTrack?.frames ?: return emptyList()
        if (frames.isEmpty()) return emptyList()
        var lo = 0
        var hi = frames.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midPts = frames[mid].ptsUs
            when {
                midPts < sourcePtsUs -> lo = mid + 1
                midPts > sourcePtsUs -> hi = mid - 1
                else -> return frames[mid].detections
            }
        }
        val lower = frames.getOrNull(hi)
        val upper = frames.getOrNull(lo)
        val nearest = when {
            lower == null -> upper
            upper == null -> lower
            sourcePtsUs - lower.ptsUs <= upper.ptsUs - sourcePtsUs -> lower
            else -> upper
        } ?: return emptyList()
        return if (abs(nearest.ptsUs - sourcePtsUs) <= DETECTION_TOLERANCE_US) nearest.detections else emptyList()
    }

    fun enqueueExport(onDone: (Boolean) -> Unit) {
        val current = _studio.value
        if (current == null || current.anchors.isEmpty() || current.analysis !is StudioAnalysis.Ready) {
            onDone(false)
            return
        }
        val request = JobRequest(
            sourceUri = current.video.uri.toString(),
            displayName = current.video.displayName,
            anchors = current.anchors,
            config = current.controls.toPipelineConfig(),
            publishToGallery = true,
        )
        viewModelScope.launch {
            val queued = withContext(Dispatchers.IO) { runCatching { queue.enqueue(request) }.isSuccess }
            onDone(queued)
        }
    }

    fun cancelJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { queue.cancelJob(jobId) }
        }
    }

    private fun startAnalysis(video: GalleryVideo) {
        val factory = PipelineRegistry.factory
        if (factory == null) {
            updateAnalysis(video.uri) { StudioAnalysis.Unavailable("Processing pipeline is not connected") }
            return
        }
        analysisJob?.cancel()
        analysisJob = viewModelScope.launch {
            val bundle = runCatching { factory.invoke(appContext) }.getOrElse { error ->
                updateAnalysis(video.uri) { StudioAnalysis.Failed(error.message ?: "Unable to start analysis") }
                return@launch
            }
            val sourceUri = video.uri.toString()
            val cacheFile = TrackCacheFiles.fileFor(appContext, sourceUri)
            try {
                var track = withContext(Dispatchers.IO) { TrackCacheFiles.readValid(cacheFile, sourceUri) }
                if (track == null) {
                    updateAnalysis(video.uri) { StudioAnalysis.Analyzing(0f) }
                    withContext(Dispatchers.IO) { if (cacheFile.exists()) cacheFile.delete() }
                    val config = _studio.value?.controls?.toPipelineConfig() ?: PipelineConfig()
                    var lastReported = -1f
                    bundle.proxyAnalyzer.analyze(
                        sourceUri = sourceUri,
                        cacheFile = cacheFile,
                        config = config,
                        onProgress = { processedPtsUs, durationUs ->
                            val progress = if (durationUs > 0L) {
                                (processedPtsUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
                            } else {
                                null
                            }
                            val reported = progress ?: 0f
                            if (progress == null || reported - lastReported >= 0.01f || reported >= 1f) {
                                lastReported = reported
                                updateAnalysis(video.uri) { StudioAnalysis.Analyzing(progress) }
                            }
                        },
                    )
                    track = withContext(Dispatchers.IO) { TrackCacheCodec.readFromFile(cacheFile) }
                }
                if (_studio.value?.video?.uri != video.uri) return@launch
                cachedTrack = track
                updateAnalysis(video.uri) { StudioAnalysis.Analyzing(1f) }
                replanNow(video.uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateAnalysis(video.uri) { StudioAnalysis.Failed(e.message ?: "Analysis failed") }
            }
        }
    }

    private fun replanNow(uri: Uri, debounceMs: Long = 0L) {
        val track = cachedTrack ?: return
        val current = _studio.value ?: return
        if (current.video.uri != uri) return
        val factory = PipelineRegistry.factory ?: return
        val generation = ++planGeneration
        val anchors = current.anchors
        val config = current.controls.toPipelineConfig()
        planJob?.cancel()
        planJob = viewModelScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
                if (generation != planGeneration) return@launch
            }
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val bundle = factory.invoke(appContext)
                    bundle.edlPlanner.plan(track, anchors, config)
                }
            }
            if (generation != planGeneration) return@launch
            result.fold(
                onSuccess = { edl ->
                    _studio.update { state ->
                        if (state == null || state.video.uri != uri) {
                            state
                        } else {
                            state.copy(analysis = StudioAnalysis.Ready(edl, track.frames.size))
                        }
                    }
                },
                onFailure = { error ->
                    _studio.update { state ->
                        if (state == null || state.video.uri != uri) {
                            state
                        } else {
                            state.copy(analysis = StudioAnalysis.Failed(error.message ?: "Unable to plan edit"))
                        }
                    }
                },
            )
        }
    }

    private fun updateAnalysis(uri: Uri, transform: (StudioUiState) -> StudioAnalysis) {
        _studio.update { state ->
            if (state == null || state.video.uri != uri) state else state.copy(analysis = transform(state))
        }
    }

    private fun queryVideos(): List<GalleryVideo> {
        val resolver = appContext.contentResolver
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.SIZE,
        )
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
        val videos = ArrayList<GalleryVideo>()
        resolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durationIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val dateIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIndex)
                val uri = ContentUris.withAppendedId(collection, id)
                val name = cursor.getString(nameIndex) ?: "clip.mp4"
                val durationMs = if (cursor.isNull(durationIndex)) 0L else cursor.getLong(durationIndex)
                val dateModifiedMs = if (cursor.isNull(dateIndex)) 0L else cursor.getLong(dateIndex) * 1000L
                val sizeBytes = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex)
                videos.add(
                    GalleryVideo(
                        uri = uri,
                        displayName = name,
                        durationMs = durationMs,
                        dateModifiedMs = dateModifiedMs,
                        sizeBytes = sizeBytes,
                    )
                )
            }
        }
        return videos
    }

    private fun readSharedVideo(uri: Uri): GalleryVideo {
        val resolver = appContext.contentResolver
        var displayName = uri.lastPathSegment ?: "shared_clip.mp4"
        var sizeBytes = 0L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        displayName = cursor.getString(nameIndex) ?: displayName
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        sizeBytes = cursor.getLong(sizeIndex)
                    }
                }
            }
        }
        var durationMs = 0L
        runCatching {
            resolver.query(uri, arrayOf(MediaStore.Video.Media.DURATION), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val durationIndex = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                    if (durationIndex >= 0 && !cursor.isNull(durationIndex)) {
                        durationMs = cursor.getLong(durationIndex)
                    }
                }
            }
        }
        if (durationMs <= 0L) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(appContext, uri)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                } finally {
                    retriever.release()
                }
            }
        }
        return GalleryVideo(
            uri = uri,
            displayName = displayName,
            durationMs = durationMs,
            dateModifiedMs = System.currentTimeMillis(),
            sizeBytes = sizeBytes,
        )
    }

    companion object {
        private const val ANCHOR_MERGE_WINDOW_US = 400_000L
        private const val DETECTION_TOLERANCE_US = 250_000L
        private const val SLIDER_REPLAN_DEBOUNCE_MS = 60L
    }
}
