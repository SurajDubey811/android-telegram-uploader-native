package com.suraj.telethonuploader.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.core.common.LogEntry
import com.suraj.telethonuploader.data.repository.LogRepository
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.ThemeMode
import com.suraj.telethonuploader.domain.model.UploadSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val settings: UploadSettings = UploadSettings(),
    val recentLogs: List<LogEntry> = emptyList(),
    val feedbackMessage: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val uploadRepository: UploadRepository,
    private val logRepository: LogRepository,
) : ViewModel() {

    private val feedbackFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<SettingsUiState> = combine(
        settingsRepository.settingsFlow,
        logRepository.recentLogs,
        feedbackFlow,
    ) { settings, logs, feedback ->
        SettingsUiState(
            settings = settings,
            recentLogs = logs.takeLast(80).reversed(),
            feedbackMessage = feedback,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SettingsUiState(),
    )

    fun setThemeMode(mode: ThemeMode) = update { it.copy(themeMode = mode) }
    fun setWifiOnly(enabled: Boolean) = update { it.copy(wifiOnly = enabled) }
    fun setRequireCharging(enabled: Boolean) = update { it.copy(requireCharging = enabled) }
    fun setAutoResume(enabled: Boolean) = update { it.copy(autoResumeOnNetworkRecovery = enabled) }
    fun setDedupByHash(enabled: Boolean) = update { it.copy(deduplicateByContentHash = enabled) }
    fun setMaxRetries(retries: Int) = update { it.copy(maxRetries = retries) }
    fun setPremiumOverride(overrideValue: Boolean?) = update { it.copy(forcePremiumOverride = overrideValue) }

    fun runSafeCleanup() {
        viewModelScope.launch {
            uploadRepository.cleanupSafeTempArtifacts()
            feedbackFlow.value = "Cleaned completed temp staging artifacts safely (retained ambiguous/failed items)."
        }
    }

    fun clearLogs() {
        logRepository.clearLogs()
        feedbackFlow.value = "Diagnostic log files cleared."
    }

    private fun update(transform: (UploadSettings) -> UploadSettings) {
        viewModelScope.launch {
            settingsRepository.updateSettings(transform)
        }
    }
}
