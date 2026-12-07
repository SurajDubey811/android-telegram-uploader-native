package com.suraj.telethonuploader.feature.queue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.ui.EmptyStateCard
import com.suraj.telethonuploader.core.ui.StatusBadge
import com.suraj.telethonuploader.core.ui.UploadErrorDetails
import com.suraj.telethonuploader.domain.model.QueueSortOrder
import com.suraj.telethonuploader.domain.model.UploadStatus

@Composable
fun QueueRoute(
    viewModel: QueueViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    QueueScreen(
        state = state,
        onFilterSelected = viewModel::setFilter,
        onSortSelected = viewModel::setSortOrder,
        onPrioritize = viewModel::prioritizeItem,
        onSkip = viewModel::skipItem,
        onRestore = viewModel::restoreItem,
        onRetrySingle = viewModel::retrySingleFailed,
        onRetryAllFailed = viewModel::retryAllFailedAndStart,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QueueScreen(
    state: QueueUiState,
    onFilterSelected: (QueueFilter) -> Unit,
    onSortSelected: (QueueSortOrder) -> Unit = {},
    onPrioritize: (Long) -> Unit = {},
    onSkip: (Long) -> Unit = {},
    onRestore: (Long) -> Unit = {},
    onRetrySingle: (Long) -> Unit,
    onRetryAllFailed: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = state.filter == QueueFilter.ALL_ACTIVE,
                    onClick = { onFilterSelected(QueueFilter.ALL_ACTIVE) },
                    label = { Text("All Queued") },
                )
                FilterChip(
                    selected = state.filter == QueueFilter.PENDING,
                    onClick = { onFilterSelected(QueueFilter.PENDING) },
                    label = { Text("Pending") },
                )
                FilterChip(
                    selected = state.filter == QueueFilter.FAILED,
                    onClick = { onFilterSelected(QueueFilter.FAILED) },
                    label = { Text("Failed (${state.failedCount})") },
                )
                FilterChip(
                    selected = state.filter == QueueFilter.SKIPPED,
                    onClick = { onFilterSelected(QueueFilter.SKIPPED) },
                    label = { Text("Skipped (${state.skippedCount})") },
                )
            }
        }

        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                QueueSortOrder.entries.forEach { order ->
                    FilterChip(
                        selected = state.sortOrder == order,
                        onClick = { onSortSelected(order) },
                        label = { Text(order.label, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }

        if (state.failedCount > 0 && !state.isRunning) {
            item {
                Button(
                    onClick = onRetryAllFailed,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null)
                    Text(" Retry ${state.failedCount} Failed Upload(s)")
                }
            }
        }

        if (state.items.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.PlaylistAddCheck,
                    title = "Upload Queue Empty",
                    subtitle = "No active, pending, or failed videos matched this filter. Ambiguous uploads stay isolated in Recovery.",
                )
            }
        } else {
            items(state.items, key = { it.id }) { item ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = item.fileName,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            )
                            StatusBadge(item.status)
                        }
                        Text(item.relativePath, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val priorityNote = if (item.priorityOrder > 0L && !item.isSkipped) " • Prioritized" else ""
                        Text(
                            "${Formatting.formatBytes(item.sizeBytes)} • Retries: ${item.retryCount}$priorityNote",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        item.lastErrorMessage?.let { err ->
                            UploadErrorDetails(item.status, item.lastErrorCode, err)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (item.isSkipped) {
                                FilledTonalButton(onClick = { onRestore(item.id) }) {
                                    Text("Restore to Queue")
                                }
                            } else {
                                if (item.status == UploadStatus.PENDING && !state.isRunning) {
                                    FilledTonalButton(onClick = { onPrioritize(item.id) }) {
                                        Text("Upload Next")
                                    }
                                    OutlinedButton(onClick = { onSkip(item.id) }) {
                                        Text("Skip")
                                    }
                                }
                                if (item.status == UploadStatus.FAILED) {
                                    FilledTonalButton(onClick = { onRetrySingle(item.id) }) {
                                        Text("Re-queue Item")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
