package com.suraj.telethonuploader.feature.recovery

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.ui.ConfirmationDialog
import com.suraj.telethonuploader.core.ui.EmptyStateCard
import com.suraj.telethonuploader.core.ui.SectionCard
import com.suraj.telethonuploader.core.ui.StatusBadge
import com.suraj.telethonuploader.core.ui.UploadErrorDetails
import com.suraj.telethonuploader.domain.model.UploadItem

@Composable
fun RecoveryRoute(
    viewModel: RecoveryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RecoveryScreen(
        state = state,
        onCheckChannel = viewModel::checkTelegramChannel,
        onConfirmRequeue = viewModel::confirmSafeRequeue,
        onMarkManualUploaded = viewModel::markUploadedManually,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecoveryScreen(
    state: RecoveryUiState,
    onCheckChannel: (Long) -> Unit,
    onConfirmRequeue: (Long) -> Unit,
    onMarkManualUploaded: (Long, Long) -> Unit,
) {
    var requeueTarget by remember { mutableStateOf<UploadItem?>(null) }
    var manualMarkTarget by remember { mutableStateOf<UploadItem?>(null) }
    var manualMsgIdInput by remember { mutableStateOf("") }

    requeueTarget?.let { target ->
        ConfirmationDialog(
            title = "Confirm Safe Re-Queue?",
            message = "You verified that \"${target.fileName}\" (${target.uploadMarker}) does not exist on the target channel. Move back to Pending queue?",
            confirmLabel = "Re-Queue Safely",
            onConfirm = {
                val id = target.id
                requeueTarget = null
                onConfirmRequeue(id)
            },
            onDismiss = { requeueTarget = null },
        )
    }

    manualMarkTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { manualMarkTarget = null },
            title = { Text("Mark Uploaded Manually") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the confirmed Telegram message ID for \"${target.fileName}\":")
                    OutlinedTextField(
                        value = manualMsgIdInput,
                        onValueChange = { manualMsgIdInput = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Telegram Message ID") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                val parsed = manualMsgIdInput.toLongOrNull() ?: 0L
                Button(
                    onClick = {
                        val id = target.id
                        manualMarkTarget = null
                        manualMsgIdInput = ""
                        onMarkManualUploaded(id, parsed)
                    },
                    enabled = parsed > 0L,
                ) {
                    Text("Confirm Uploaded")
                }
            },
            dismissButton = {
                TextButton(onClick = { manualMarkTarget = null }) { Text("Cancel") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Duplicate-Safe Ambiguous Recovery") {
                Text(
                    text = "Interrupted uploads retain their staged files and never retry blindly. Run Check Telegram Channel first so we adopt any message Telegram already accepted.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                state.statusBanner?.let { msg ->
                    ElevatedCard(
                        colors = CardDefaults.elevatedCardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        ),
                    ) {
                        Text(
                            text = msg,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }

        if (state.ambiguousItems.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.VerifiedUser,
                    title = "No Ambiguous Uploads",
                    subtitle = "All completed and active transfers have deterministic delivery state.",
                )
            }
        } else {
            items(state.ambiguousItems, key = { it.id }) { item ->
                val isChecking = state.checkingItemId == item.id
                val verifiedMissing = item.id in state.verifiedMissingItemIds
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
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
                        Text(
                            "${Formatting.formatBytes(item.sizeBytes)} • Marker ${item.uploadMarker}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        item.lastErrorMessage?.let { err ->
                            UploadErrorDetails(item.status, item.lastErrorCode, err)
                        }
                        if (verifiedMissing) {
                            Text(
                                "Verified absent from recent Telegram channel messages. Safe to re-queue.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { onCheckChannel(item.id) },
                                enabled = !isChecking,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.FactCheck, contentDescription = null)
                                Text(if (isChecking) " Checking..." else " Check Telegram Channel")
                            }
                            if (verifiedMissing) {
                                FilledTonalButton(onClick = { requeueTarget = item }) {
                                    Text("Re-Queue Safely")
                                }
                            }
                            OutlinedButton(onClick = {
                                manualMsgIdInput = ""
                                manualMarkTarget = item
                            }) {
                                Text("Mark Uploaded")
                            }
                        }
                    }
                }
            }
        }
    }
}
