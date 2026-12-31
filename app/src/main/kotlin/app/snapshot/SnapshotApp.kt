package app.snapshot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.snapshot.ui.FocusStudioScreen
import app.snapshot.ui.GalleryPickerScreen
import app.snapshot.ui.QueueSheet
import app.snapshot.ui.SnapshotViewModel
import app.snapshot.ui.theme.SnapshotTheme
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.snapshot.engine.EdlCompiler
import app.snapshot.engine.PresenceStateMachine
import app.snapshot.engine.TrackletSolver
import app.snapshot.engine.TrajectoryPlanner
import app.snapshot.media.audio.SpliceFadeAudioProcessor
import app.snapshot.media.gl.SnapshotGlEffect
import app.snapshot.media.pass1.LiteRtFrameMlEngine
import app.snapshot.media.pass1.Pass1ProxyAnalyzer
import app.snapshot.media.pass1.Pass1StridePolicy
import app.snapshot.media.pass3.Pass3RenderPipeline
import app.snapshot.worker.PipelineBundle
import app.snapshot.worker.PipelineRegistry
import app.snapshot.worker.SnapshotPipelineWorker
import kotlinx.coroutines.launch

class SnapshotApplication : Application() {
    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        PipelineRegistry.factory = { ctx ->
            val appCtx = ctx.applicationContext
            val stridePolicy = Pass1StridePolicy.adaptive()
            PipelineBundle(
                proxyAnalyzer = Pass1ProxyAnalyzer(
                    context = appCtx,
                    mlEngineFactory = { LiteRtFrameMlEngine(appCtx) },
                    stridePolicy = stridePolicy,
                ),
                edlPlanner = EdlCompiler(
                    solver = TrackletSolver(),
                    presence = PresenceStateMachine(),
                    planner = TrajectoryPlanner(),
                ),
                renderPipeline = Pass3RenderPipeline(
                    context = appCtx,
                    videoEffectFactory = { edl -> SnapshotGlEffect(edl, useSourcePts = false) },
                    audioProcessorFactory = { segments -> SpliceFadeAudioProcessor(segments) },
                ),
                previewEffectFactory = { edl -> SnapshotGlEffect(edl, useSourcePts = true) },
                livePreviewEffectFactory = { provider -> SnapshotGlEffect(provider, useSourcePts = true) },
                onThermalPacingChanged = { pacing ->
                    stridePolicy.thermalStrideMultiplier = pacing.strideMultiplier
                },
            )
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SnapshotPipelineWorker.CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                SnapshotPipelineWorker.CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}

@Composable
fun SnapshotApp(viewModel: SnapshotViewModel) {
    SnapshotTheme {
        val studio by viewModel.studio.collectAsState()
        val jobs by viewModel.jobs.collectAsState()
        val snackbarHostState = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        var showQueue by remember { mutableStateOf(false) }
        val exportQueuedMessage = stringResource(R.string.export_queued)
        val exportFailedMessage = stringResource(R.string.export_queue_failed)
        val viewQueueLabel = stringResource(R.string.view_queue)

        BackHandler(enabled = showQueue) {
            showQueue = false
        }

        Box(modifier = Modifier.fillMaxSize()) {
            val currentStudio = studio
            if (currentStudio == null) {
                GalleryPickerScreen(
                    viewModel = viewModel,
                    jobs = jobs,
                    onOpenQueue = { showQueue = true },
                )
            } else {
                FocusStudioScreen(
                    state = currentStudio,
                    jobs = jobs,
                    detectionsProvider = viewModel::detectionsAt,
                    onBack = viewModel::closeStudio,
                    onOpenQueue = { showQueue = true },
                    onAddAnchor = viewModel::addAnchor,
                    onRemoveAnchor = viewModel::removeAnchor,
                    onClearAnchors = viewModel::clearAnchors,
                    onUpdateControls = { coalesceKey, transform ->
                        viewModel.updateControls(coalesceKey = coalesceKey, transform = transform)
                    },
                    onUndo = viewModel::undo,
                    onRedo = viewModel::redo,
                    onRetryAnalysis = viewModel::retryAnalysis,
                    onExport = {
                        viewModel.enqueueExport { queued ->
                            scope.launch {
                                if (queued) {
                                    val res = snackbarHostState.showSnackbar(
                                        message = exportQueuedMessage,
                                        actionLabel = viewQueueLabel,
                                        duration = SnackbarDuration.Short,
                                    )
                                    if (res == SnackbarResult.ActionPerformed) {
                                        showQueue = true
                                    }
                                } else {
                                    snackbarHostState.showSnackbar(exportFailedMessage)
                                }
                            }
                        }
                    },
                )
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
            )
        }

        if (showQueue) {
            QueueSheet(
                jobs = jobs,
                onDismiss = { showQueue = false },
                onCancel = viewModel::cancelJob,
            )
        }
    }
}
