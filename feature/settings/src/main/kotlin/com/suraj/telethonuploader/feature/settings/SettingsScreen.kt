package com.suraj.telethonuploader.feature.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.ui.SectionCard
import com.suraj.telethonuploader.domain.model.ThemeMode
import kotlin.math.roundToInt

@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SettingsScreen(
        state = state,
        onThemeSelected = viewModel::setThemeMode,
        onWifiOnlyChanged = viewModel::setWifiOnly,
        onRequireChargingChanged = viewModel::setRequireCharging,
        onAutoResumeChanged = viewModel::setAutoResume,
        onDedupChanged = viewModel::setDedupByHash,
        onMaxRetriesChanged = viewModel::setMaxRetries,
        onPremiumOverrideChanged = viewModel::setPremiumOverride,
        onRunSafeCleanup = viewModel::runSafeCleanup,
        onClearLogs = viewModel::clearLogs,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onThemeSelected: (ThemeMode) -> Unit,
    onWifiOnlyChanged: (Boolean) -> Unit,
    onRequireChargingChanged: (Boolean) -> Unit,
    onAutoResumeChanged: (Boolean) -> Unit,
    onDedupChanged: (Boolean) -> Unit,
    onMaxRetriesChanged: (Int) -> Unit,
    onPremiumOverrideChanged: (Boolean?) -> Unit,
    onRunSafeCleanup: () -> Unit,
    onClearLogs: () -> Unit,
) {
    val context = LocalContext.current
    var hasNotifPerm by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        )
    }
    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted -> hasNotifPerm = granted }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.feedbackMessage?.let { msg ->
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Text(msg, modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.secondary)
                }
            }
        }

        if (!hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            item {
                SectionCard(title = "Android Notification Permission") {
                    Text("Allow foreground upload notifications so live progress, pause, and stop controls appear in the status bar.")
                    Button(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text("Grant Notification Permission")
                    }
                }
            }
        }

        item {
            SectionCard(title = "Appearance") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.settings.themeMode == mode,
                            onClick = { onThemeSelected(mode) },
                            label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) },
                        )
                    }
                }
            }
        }

        item {
            SectionCard(title = "Reliability, Network & Retry Policy") {
                ToggleRow("Wi-Fi Only (Unmetered)", state.settings.wifiOnly, onWifiOnlyChanged)
                ToggleRow("Require Charging for Recovery Worker", state.settings.requireCharging, onRequireChargingChanged)
                ToggleRow("Auto-Resume Safe Pending Uploads", state.settings.autoResumeOnNetworkRecovery, onAutoResumeChanged)
                ToggleRow("Content-Hash Duplicate Prevention", state.settings.deduplicateByContentHash, onDedupChanged)

                Text(
                    "Max Transient Retries: ${state.settings.maxRetries}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = state.settings.maxRetries.toFloat(),
                    onValueChange = { onMaxRetriesChanged(it.roundToInt()) },
                    valueRange = 1f..10f,
                    steps = 8,
                )

                Text("Telegram Size Ceiling Override", style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = state.settings.forcePremiumOverride == null,
                        onClick = { onPremiumOverrideChanged(null) },
                        label = { Text("Auto") },
                    )
                    FilterChip(
                        selected = state.settings.forcePremiumOverride == false,
                        onClick = { onPremiumOverrideChanged(false) },
                        label = { Text("2 GB Standard") },
                    )
                    FilterChip(
                        selected = state.settings.forcePremiumOverride == true,
                        onClick = { onPremiumOverrideChanged(true) },
                        label = { Text("4 GB Premium") },
                    )
                }
            }
        }

        item {
            SectionCard(title = "Temporary Staging & Logs") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onRunSafeCleanup) {
                        Text("Run Safe Temp Cleanup")
                    }
                    OutlinedButton(onClick = onClearLogs) {
                        Text("Clear Logs")
                    }
                }
            }
        }

        item {
            Text("Redacted Diagnostic Logs (${state.recentLogs.size})", style = MaterialTheme.typography.titleMedium)
        }

        itemsIndexed(state.recentLogs, key = { idx, log -> "${idx}-${log.timestampMs}" }) { _, log ->
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("[${log.level.name}] ${log.tag}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    Text(log.message, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
