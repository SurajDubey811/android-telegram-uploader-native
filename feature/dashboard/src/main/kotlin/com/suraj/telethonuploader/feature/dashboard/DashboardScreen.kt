package com.suraj.telethonuploader.feature.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.ui.ConfirmationDialog
import com.suraj.telethonuploader.core.ui.KeyValueRow
import com.suraj.telethonuploader.core.ui.SectionCard
import com.suraj.telethonuploader.core.ui.StatMetricTile
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import java.text.DateFormat
import java.util.Date

@Composable
fun DashboardRoute(
    onOpenLibrary: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenTelegramSetup: () -> Unit,
    viewModel: DashboardViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    DashboardScreen(
        state = state,
        onStartUpload = { viewModel.startUpload(includeFailed = false) },
        onPauseAfterCurrent = viewModel::pauseAfterCurrent,
        onStopNow = viewModel::stopNow,
        onRetryFailed = viewModel::retryFailedAndStart,
        onOpenLibrary = onOpenLibrary,
        onOpenRecovery = onOpenRecovery,
        onOpenTelegramSetup = onOpenTelegramSetup,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onStartUpload: () -> Unit,
    onPauseAfterCurrent: () -> Unit,
    onStopNow: () -> Unit,
    onRetryFailed: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenTelegramSetup: () -> Unit,
) {
    var showStartConfirmation by remember { mutableStateOf(false) }

    if (showStartConfirmation) {
        val channelLabel = state.activeFolderChannelTitle ?: state.settings.selectedChannelTitle ?: "Configured Channel"
        val sourcePolicyNote = if (state.settings.deleteSourceAfterUpload) {
            "Original videos will be deleted from phone storage after each confirmed upload."
        } else {
            "Original Android files are read-only and never modified."
        }
        ConfirmationDialog(
            title = "Start Sequential Upload?",
            message = "This will stage and upload ${state.queueSummary.pendingCount} pending video(s) one by one to \"$channelLabel\". $sourcePolicyNote",
            confirmLabel = "Start Upload",
            onConfirm = {
                showStartConfirmation = false
                onStartUpload()
            },
            onDismiss = { showStartConfirmation = false },
        )
    }

    val effectiveChannelId = state.activeFolderChannelId ?: state.settings.selectedChannelId
    val effectiveChannelTitle = state.activeFolderChannelTitle ?: state.settings.selectedChannelTitle
    val isReady = state.authState is TelegramAuthState.Ready && effectiveChannelId != null
    val onboardingStep = when {
        !isReady -> 1
        state.queueSummary.pendingCount > 0 ||
            state.queueSummary.ambiguousCount > 0 ||
            state.queueSummary.failedCount > 0 -> 3
        state.activeFolderName.isNullOrBlank() || state.activeFolderFileCount == 0 -> 2
        else -> 3
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("dashboard_list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.progress.isRunning) {
            item {
                val nextStep = when {
                    !isReady -> NextStep(
                        title = "Connect Telegram",
                        description = "Connect your account and choose the channel where videos should be sent.",
                        actionLabel = "Set Up Telegram",
                        action = onOpenTelegramSetup,
                    )
                    state.queueSummary.pendingCount > 0 -> NextStep(
                        title = "Ready to upload",
                        description = "${state.queueSummary.pendingCount} video(s) are ready for ${effectiveChannelTitle ?: "your selected channel"}.",
                        actionLabel = "Start Upload",
                        action = { showStartConfirmation = true },
                    )
                    state.queueSummary.ambiguousCount > 0 -> NextStep(
                        title = "Check interrupted uploads",
                        description = "${state.queueSummary.ambiguousCount} upload(s) need a channel check before they can be retried safely.",
                        actionLabel = "Review Recovery",
                        action = onOpenRecovery,
                    )
                    state.queueSummary.failedCount > 0 -> NextStep(
                        title = "Some uploads need another try",
                        description = "Retry the ${state.queueSummary.failedCount} failed video(s) when you’re ready.",
                        actionLabel = "Retry Failed",
                        action = onRetryFailed,
                    )
                    !state.activeFolderName.isNullOrBlank() && state.activeFolderFileCount == 0 -> NextStep(
                        title = "Scan your selected folder",
                        description = "Open your library to scan ${state.activeFolderName} and review the videos found there.",
                        actionLabel = "Open Library",
                        action = onOpenLibrary,
                    )
                    else -> NextStep(
                        title = when {
                            state.queueSummary.uploadedCount > 0 -> "All caught up"
                            state.activeFolderName != null -> "Choose videos to begin"
                            else -> "Choose a folder to begin"
                        },
                        description = if (state.queueSummary.uploadedCount > 0) {
                            "Your queue is clear. Scan a folder to add more videos."
                        } else if (state.activeFolderName != null) {
                            "Choose a folder on your phone and review its videos before uploading."
                        } else {
                            "Select a folder on your phone. We’ll find its videos and let you review them before uploading."
                        },
                        actionLabel = "Choose Folder",
                        action = onOpenLibrary,
                    )
                }
                SectionCard(title = "Next Step") {
                    if (state.queueSummary.uploadedCount == 0) {
                        val stepLabel = when (onboardingStep) {
                            1 -> "Connect Telegram"
                            2 -> "Choose a folder"
                            else -> "Review and upload"
                        }
                        Text(
                            "FIRST UPLOAD  ·  STEP $onboardingStep OF 3  ·  $stepLabel",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LinearProgressIndicator(
                            progress = { onboardingStep / 3f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(nextStep.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        nextStep.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = nextStep.action, modifier = Modifier.fillMaxWidth()) {
                        if (nextStep.actionLabel == "Start Upload") {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Text(" Start Upload")
                        } else {
                            Text(nextStep.actionLabel)
                        }
                    }
                }
            }
        }

        item {
            SectionCard(title = "Connection & Readiness") {
                KeyValueRow("Network", state.networkState.description)
                KeyValueRow(
                    "Telegram Account",
                    when (val auth = state.authState) {
                        is TelegramAuthState.Ready -> "${auth.account.displayName} (${if (auth.account.isPremium) "4 GB" else "2 GB"})"
                        TelegramAuthState.Unconfigured -> "Not connected"
                        TelegramAuthState.Initializing -> "Connecting…"
                        TelegramAuthState.WaitPhoneNumber,
                        is TelegramAuthState.WaitCode,
                        is TelegramAuthState.WaitPassword -> "Sign-in in progress"
                        TelegramAuthState.LoggingOut -> "Signing out"
                        TelegramAuthState.Closed -> "Disconnected"
                        is TelegramAuthState.Error -> "Needs attention"
                    }
                )
                KeyValueRow(
                    "Target Channel",
                    effectiveChannelTitle ?: "Not selected",
                )
            }
        }

        if (state.queueSummary.ambiguousCount > 0) {
            item {
                ElevatedCard(
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Column {
                                Text(
                                    "${state.queueSummary.ambiguousCount} Ambiguous Upload(s)",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                Text(
                                    "Requires channel check before retrying.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            }
                        }
                        FilledTonalButton(onClick = onOpenRecovery) {
                            Text("Verify")
                        }
                    }
                }
            }
        }

        item {
            SectionCard(title = "Queue Overview") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = 3,
                ) {
                    StatMetricTile("Total Videos", state.queueSummary.totalDiscovered.toString(), Modifier.weight(1f))
                    StatMetricTile("Uploaded", state.queueSummary.uploadedCount.toString(), Modifier.weight(1f), MaterialTheme.colorScheme.secondary)
                    StatMetricTile("Pending", state.queueSummary.pendingCount.toString(), Modifier.weight(1f))
                    StatMetricTile("Failed", state.queueSummary.failedCount.toString(), Modifier.weight(1f), MaterialTheme.colorScheme.error)
                    StatMetricTile("Ambiguous", state.queueSummary.ambiguousCount.toString(), Modifier.weight(1f), MaterialTheme.colorScheme.tertiary)
                    StatMetricTile("Uploaded Size", Formatting.formatBytes(state.queueSummary.totalBytesUploaded), Modifier.weight(1f))
                }
                LinearProgressIndicator(
                    progress = { state.queueSummary.overallProgressFraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                KeyValueRow(
                    "Overall Volume",
                    "${Formatting.formatBytes(state.queueSummary.totalBytesUploaded)} / ${Formatting.formatBytes(state.queueSummary.totalBytesDiscovered)}",
                )
            }
        }

        item {
            SectionCard(title = "Current Upload") {
                if (state.progress.currentFileName != null) {
                    Text(
                        text = state.progress.currentFileName!!,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Formatting.parentFolderPath(
                        relativePath = state.progress.currentRelativePath.orEmpty(),
                        fileName = state.progress.currentFileName.orEmpty(),
                    )?.let { folderPath ->
                        Text(
                            text = "Folder: $folderPath",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { state.progress.currentFraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "${Formatting.formatBytes(state.progress.currentBytesTransferred)} / ${Formatting.formatBytes(state.progress.currentTotalBytes)}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            "${Formatting.formatSpeed(state.progress.currentSpeedBytesPerSec)} • ETA ${Formatting.formatDurationSeconds(state.progress.etaSeconds)}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    state.progress.totalQueueEtaSeconds?.takeIf { state.progress.totalInRun > 1 }?.let { queueEta ->
                        Text(
                            text = "Queue ETA ${Formatting.formatDurationSeconds(queueEta)} (${Formatting.formatBytes(state.progress.remainingQueueBytes)} left)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.progress.nextStagingFileName?.let { nextName ->
                        val nextPct = (state.progress.nextStagingFraction * 100f).toInt().coerceIn(0, 100)
                        Text(
                            text = "Pre-staging next: $nextName ($nextPct%)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                } else {
                    Text(
                        text = state.progress.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!state.progress.isRunning) {
                        if (state.queueSummary.failedCount > 0 && isReady) {
                            FilledTonalButton(onClick = onRetryFailed) {
                                Icon(Icons.Default.Refresh, contentDescription = null)
                                Text(" Retry ${state.queueSummary.failedCount} Failed")
                            }
                        }
                    } else {
                        FilledTonalButton(onClick = onPauseAfterCurrent) {
                            Icon(Icons.Default.Pause, contentDescription = null)
                            Text(" Pause After Current")
                        }
                        Button(
                            onClick = onStopNow,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Text(" Stop Now")
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "Recent Activity",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        if (state.recentActivity.isEmpty()) {
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.CloudDone, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("No upload activity recorded yet.", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        } else {
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        state.recentActivity.forEachIndexed { index, entry ->
                            RecentActivityRow(entry = entry)
                            if (index < state.recentActivity.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 14.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class NextStep(
    val title: String,
    val description: String,
    val actionLabel: String,
    val action: () -> Unit,
)

@Composable
private fun RecentActivityRow(entry: RecentActivityEntry) {
    val (containerColor, contentColor, icon) = when (entry.tone) {
        ActivityTone.SUCCESS -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Default.CheckCircle,
        )
        ActivityTone.ACTIVE -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            Icons.Default.CloudUpload,
        )
        ActivityTone.STAGING -> Triple(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            Icons.Default.ContentCopy,
        )
        ActivityTone.WARNING -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Default.Schedule,
        )
        ActivityTone.ERROR -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            Icons.Default.ErrorOutline,
        )
        ActivityTone.NEUTRAL -> Triple(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            Icons.Default.Info,
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Text(
                    text = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(entry.timestampMs)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = containerColor,
                ) {
                    Text(
                        text = entry.badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Text(
                    text = entry.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
