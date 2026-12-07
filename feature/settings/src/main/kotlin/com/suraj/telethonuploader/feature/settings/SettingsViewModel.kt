package com.suraj.telethonuploader.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.common.LogEntry
import com.suraj.telethonuploader.core.storage.DeviceStorageStats
import com.suraj.telethonuploader.data.repository.LogRepository
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.CaptionStyle
import com.suraj.telethonuploader.domain.model.PhoneStorageStatus
import com.suraj.telethonuploader.domain.model.ThemeMode
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.domain.model.UploadStatus
import com.suraj.telethonuploader.domain.usecase.UploadServiceController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val settings: UploadSettings = UploadSettings(),
    val storageStatus: PhoneStorageStatus = PhoneStorageStatus(),
    val recentLogs: List<LogEntry> = emptyList(),
    val deletableUploadedCount: Int = 0,
    val deletableUploadedBytes: Long = 0L,
    val isDeletingUploaded: Boolean = false,
    val feedbackMessage: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val uploadRepository: UploadRepository,
    private val logRepository: LogRepository,
    private val serviceController: UploadServiceController,
) : ViewModel() {

    private val feedbackFlow = MutableStateFlow<String?>(null)
    private val deletingFlow = MutableStateFlow(false)
    private val deviceStatsFlow = MutableStateFlow(DeviceStorageStats())

    init {
        refreshStorageStatus()
        combine(
            uploadRepository.allItems,
            uploadRepository.progress.map { it.phase }.distinctUntilChanged(),
        ) { _, _ -> Unit }
            .onEach { refreshStorageStatus() }
            .launchIn(viewModelScope)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        settingsRepository.settingsFlow,
        logRepository.recentLogs,
        uploadRepository.allItems,
        deviceStatsFlow,
        combine(deletingFlow, feedbackFlow) { d, f -> d to f },
    ) { settings, logs, items, deviceStats, flags ->
        val deletable = items.filter {
            it.status == UploadStatus.UPLOADED &&
                (it.telegramMessageId ?: 0L) > 0L &&
                !it.sourceMissing
        }
        val reclaimableBytes = deletable.sumOf { it.sizeBytes }
        SettingsUiState(
            settings = settings,
            storageStatus = PhoneStorageStatus(
                totalDeviceBytes = deviceStats.totalDeviceBytes,
                availableDeviceBytes = deviceStats.availableDeviceBytes,
                stagingUsedBytes = deviceStats.stagingUsedBytes,
                tdlibCacheBytes = deviceStats.tdlibCacheBytes,
                reclaimableUploadedCount = deletable.size,
                reclaimableUploadedBytes = reclaimableBytes,
            ),
            recentLogs = logs.takeLast(80).reversed(),
            deletableUploadedCount = deletable.size,
            deletableUploadedBytes = reclaimableBytes,
            isDeletingUploaded = flags.first,
            feedbackMessage = flags.second,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SettingsUiState(),
    )

    fun setThemeMode(mode: ThemeMode) = update { it.copy(themeMode = mode) }
    fun setWifiOnly(enabled: Boolean) = update { it.copy(wifiOnly = enabled) }
    fun setRequireCharging(enabled: Boolean) = update { it.copy(requireCharging = enabled) }
    fun setAutoResume(enabled: Boolean) {
        update { it.copy(autoResumeOnNetworkRecovery = enabled) }
        if (!enabled) {
            serviceController.cancelScheduledRecovery()
        }
    }
    fun setDedupByHash(enabled: Boolean) = update { it.copy(deduplicateByContentHash = enabled) }
    fun setMaxRetries(retries: Int) = update { it.copy(maxRetries = retries) }
    fun setPremiumOverride(overrideValue: Boolean?) = update { it.copy(forcePremiumOverride = overrideValue) }
    fun setDeleteSourceAfterUpload(enabled: Boolean) = update { it.copy(deleteSourceAfterUpload = enabled) }
    fun setMaxStagingCapBytes(bytes: Long) = update { it.copy(maxStagingCapBytes = bytes) }
    fun setFloodWaitMaxSeconds(seconds: Long) = update { it.copy(floodWaitMaxSeconds = seconds) }
    fun setCaptionStyle(style: CaptionStyle) = update { it.copy(captionStyle = style) }

    fun refreshStorageStatus() {
        viewModelScope.launch {
            runCatching { uploadRepository.getDeviceStorageStats() }
                .onSuccess { deviceStatsFlow.value = it }
        }
    }

    fun deleteAllUploadedSourceFiles() {
        viewModelScope.launch {
            deletingFlow.value = true
            runCatching { uploadRepository.deleteUploadedSourceFiles(activeFolderOnly = false) }
                .onSuccess { res ->
                    feedbackFlow.value = buildString {
                        append("Deleted ${res.deletedCount} uploaded file(s) from phone (${Formatting.formatBytes(res.freedBytes)} freed)")
                        if (res.alreadyMissingCount > 0) append(" • ${res.alreadyMissingCount} already missing")
                        if (res.permissionDeniedCount > 0) append(" • ${res.permissionDeniedCount} denied (re-choose folder in Library)")
                        if (res.failedCount > 0) append(" • ${res.failedCount} failed")
                    }
                    refreshStorageStatus()
                }
                .onFailure { err ->
                    feedbackFlow.value = err.message ?: "Failed deleting uploaded files"
                }
            deletingFlow.value = false
        }
    }

    fun runSafeCleanup() {
        viewModelScope.launch {
            uploadRepository.cleanupSafeTempArtifacts()
            refreshStorageStatus()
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
