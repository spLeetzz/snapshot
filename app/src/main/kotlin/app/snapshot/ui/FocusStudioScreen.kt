package app.snapshot.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.snapshot.R
import app.snapshot.media.io.VideoMetadataProber
import app.snapshot.model.AbsentPolicy
import app.snapshot.model.BoxPx
import app.snapshot.model.Detection
import app.snapshot.model.EdlPlan
import app.snapshot.model.FrameRenderMode
import app.snapshot.model.TargetAnchor
import app.snapshot.ui.theme.LocalSnapshotPalette
import app.snapshot.worker.PipelineRegistry
import app.snapshot.worker.QueuedJobRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TimelineSpan(
    val startUs: Long,
    val endUs: Long,
    val absent: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FocusStudioScreen(
    state: StudioUiState,
    jobs: List<QueuedJobRecord>,
    detectionsProvider: (Long) -> List<Detection>,
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    onAddAnchor: (TargetAnchor) -> Unit,
    onRemoveAnchor: (Int) -> Unit,
    onClearAnchors: () -> Unit,
    onUpdateControls: (coalesceKey: String?, (StudioControls) -> StudioControls) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onRetryAnalysis: () -> Unit,
    onExport: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalSnapshotPalette.current
    val video = state.video
    val previewBundle = remember {
        runCatching { PipelineRegistry.factory?.invoke(context) }.getOrNull()
    }

    val exoPlayer = remember(video.uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(video.uri))
            prepare()
            playWhenReady = false
        }
    }
    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer.release() }
    }

    var isPlaying by remember(video.uri) { mutableStateOf(false) }
    var currentPtsUs by remember(video.uri) { mutableLongStateOf(0L) }
    var durationUs by remember(video.uri) { mutableLongStateOf((video.durationMs * 1000L).coerceAtLeast(0L)) }
    var videoWidth by remember(video.uri) { mutableIntStateOf(1080) }
    var videoHeight by remember(video.uri) { mutableIntStateOf(1920) }
    var stageSize by remember { mutableStateOf(IntSize.Zero) }
    var dragStart by remember(video.uri) { mutableStateOf<Offset?>(null) }
    var dragEnd by remember(video.uri) { mutableStateOf<Offset?>(null) }
    var showAdvanced by remember { mutableStateOf(false) }
    var previewEnabled by remember(video.uri) { mutableStateOf(false) }
    var playerError by remember(video.uri) { mutableStateOf<String?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    BackHandler(enabled = true) {
        if (showAdvanced) {
            showAdvanced = false
        } else {
            onBack()
        }
    }

    DisposableEffect(context, exoPlayer) {
        val owner = context as? LifecycleOwner
        if (owner == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    exoPlayer.pause()
                }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }

    LaunchedEffect(video.uri) {
        val meta = withContext(Dispatchers.IO) {
            runCatching { VideoMetadataProber.probe(context, video.uri.toString()) }.getOrNull()
        }
        if (meta != null) {
            if (meta.uprightWidth > 0 && meta.uprightHeight > 0) {
                videoWidth = meta.uprightWidth
                videoHeight = meta.uprightHeight
            }
            if (meta.durationUs > 0L) {
                durationUs = meta.durationUs
            }
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val duration = exoPlayer.duration
                    if (duration != C.TIME_UNSET && duration > 0L) {
                        durationUs = duration * 1000L
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val msg = error.errorCodeName.ifBlank { error.message ?: "Playback error" }
                if (previewEnabled) {
                    previewEnabled = false
                    runCatching {
                        applyVideoEffects(exoPlayer, emptyList())
                        exoPlayer.prepare()
                    }
                } else {
                    playerError = msg
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    LaunchedEffect(exoPlayer) {
        while (isActive) {
            val position = exoPlayer.currentPosition
            if (position >= 0L) {
                currentPtsUs = position * 1000L
            }
            delay(60L)
        }
    }

    val readyEdl = (state.analysis as? StudioAnalysis.Ready)?.edl
    val effectiveVideoWidth = readyEdl?.sourceWidth?.takeIf { it > 0 } ?: videoWidth
    val effectiveVideoHeight = readyEdl?.sourceHeight?.takeIf { it > 0 } ?: videoHeight
    val sourceDurationUs = readyEdl?.sourceDurationUs?.takeIf { it > 0L }
        ?: durationUs.takeIf { it > 0L }
        ?: 1L
    val spans = remember(readyEdl, sourceDurationUs) { buildTimelineSpans(readyEdl, sourceDurationUs) }
    val canPreview = readyEdl != null && state.anchors.isNotEmpty()
    val previewActive = previewEnabled && canPreview
    val liveKeyframe = remember(readyEdl, currentPtsUs, previewActive) {
        if (readyEdl != null && !previewActive) readyEdl.evaluateAtSourcePtsUs(currentPtsUs) else null
    }
    LaunchedEffect(canPreview) {
        if (!canPreview) previewEnabled = false
    }
    val liveEdlRef = remember(exoPlayer) { AtomicReference<EdlPlan?>(null) }
    SideEffect {
        if (readyEdl != null) {
            liveEdlRef.set(readyEdl)
        }
    }
    var hasAppliedPreviewEffect by remember(exoPlayer) { mutableStateOf(false) }
    LaunchedEffect(previewActive) {
        val initialEdl = readyEdl
        val effect = if (previewActive && initialEdl != null) {
            liveEdlRef.set(initialEdl)
            runCatching {
                previewBundle?.livePreviewEffectFactory?.invoke { liveEdlRef.get() ?: initialEdl }
                    ?: previewBundle?.previewEffectFactory?.invoke(initialEdl)
            }.getOrNull()
        } else {
            null
        }
        if (effect == null && !hasAppliedPreviewEffect) return@LaunchedEffect
        hasAppliedPreviewEffect = effect != null
        val position = exoPlayer.currentPosition.coerceAtLeast(0L)
        val wasPlaying = exoPlayer.playWhenReady
        applyVideoEffects(exoPlayer, if (effect != null) listOf(effect) else emptyList())
        if (exoPlayer.playbackState != Player.STATE_IDLE) {
            exoPlayer.seekTo(position)
            exoPlayer.playWhenReady = wasPlaying
        }
    }
    LaunchedEffect(readyEdl, previewActive) {
        // When paused in Preview mode and the user tweaks controls/anchors, nudge seek to refresh the displayed frame.
        if (previewActive && hasAppliedPreviewEffect && readyEdl != null && !isPlaying &&
            exoPlayer.playbackState != Player.STATE_IDLE
        ) {
            exoPlayer.seekTo(exoPlayer.currentPosition.coerceAtLeast(0L))
        }
    }
    val detections = detectionsProvider(currentPtsUs)
    val aspect = if (previewActive && readyEdl != null) {
        readyEdl.outputSpec.aspectRatio
    } else if (effectiveVideoWidth > 0 && effectiveVideoHeight > 0) {
        effectiveVideoWidth.toFloat() / effectiveVideoHeight.toFloat()
    } else {
        9f / 16f
    }
    val seekTo: (Long) -> Unit = { ptsUs ->
        val clamped = ptsUs.coerceIn(0L, sourceDurationUs)
        exoPlayer.seekTo(clamped / 1000L)
        currentPtsUs = clamped
    }

    val latestPtsUs = rememberUpdatedState(currentPtsUs)
    val latestVideoWidth = rememberUpdatedState(effectiveVideoWidth)
    val latestVideoHeight = rememberUpdatedState(effectiveVideoHeight)
    val latestDetections = rememberUpdatedState(detections)
    val latestStageSize = rememberUpdatedState(stageSize)
    val latestOnAddAnchor = rememberUpdatedState(onAddAnchor)
    val latestPreviewActive = rememberUpdatedState(previewActive)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = video.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onUndo, enabled = state.canUndo) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Undo,
                            contentDescription = stringResource(R.string.undo),
                            tint = if (state.canUndo) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                            },
                        )
                    }
                    IconButton(onClick = onRedo, enabled = state.canRedo) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Redo,
                            contentDescription = stringResource(R.string.redo),
                            tint = if (state.canRedo) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                            },
                        )
                    }
                    QueueStatusPill(jobs = jobs, onClick = onOpenQueue)
                    Spacer(Modifier.size(8.dp))
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                    navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(360.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .aspectRatio(aspect)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.Black)
                        .onSizeChanged { stageSize = it }
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                if (latestPreviewActive.value) return@detectTapGestures
                                val size = latestStageSize.value
                                val w = latestVideoWidth.value.toFloat()
                                val h = latestVideoHeight.value.toFloat()
                                if (size.width > 0 && size.height > 0 && w > 0f && h > 0f) {
                                    val srcX = (offset.x / size.width) * w
                                    val srcY = (offset.y / size.height) * h
                                    val ptsUs = latestPtsUs.value
                                    val hit = latestDetections.value
                                        .filter { detection ->
                                            srcX >= detection.box.x1 && srcX <= detection.box.x2 &&
                                                srcY >= detection.box.y1 && srcY <= detection.box.y2
                                        }
                                        .minByOrNull { it.box.area }
                                    if (hit != null) {
                                        latestOnAddAnchor.value(
                                            TargetAnchor(
                                                ptsUs = ptsUs,
                                                box = hit.box,
                                                classId = hit.classId,
                                            )
                                        )
                                    } else {
                                        val boxWidth = w * 0.36f
                                        val boxHeight = h * 0.52f
                                        val box = BoxPx(
                                            x1 = srcX - boxWidth / 2f,
                                            y1 = srcY - boxHeight / 2f,
                                            x2 = srcX + boxWidth / 2f,
                                            y2 = srcY + boxHeight / 2f,
                                        ).clampTo(w.toInt(), h.toInt())
                                        if (box.width > 8f && box.height > 8f) {
                                            latestOnAddAnchor.value(
                                                TargetAnchor(ptsUs = ptsUs, box = box, classId = null)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { start ->
                                    if (!latestPreviewActive.value) {
                                        dragStart = start
                                        dragEnd = start
                                    }
                                },
                                onDrag = { change, _ ->
                                    if (!latestPreviewActive.value && dragStart != null) {
                                        change.consume()
                                        dragEnd = change.position
                                    }
                                },
                                onDragEnd = {
                                    val start = dragStart
                                    val end = dragEnd
                                    dragStart = null
                                    dragEnd = null
                                    if (start != null && end != null) {
                                        val size = latestStageSize.value
                                        val w = latestVideoWidth.value.toFloat()
                                        val h = latestVideoHeight.value.toFloat()
                                        if (size.width > 0 && size.height > 0 && w > 0f && h > 0f) {
                                            val x1 = min(start.x, end.x) / size.width * w
                                            val y1 = min(start.y, end.y) / size.height * h
                                            val x2 = max(start.x, end.x) / size.width * w
                                            val y2 = max(start.y, end.y) / size.height * h
                                            val box = BoxPx(x1, y1, x2, y2).clampTo(w.toInt(), h.toInt())
                                            if (box.width > 16f && box.height > 16f) {
                                                latestOnAddAnchor.value(
                                                    TargetAnchor(
                                                        ptsUs = latestPtsUs.value,
                                                        box = box,
                                                        classId = null,
                                                    )
                                                )
                                            }
                                        }
                                    }
                                },
                                onDragCancel = {
                                    dragStart = null
                                    dragEnd = null
                                },
                            )
                        },
                ) {
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                setUseController(false)
                                setPlayerViewResizeMode(this, fill = true)
                                player = exoPlayer
                            }
                        },
                        update = { view ->
                            view.player = exoPlayer
                            setPlayerViewResizeMode(view, fill = true)
                        },
                        modifier = Modifier.matchParentSize(),
                    )
                    Canvas(modifier = Modifier.matchParentSize()) {
                        if (previewActive) return@Canvas
                        val w = latestVideoWidth.value.toFloat()
                        val h = latestVideoHeight.value.toFloat()
                        if (w <= 0f || h <= 0f) return@Canvas
                        val sx = size.width / w
                        val sy = size.height / h
                        val currentDetections = latestDetections.value
                        for (detection in currentDetections) {
                            val left = detection.box.x1 * sx
                            val top = detection.box.y1 * sy
                            val right = detection.box.x2 * sx
                            val bottom = detection.box.y2 * sy
                            if (right > left && bottom > top) {
                                drawRoundRect(
                                    color = palette.detectionStroke,
                                    topLeft = Offset(left, top),
                                    size = Size(right - left, bottom - top),
                                    cornerRadius = CornerRadius(10.dp.toPx()),
                                    style = Stroke(width = 2.dp.toPx()),
                                )
                            }
                        }
                        val anchorColor = if (state.controls.inverseRedact) palette.cutRed else palette.lockGreen
                        val currentPts = latestPtsUs.value
                        for (anchor in state.anchors) {
                            val nearCurrentFrame = readyEdl == null || abs(anchor.ptsUs - currentPts) <= 500_000L
                            if (!nearCurrentFrame) continue
                            val left = anchor.box.x1 * sx
                            val top = anchor.box.y1 * sy
                            val right = anchor.box.x2 * sx
                            val bottom = anchor.box.y2 * sy
                            if (right > left && bottom > top) {
                                drawRoundRect(
                                    color = anchorColor.copy(alpha = 0.14f),
                                    topLeft = Offset(left, top),
                                    size = Size(right - left, bottom - top),
                                    cornerRadius = CornerRadius(10.dp.toPx()),
                                )
                                drawRoundRect(
                                    color = anchorColor,
                                    topLeft = Offset(left, top),
                                    size = Size(right - left, bottom - top),
                                    cornerRadius = CornerRadius(10.dp.toPx()),
                                    style = Stroke(width = 2.5.dp.toPx()),
                                )
                            }
                        }
                        val keyframe = liveKeyframe
                        if (keyframe != null) {
                            val crop = keyframe.crop
                            val cropLeft = crop.x1 * sx
                            val cropTop = crop.y1 * sy
                            val cropRight = crop.x2 * sx
                            val cropBottom = crop.y2 * sy
                            if (cropRight > cropLeft && cropBottom > cropTop) {
                                drawRoundRect(
                                    color = palette.detectionStroke,
                                    topLeft = Offset(cropLeft, cropTop),
                                    size = Size(cropRight - cropLeft, cropBottom - cropTop),
                                    cornerRadius = CornerRadius(8.dp.toPx()),
                                    style = Stroke(
                                        width = 2.dp.toPx(),
                                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                                    ),
                                )
                            }
                            val targetBox = keyframe.targetBox
                            if (targetBox != null) {
                                val tLeft = targetBox.x1 * sx
                                val tTop = targetBox.y1 * sy
                                val tRight = targetBox.x2 * sx
                                val tBottom = targetBox.y2 * sy
                                if (tRight > tLeft && tBottom > tTop) {
                                    drawRoundRect(
                                        color = anchorColor,
                                        topLeft = Offset(tLeft, tTop),
                                        size = Size(tRight - tLeft, tBottom - tTop),
                                        cornerRadius = CornerRadius(8.dp.toPx()),
                                        style = Stroke(width = 2.dp.toPx()),
                                    )
                                }
                            }
                        }
                        val start = dragStart
                        val end = dragEnd
                        if (start != null && end != null) {
                            val left = min(start.x, end.x)
                            val top = min(start.y, end.y)
                            val width = abs(end.x - start.x)
                            val height = abs(end.y - start.y)
                            drawRect(
                                color = palette.detectionStroke.copy(alpha = 0.18f),
                                topLeft = Offset(left, top),
                                size = Size(width, height),
                            )
                            drawRect(
                                color = palette.detectionStroke,
                                topLeft = Offset(left, top),
                                size = Size(width, height),
                                style = Stroke(
                                    width = 2.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f),
                                ),
                            )
                        }
                    }
                    val playbackErr = playerError
                    if (playbackErr != null) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .background(Color.Black.copy(alpha = 0.78f))
                                .padding(16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = stringResource(R.string.player_error, playbackErr),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(10.dp))
                                Button(
                                    onClick = {
                                        playerError = null
                                        exoPlayer.prepare()
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(stringResource(R.string.retry))
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        if (isPlaying) {
                            exoPlayer.pause()
                        } else {
                            if (exoPlayer.playbackState == Player.STATE_ENDED) exoPlayer.seekTo(0L)
                            exoPlayer.play()
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(if (isPlaying) R.string.pause else R.string.play),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = formatPtsUs(currentPtsUs),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TimelineScrubber(
                    currentPtsUs = currentPtsUs,
                    durationUs = sourceDurationUs,
                    spans = spans,
                    onSeek = seekTo,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp),
                )
                Text(
                    text = formatPtsUs(sourceDurationUs),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SourcePreviewToggle(
                enabled = canPreview,
                previewActive = previewActive,
                onSelect = { previewEnabled = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            if (readyEdl != null && readyEdl.anomalies.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(
                        items = readyEdl.anomalies,
                        key = { idx, it -> "${idx}:${it.kind}:${it.ptsUs}" },
                    ) { _, anomaly ->
                        AssistChip(
                            onClick = { seekTo(anomaly.ptsUs) },
                            label = { Text(anomaly.label) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = stringResource(R.string.anomaly_chip_desc, anomaly.label),
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = palette.anomalyContainer,
                                labelColor = palette.onAnomalyContainer,
                                leadingIconContentColor = palette.anomaly,
                            ),
                        )
                    }
                }
            }

            when (val analysis = state.analysis) {
                is StudioAnalysis.Analyzing -> {
                    val progressText = analysis.progress?.let { " ${(it * 100f).roundToInt()}%" } ?: ""
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = MaterialTheme.colorScheme.primary,
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(R.string.analyzing_clip) + progressText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                is StudioAnalysis.Unavailable -> {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) {
                        Text(
                            text = stringResource(R.string.analysis_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
                is StudioAnalysis.Failed -> {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.analysis_failed, analysis.message),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onRetryAnalysis) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                }
                else -> Unit
            }

            if (readyEdl != null) {
                if (state.anchors.isEmpty()) {
                    Text(
                        text = stringResource(R.string.tap_target_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = if (state.controls.inverseRedact) palette.cutRed else palette.lockGreen,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(
                                if (state.controls.inverseRedact) R.string.target_redact else R.string.target_locked,
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                if (state.anchors.size == 1) R.string.anchor_count else R.string.anchor_count_many,
                                state.anchors.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onClearAnchors) {
                            Text(stringResource(R.string.clear))
                        }
                    }
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(
                            items = state.anchors,
                            key = { idx, a -> "${idx}:${a.ptsUs}" },
                        ) { idx, anchor ->
                            AssistChip(
                                onClick = { seekTo(anchor.ptsUs) },
                                label = { Text(formatPtsUs(anchor.ptsUs)) },
                                trailingIcon = {
                                    IconButton(
                                        onClick = { onRemoveAnchor(idx) },
                                        modifier = Modifier.size(18.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.remove_anchor),
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.policy_header),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            PolicySegmentedControl(
                selected = state.controls.absentPolicy,
                onSelect = { policy ->
                    onUpdateControls(null) { it.copy(absentPolicy = policy) }
                },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Spacer(Modifier.height(6.dp))
            ToggleRow(
                title = stringResource(R.string.strict_solo),
                subtitle = stringResource(R.string.strict_solo_desc),
                checked = state.controls.strictSolo,
                onCheckedChange = { checked ->
                    onUpdateControls(null) { it.copy(strictSolo = checked) }
                },
            )
            ToggleRow(
                title = stringResource(R.string.reels_safe_zone),
                subtitle = stringResource(R.string.reels_safe_zone_desc),
                checked = state.controls.reelsSafeZone,
                onCheckedChange = { checked ->
                    onUpdateControls(null) { it.copy(reelsSafeZone = checked) }
                },
            )
            ToggleRow(
                title = stringResource(R.string.inverse_redact),
                subtitle = stringResource(R.string.inverse_redact_desc),
                checked = state.controls.inverseRedact,
                onCheckedChange = { checked ->
                    onUpdateControls(null) { it.copy(inverseRedact = checked) }
                },
            )
            TextButton(
                onClick = { showAdvanced = true },
                modifier = Modifier.padding(horizontal = 8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.advanced))
            }

            val canExport = state.anchors.isNotEmpty() && state.analysis is StudioAnalysis.Ready
            Button(
                onClick = onExport,
                enabled = canExport,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.export_clip),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showAdvanced) {
        ModalBottomSheet(
            onDismissRequest = { showAdvanced = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            AdvancedControls(
                controls = state.controls,
                onChange = onUpdateControls,
            )
        }
    }
}

@Composable
private fun TimelineScrubber(
    currentPtsUs: Long,
    durationUs: Long,
    spans: List<TimelineSpan>,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalSnapshotPalette.current
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val latestDurationUs = rememberUpdatedState(durationUs)
    val latestOnSeek = rememberUpdatedState(onSeek)
    Box(
        modifier = modifier
            .height(32.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val trackWidth = size.width.toFloat()
                    val dur = latestDurationUs.value
                    if (dur > 0L && trackWidth > 0f) {
                        val fraction = (offset.x / trackWidth).coerceIn(0f, 1f)
                        latestOnSeek.value((fraction * dur.toFloat()).toLong())
                    }
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    val trackWidth = size.width.toFloat()
                    val dur = latestDurationUs.value
                    if (dur > 0L && trackWidth > 0f) {
                        val fraction = (change.position.x / trackWidth).coerceIn(0f, 1f)
                        latestOnSeek.value((fraction * dur.toFloat()).toLong())
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val centerY = size.height / 2f
            val barHeight = 6.dp.toPx()
            val top = centerY - barHeight / 2f
            val corner = CornerRadius(barHeight / 2f)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(0f, top),
                size = Size(size.width, barHeight),
                cornerRadius = corner,
            )
            if (durationUs > 0L) {
                val visible = if (spans.isEmpty()) {
                    listOf(TimelineSpan(0L, durationUs, absent = false))
                } else {
                    spans
                }
                for (span in visible) {
                    val startFraction = (span.startUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
                    val endFraction = (span.endUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
                    val left = startFraction * size.width
                    val right = endFraction * size.width
                    if (right - left > 1f) {
                        drawRoundRect(
                            color = if (span.absent) palette.absentSpan else palette.keptSpan,
                            topLeft = Offset(left, top),
                            size = Size(right - left, barHeight),
                            cornerRadius = corner,
                        )
                    }
                }
                val playFraction = (currentPtsUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
                val playX = playFraction * size.width
                drawLine(
                    color = Color.White,
                    start = Offset(playX, centerY - 8.dp.toPx()),
                    end = Offset(playX, centerY + 8.dp.toPx()),
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(
                    color = Color.White,
                    radius = 5.dp.toPx(),
                    center = Offset(playX, centerY),
                )
                drawCircle(
                    color = primaryColor,
                    radius = 3.dp.toPx(),
                    center = Offset(playX, centerY),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcePreviewToggle(
    enabled: Boolean,
    previewActive: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(
        false to stringResource(R.string.mode_source),
        true to stringResource(R.string.mode_preview),
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for ((preview, label) in options) {
            val selected = preview == previewActive
            Surface(
                onClick = { onSelect(preview) },
                enabled = enabled,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(8.dp),
                color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                contentColor = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    selected -> MaterialTheme.colorScheme.onPrimary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            ) {
                Box(
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PolicySegmentedControl(
    selected: AbsentPolicy,
    onSelect: (AbsentPolicy) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(
        AbsentPolicy.TRIM_AV to stringResource(R.string.policy_trim),
        AbsentPolicy.SNAP_WIDE_KEEP_AUDIO to stringResource(R.string.policy_keep_music),
        AbsentPolicy.HOLD_FALLBACK_KEEP_AUDIO to stringResource(R.string.policy_hold_blur),
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for ((policy, label) in options) {
            val isSelected = policy == selected
            Surface(
                onClick = { onSelect(policy) },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                contentColor = if (isSelected) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ) {
                Box(
                    modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun AdvancedControls(
    controls: StudioControls,
    onChange: (coalesceKey: String?, (StudioControls) -> StudioControls) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
    ) {
        Text(
            text = stringResource(R.string.advanced_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(16.dp))
        SliderRow(
            title = stringResource(R.string.body_margin),
            valueLabel = "${(controls.bodyMargin * 100f).roundToInt()}%",
            value = controls.bodyMargin,
            range = 0.05f..0.50f,
            onValueChange = { value -> onChange("bodyMargin") { it.copy(bodyMargin = value) } },
        )
        SliderRow(
            title = stringResource(R.string.reid_threshold),
            valueLabel = String.format(Locale.US, "%.2f", controls.reidThreshold),
            value = controls.reidThreshold,
            range = 0.30f..0.95f,
            onValueChange = { value -> onChange("reidThreshold") { it.copy(reidThreshold = value) } },
        )
        SliderRow(
            title = stringResource(R.string.grace_hold),
            valueLabel = "${controls.graceHoldUs / 1000L} ms",
            value = (controls.graceHoldUs / 1000L).toFloat(),
            range = 0f..500f,
            onValueChange = { value -> onChange("graceHoldUs") { it.copy(graceHoldUs = (value * 1000f).toLong()) } },
        )
        SliderRow(
            title = stringResource(R.string.strict_min_aspect),
            valueLabel = String.format(Locale.US, "%.2f", controls.strictMinAspectRatio),
            value = controls.strictMinAspectRatio,
            range = 0.30f..1.0f,
            onValueChange = { value -> onChange("strictMinAspectRatio") { it.copy(strictMinAspectRatio = value) } },
        )
        Spacer(Modifier.height(4.dp))
        ToggleRow(
            title = stringResource(R.string.prefer_hevc),
            subtitle = stringResource(R.string.prefer_hevc_desc),
            checked = controls.preferHevc,
            onCheckedChange = { checked -> onChange(null) { it.copy(preferHevc = checked) } },
        )
    }
}

@Composable
private fun SliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

internal fun buildTimelineSpans(edl: EdlPlan?, sourceDurationUs: Long): List<TimelineSpan> {
    if (edl == null || sourceDurationUs <= 0L) return emptyList()
    val spans = ArrayList<TimelineSpan>()
    if (edl.absentPolicy == AbsentPolicy.TRIM_AV) {
        val segments = edl.segments.sortedBy { it.inPtsUs }
        var cursor = 0L
        for (segment in segments) {
            val inUs = segment.inPtsUs.coerceIn(0L, sourceDurationUs)
            val outUs = segment.outPtsUs.coerceIn(0L, sourceDurationUs)
            if (inUs > cursor) addSpan(spans, cursor, inUs, absent = true)
            if (outUs > inUs) addSpan(spans, inUs, outUs, absent = false)
            cursor = max(cursor, outUs)
        }
        if (cursor < sourceDurationUs) addSpan(spans, cursor, sourceDurationUs, absent = true)
    } else {
        val keyframes = edl.keyframes
        if (keyframes.isEmpty()) return emptyList()
        var cursor = 0L
        for (index in keyframes.indices) {
            val keyframe = keyframes[index]
            val start = keyframe.sourcePtsUs.coerceIn(0L, sourceDurationUs)
            val end = if (index + 1 < keyframes.size) {
                keyframes[index + 1].sourcePtsUs.coerceIn(0L, sourceDurationUs)
            } else {
                sourceDurationUs
            }
            val absent = keyframe.mode == FrameRenderMode.FULL_FRAME ||
                keyframe.mode == FrameRenderMode.FALLBACK_HOLD
            if (start > cursor) addSpan(spans, cursor, start, absent = true)
            if (end > start) addSpan(spans, start, end, absent = absent)
            cursor = max(cursor, end)
        }
        if (cursor < sourceDurationUs) addSpan(spans, cursor, sourceDurationUs, absent = true)
    }
    return spans
}

private fun addSpan(spans: MutableList<TimelineSpan>, startUs: Long, endUs: Long, absent: Boolean) {
    if (endUs <= startUs) return
    val last = spans.lastOrNull()
    if (last != null && last.absent == absent && last.endUs == startUs) {
        spans[spans.lastIndex] = last.copy(endUs = endUs)
    } else {
        spans.add(TimelineSpan(startUs, endUs, absent))
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun applyVideoEffects(player: ExoPlayer, effects: List<Effect>) {
    player.setVideoEffects(effects)
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun setPlayerViewResizeMode(view: PlayerView, fill: Boolean) {
    view.resizeMode = if (fill) {
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    } else {
        AspectRatioFrameLayout.RESIZE_MODE_FIT
    }
}

private fun formatPtsUs(ptsUs: Long): String {
    val totalSeconds = ptsUs.coerceAtLeast(0L) / 1_000_000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}
