package com.suraj.telethonuploader.feature.history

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
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.ui.EmptyStateCard
import com.suraj.telethonuploader.core.ui.StatusBadge
import com.suraj.telethonuploader.core.ui.UploadErrorDetails
import com.suraj.telethonuploader.domain.model.UploadStatus
import java.text.DateFormat
import java.util.Date

@Composable
fun HistoryRoute(
    onOpenRecovery: () -> Unit,
    viewModel: HistoryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HistoryScreen(
        state = state,
        onQueryChanged = viewModel::onQueryChanged,
        onStatusSelected = viewModel::onStatusSelected,
        onOpenRecovery = onOpenRecovery,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryScreen(
    state: HistoryUiState,
    onQueryChanged: (String) -> Unit,
    onStatusSelected: (UploadStatus?) -> Unit,
    onOpenRecovery: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("history_list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onQueryChanged,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search filename, folder, or [vid:...] marker") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = state.selectedStatus == null,
                    onClick = { onStatusSelected(null) },
                    label = { Text("All") },
                )
                listOf(
                    UploadStatus.UPLOADED to "Uploaded",
                    UploadStatus.FAILED to "Failed",
                    UploadStatus.AMBIGUOUS to "Ambiguous",
                    UploadStatus.PENDING to "Pending",
                ).forEach { (status, label) ->
                    FilterChip(
                        selected = state.selectedStatus == status,
                        onClick = { onStatusSelected(status) },
                        label = { Text(label) },
                    )
                }
            }
        }

        if (state.items.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.History,
                    title = "No History Matches",
                    subtitle = "Videos processed or discovered will appear here with Telegram confirmation message IDs and audit markers.",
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
                        Formatting.parentFolderPath(item.relativePath, item.fileName)?.let { folderPath ->
                            Text(
                                "Folder: $folderPath",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            "${Formatting.formatBytes(item.sizeBytes)} • Marker ${item.uploadMarker}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        item.telegramMessageId?.let { msgId ->
                            val dateStr = item.uploadedAtMs?.let {
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it))
                            } ?: ""
                            Text(
                                "Telegram Message ID: $msgId • $dateStr",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        item.lastErrorMessage?.let { err ->
                            UploadErrorDetails(item.status, item.lastErrorCode, err)
                        }
                        if (item.status == UploadStatus.AMBIGUOUS) {
                            FilledTonalButton(onClick = onOpenRecovery) {
                                Text("Reconcile Safely in Recovery")
                            }
                        }
                    }
                }
            }
        }
    }
}
