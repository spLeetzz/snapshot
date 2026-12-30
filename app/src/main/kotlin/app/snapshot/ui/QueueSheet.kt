package app.snapshot.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.snapshot.R
import app.snapshot.model.JobStage
import app.snapshot.ui.theme.LocalSnapshotPalette
import app.snapshot.worker.QueuedJobRecord
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueStatusPill(
    jobs: List<QueuedJobRecord>,
    onClick: () -> Unit,
) {
    val activeCount = jobs.count { it.isActive }
    val completedCount = jobs.count { it.stage == JobStage.COMPLETED }
    val label = when {
        activeCount > 0 -> stringResource(R.string.queue_active, activeCount)
        completedCount > 0 -> stringResource(R.string.queue_done, completedCount)
        else -> stringResource(R.string.queue)
    }
    val containerColor = if (activeCount > 0) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = if (activeCount > 0) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (activeCount > 0) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    color = contentColor,
                    strokeWidth = 1.5.dp,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Movie,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(text = label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(
    jobs: List<QueuedJobRecord>,
    onDismiss: () -> Unit,
    onCancel: (String) -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val ordered = remember(jobs) {
        jobs.sortedWith(
            compareBy<QueuedJobRecord> { stageRank(it.stage) }
                .thenBy { it.createdAtEpochMs }
        )
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.queue_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                val running = jobs.count { it.isActive }
                if (running > 0) {
                    Text(
                        text = stringResource(R.string.queue_running_count, running),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            if (ordered.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VideoLibrary,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(44.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.queue_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = ordered, key = { it.jobId }) { job ->
                        QueueJobCard(
                            job = job,
                            onCancel = { onCancel(job.jobId) },
                            onShare = { shareExport(context, job.outputUri) },
                            onOpen = { openExport(context, job.outputUri) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueJobCard(
    job: QueuedJobRecord,
    onCancel: () -> Unit,
    onShare: () -> Unit,
    onOpen: () -> Unit,
) {
    val palette = LocalSnapshotPalette.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val icon = when (job.stage) {
                    JobStage.COMPLETED -> Icons.Rounded.CheckCircle
                    JobStage.FAILED -> Icons.Rounded.ErrorOutline
                    JobStage.CANCELLED -> Icons.Rounded.Cancel
                    else -> Icons.Rounded.Movie
                }
                val iconTint = when (job.stage) {
                    JobStage.COMPLETED -> palette.lockGreen
                    JobStage.FAILED -> palette.cutRed
                    JobStage.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.primary
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = job.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stageDescription(job),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (job.isActive) {
                    IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.cancel_export),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (job.isActive) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { job.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                )
            }
            if (job.stage == JobStage.COMPLETED && job.outputUri != null) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = onShare,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.share))
                    }
                    OutlinedButton(
                        onClick = onOpen,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.open))
                    }
                }
            }
            if (job.stage == JobStage.FAILED && !job.errorMessage.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = job.errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.cutRed,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun stageDescription(job: QueuedJobRecord): String {
    val base = stringResource(stageLabelRes(job.stage))
    if (!job.isActive) return base
    val percent = (job.progress.coerceIn(0f, 1f) * 100f).roundToInt()
    val eta = job.etaSeconds
    return if (eta != null && eta > 0) {
        "$base · $percent% · ${eta}s left"
    } else {
        "$base · $percent%"
    }
}

@StringRes
private fun stageLabelRes(stage: JobStage): Int = when (stage) {
    JobStage.QUEUED -> R.string.stage_queued
    JobStage.ANALYZING_PASS1 -> R.string.stage_analyzing
    JobStage.PLANNING_PASS2 -> R.string.stage_planning
    JobStage.RENDERING_PASS3 -> R.string.stage_rendering
    JobStage.PUBLISHING -> R.string.stage_publishing
    JobStage.COMPLETED -> R.string.stage_completed
    JobStage.FAILED -> R.string.stage_failed
    JobStage.CANCELLED -> R.string.stage_cancelled
}

private fun stageRank(stage: JobStage): Int = when (stage) {
    JobStage.ANALYZING_PASS1, JobStage.PLANNING_PASS2, JobStage.RENDERING_PASS3, JobStage.PUBLISHING -> 0
    JobStage.QUEUED -> 1
    JobStage.COMPLETED -> 2
    JobStage.FAILED -> 3
    JobStage.CANCELLED -> 4
}

private fun shareExport(context: Context, outputUri: String?) {
    if (outputUri.isNullOrBlank()) return
    val uri = Uri.parse(outputUri)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(intent, context.getString(R.string.share_export)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(chooser) }.onFailure {
        Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
    }
}

private fun openExport(context: Context, outputUri: String?) {
    if (outputUri.isNullOrBlank()) return
    val uri = Uri.parse(outputUri)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "video/mp4")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, R.string.open_failed, Toast.LENGTH_SHORT).show()
    }
}
