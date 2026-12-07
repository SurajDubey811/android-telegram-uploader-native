package com.suraj.telethonuploader.feature.library

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Preview
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.ui.ConfirmationDialog
import com.suraj.telethonuploader.core.ui.EmptyStateCard
import com.suraj.telethonuploader.core.ui.KeyValueRow
import com.suraj.telethonuploader.core.ui.SectionCard
import com.suraj.telethonuploader.core.ui.StatusBadge
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.UploadStatus

data class SharedMediaImportRequest(val requestId: Long, val uriStrings: List<String>)

@Composable
fun LibraryRoute(
    shareImportRequest: SharedMediaImportRequest? = null,
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(shareImportRequest?.requestId) {
        shareImportRequest?.let { viewModel.importSharedVideos(it.requestId, it.uriStrings) }
    }
    val treePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.scanSelectedTree(uri)
        }
    }

    LibraryScreen(
        state = state,
        onPickFolder = { treePickerLauncher.launch(null) },
        onRescan = viewModel::rescanActiveRoot,
        onSwitchFolder = viewModel::switchFolder,
        onOpenChannelPicker = viewModel::loadChannelsForPicker,
        onSelectFolderChannel = viewModel::setActiveFolderChannel,
        onDryRun = viewModel::runDryRun,
        onDismissDryRun = viewModel::dismissDryRun,
        onDeleteUploaded = viewModel::deleteUploadedFromPhone,
        onSearchChanged = viewModel::onSearchQueryChanged,
        onSetItemIncluded = viewModel::setItemIncluded,
        onIncludeAllPending = viewModel::includeAllPending,
        onClearPendingSelection = viewModel::clearPendingSelection,
        onStartSelectedUploads = viewModel::startSelectedUploads,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    state: LibraryUiState,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onSwitchFolder: (String) -> Unit = {},
    onOpenChannelPicker: () -> Unit = {},
    onSelectFolderChannel: (TargetChannel?) -> Unit = {},
    onDryRun: () -> Unit,
    onDismissDryRun: () -> Unit,
    onDeleteUploaded: () -> Unit,
    onSearchChanged: (String) -> Unit,
    onSetItemIncluded: (Long, Boolean) -> Unit = { _, _ -> },
    onIncludeAllPending: () -> Unit = {},
    onClearPendingSelection: () -> Unit = {},
    onStartSelectedUploads: () -> Unit = {},
) {
    var showDeleteConfirmation by remember { mutableStateOf(false) }
    var showChannelPicker by remember { mutableStateOf(false) }
    var showUploadConfirmation by remember { mutableStateOf(false) }
    val selectedPending = state.videos.filter { it.status == UploadStatus.PENDING && !it.isSkipped }
    val selectedPendingBytes = selectedPending.sumOf { it.sizeBytes }
    val isSharedInbox = state.activeRoot?.treeUri?.startsWith("shared://") == true

    if (showChannelPicker) {
        AlertDialog(
            onDismissRequest = { showChannelPicker = false },
            title = { Text("Folder Target Channel") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Choose a specific channel for \"${state.activeRoot?.displayName ?: "Folder"}\", or use your default channel (${state.defaultChannelTitle ?: "None"}).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = {
                            onSelectFolderChannel(null)
                            showChannelPicker = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Use Default (${state.defaultChannelTitle ?: "Not Set"})")
                    }
                    if (state.isLoadingChannels) {
                        CircularProgressIndicator()
                    } else {
                        state.availableChannels.take(10).forEach { channel ->
                            FilledTonalButton(
                                onClick = {
                                    onSelectFolderChannel(channel)
                                    showChannelPicker = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(channel.username?.let { "@$it (${channel.title})" } ?: channel.title)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showChannelPicker = false }) { Text("Close") }
            },
        )
    }

    if (showDeleteConfirmation) {
        ConfirmationDialog(
            title = "Delete Uploaded Videos from Phone?",
            message = "Delete ${state.deletableUploadedCount} already-uploaded video(s) (${Formatting.formatBytes(state.deletableUploadedBytes)}) from phone storage? Only files with confirmed Telegram uploads will be deleted. This cannot be undone.",
            confirmLabel = "Delete from Phone",
            onConfirm = {
                showDeleteConfirmation = false
                onDeleteUploaded()
            },
            onDismiss = { showDeleteConfirmation = false },
        )
    }
    if (showUploadConfirmation) {
        ConfirmationDialog(
            title = "Upload selected videos?",
            message = buildString {
                append("Upload ${selectedPending.size} video(s) (${Formatting.formatBytes(selectedPendingBytes)})")
                val channel = state.activeRoot?.targetChannelLabel ?: state.defaultChannelTitle
                if (!channel.isNullOrBlank()) append(" to $channel")
                append(". The original files stay in their source location.")
                if (state.deleteSourceAfterUpload && !isSharedInbox) {
                    append(" The app is set to delete source videos after Telegram confirms each upload.")
                }
            },
            confirmLabel = "Upload ${selectedPending.size} Videos",
            onConfirm = {
                showUploadConfirmation = false
                onStartSelectedUploads()
            },
            onDismiss = { showUploadConfirmation = false },
        )
    }
    state.dryRunReport?.let { report ->
        AlertDialog(
            onDismissRequest = onDismissDryRun,
            title = { Text("Dry-Run Preview (Read-Only)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    KeyValueRow("Would Upload", "${report.wouldUploadCount} (${Formatting.formatBytes(report.wouldUploadBytes)})")
                    KeyValueRow("Already Uploaded", "${report.alreadyUploadedCount}")
                    KeyValueRow("Oversized (Skipped/Fail)", "${report.oversizedCount}")
                    KeyValueRow("Needs Recovery (Ambiguous)", "${report.needsRecoveryCount}")
                    KeyValueRow("Active Size Limit", Formatting.formatBytes(report.maxAllowedBytes))
                }
            },
            confirmButton = {
                TextButton(onClick = onDismissDryRun) { Text("Close") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = if (isSharedInbox) "Shared Videos" else "Android Source Folder (Read-Only SAF)") {
                Text(
                    text = state.activeRoot?.let {
                        if (isSharedInbox) {
                            "${it.lastFileCount} shared video(s). A private app copy is kept until upload is confirmed; originals remain in the source app."
                        } else {
                            "Selected: ${it.displayName} (${it.lastFileCount} videos)"
                        }
                    } ?: "Select a folder on your phone to find videos in it and its subfolders.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                state.sharedImportMessage?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message.startsWith("Could not") || message.startsWith("No supported")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                    )
                }
                if (state.isImportingSharedVideos) CircularProgressIndicator()
                state.activeRoot?.let { root ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val channelLabel = root.targetChannelLabel
                            ?: state.defaultChannelTitle?.let { "$it (Default)" }
                            ?: "Not configured"
                        Text(
                            text = "Target: $channelLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                onOpenChannelPicker()
                                showChannelPicker = true
                            },
                            enabled = !state.isScanning,
                        ) {
                            Text("Change Channel")
                        }
                    }
                }
                if (state.recentRoots.size > 1) {
                    Text(
                        text = "Recent Folders",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        state.recentRoots.forEach { root ->
                            FilterChip(
                                selected = root.isActive,
                                onClick = { if (!root.isActive && !state.isScanning) onSwitchFolder(root.treeUri) },
                                label = { Text("${root.displayName} (${root.lastFileCount})") },
                            )
                        }
                    }
                }
                state.lastScanSummary?.let { scan ->
                    Text(
                        text = "Last scan: ${scan.totalFound} total • ${scan.newlyAdded} new • ${scan.alreadyUploaded} uploaded • ${Formatting.formatBytes(scan.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                state.deleteStatusMessage?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
                state.errorMessage?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = onPickFolder, enabled = !state.isScanning && !state.isDeletingUploaded) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Text(" Choose Folder")
                    }
                    if (state.activeRoot != null && !isSharedInbox) {
                        FilledTonalButton(onClick = onRescan, enabled = !state.isScanning && !state.isDeletingUploaded) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Text(" Rescan")
                        }
                    }
                    if (state.videos.isNotEmpty()) {
                        OutlinedButton(onClick = onDryRun, enabled = !state.isScanning && !state.isDeletingUploaded) {
                            Icon(Icons.Default.Preview, contentDescription = null)
                            Text(" Dry Run")
                        }
                    }
                    if (state.deletableUploadedCount > 0) {
                        OutlinedButton(
                            onClick = { showDeleteConfirmation = true },
                            enabled = !state.isScanning && !state.isDeletingUploaded,
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null)
                            Text(" Delete Uploaded (${state.deletableUploadedCount})")
                        }
                    }
                }
                if (state.isScanning || state.isDeletingUploaded) {
                    CircularProgressIndicator(modifier = Modifier.padding(top = 4.dp))
                }
            }
        }

        if (state.videos.any { it.status == UploadStatus.PENDING }) {
            item {
                SectionCard(title = "Upload Selection") {
                    Text(
                        "${selectedPending.size} video(s) selected · ${Formatting.formatBytes(selectedPendingBytes)}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "Choose which pending videos to include in the next upload.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onIncludeAllPending) { Text("Select all") }
                        TextButton(onClick = onClearPendingSelection) { Text("Clear selection") }
                    }
                    Button(
                        onClick = { showUploadConfirmation = true },
                        enabled = selectedPending.isNotEmpty() && !state.isScanning && !state.isDeletingUploaded && !state.isImportingSharedVideos,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Upload ${selectedPending.size} Selected")
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchChanged,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search filename or subfolder...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (state.videos.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.VideoLibrary,
                    title = "No Discovered Videos",
                    subtitle = if (isSharedInbox) {
                        "No shared videos are waiting here. Share a video from Gallery or Files, or choose a folder to scan."
                    } else {
                        "Choose a folder on your phone to find videos in it and its subfolders."
                    },
                    actionLabel = "Select Folder",
                    onAction = onPickFolder,
                )
            }
        } else {
            items(state.videos, key = { it.id }) { item ->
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
                            if (item.status == UploadStatus.PENDING) {
                                Checkbox(
                                    checked = !item.isSkipped,
                                    onCheckedChange = { included -> onSetItemIncluded(item.id, included) },
                                    enabled = !state.isScanning && !state.isDeletingUploaded,
                                )
                            }
                            StatusBadge(item.status)
                        }
                        Text(
                            text = item.relativePath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            val sizePart = Formatting.formatBytes(item.sizeBytes)
                            val label = if (item.status == UploadStatus.UPLOADED && item.sourceMissing) {
                                "$sizePart • Deleted from phone"
                            } else {
                                sizePart
                            }
                            Text(label, style = MaterialTheme.typography.labelMedium)
                            Text(item.uploadMarker, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
