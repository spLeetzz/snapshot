package app.snapshot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import app.snapshot.worker.SnapshotPipelineWorker
import kotlinx.coroutines.launch

class SnapshotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        // Integration seam: assign PipelineRegistry.factory here once the concrete
        // Pass 1/2/3 implementations from :core-ml, :core-engine, and :core-media are merged.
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
                    onClearAnchors = viewModel::clearAnchors,
                    onUpdateControls = viewModel::updateControls,
                    onExport = {
                        viewModel.enqueueExport { queued ->
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    if (queued) exportQueuedMessage else exportFailedMessage
                                )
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
