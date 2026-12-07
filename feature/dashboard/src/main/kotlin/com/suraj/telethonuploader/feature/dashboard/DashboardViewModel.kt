package com.suraj.telethonuploader.feature.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.core.network.NetworkState
import com.suraj.telethonuploader.data.repository.AuthRepository
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.QueueSummary
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.UploadProgressSnapshot
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.domain.usecase.RetryFailedUseCase
import com.suraj.telethonuploader.domain.usecase.UploadServiceController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DashboardUiState(
    val queueSummary: QueueSummary = QueueSummary(),
    val progress: UploadProgressSnapshot = UploadProgressSnapshot(),
    val networkState: NetworkState = NetworkState(),
    val authState: TelegramAuthState = TelegramAuthState.Unconfigured,
    val settings: UploadSettings = UploadSettings(),
    val activeFolderName: String? = null,
    val activeFolderFileCount: Int = 0,
    val activeFolderChannelTitle: String? = null,
    val activeFolderChannelId: Long? = null,
    val recentActivity: List<RecentActivityEntry> = emptyList(),
    val snackbarMessage: String? = null,
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val uploadRepository: UploadRepository,
    authRepository: AuthRepository,
    settingsRepository: SettingsRepository,
    private val serviceController: UploadServiceController,
    private val retryFailedUseCase: RetryFailedUseCase,
) : ViewModel() {

    private val snackbarFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<DashboardUiState> = combine(
        combine(
            uploadRepository.queueSummary,
            uploadRepository.progress,
            uploadRepository.networkState,
            authRepository.authState,
        ) { summary, progress, network, auth ->
            Quadruple(summary, progress, network, auth)
        },
        combine(
            settingsRepository.settingsFlow,
            uploadRepository.recentEvents,
            uploadRepository.allItems,
            uploadRepository.scanRoots,
            snackbarFlow,
        ) { settings, events, allItems, roots, snack ->
            val namesById = allItems.associate { it.id to it.fileName }
            val aggregated = RecentActivityAggregator.aggregate(
                events = events,
                itemNamesById = namesById,
                limit = 15,
            )
            val activeRoot = roots.firstOrNull { it.isActive } ?: roots.firstOrNull()
            DashboardRightSlice(
                settings = settings,
                activeFolderName = activeRoot?.displayName,
                activeFolderFileCount = activeRoot?.lastFileCount ?: 0,
                activeChannelId = activeRoot?.targetChannelId ?: settings.selectedChannelId,
                activeChannelTitle = activeRoot?.targetChannelLabel ?: settings.selectedChannelTitle,
                recentActivity = aggregated,
                snackbarMessage = snack,
            )
        },
    ) { left, right ->
        DashboardUiState(
            queueSummary = left.first,
            progress = left.second,
            networkState = left.third,
            authState = left.fourth,
            settings = right.settings,
            activeFolderName = right.activeFolderName,
            activeFolderFileCount = right.activeFolderFileCount,
            activeFolderChannelId = right.activeChannelId,
            activeFolderChannelTitle = right.activeChannelTitle,
            recentActivity = right.recentActivity,
            snackbarMessage = right.snackbarMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DashboardUiState(),
    )

    fun startUpload(includeFailed: Boolean = false) {
        serviceController.startUpload(includeFailed = includeFailed)
    }

    fun pauseAfterCurrent() {
        serviceController.pauseAfterCurrent()
    }

    fun stopNow() {
        serviceController.stopNow()
    }

    fun retryFailedAndStart() {
        viewModelScope.launch {
            val retried = retryFailedUseCase.retryAllFailedAndStart()
            snackbarFlow.value = if (retried > 0) {
                "Re-queued $retried failed upload(s)"
            } else {
                "No failed items available to retry"
            }
        }
    }

    fun clearSnackbar() {
        snackbarFlow.value = null
    }
}

private data class DashboardRightSlice(
    val settings: UploadSettings,
    val activeFolderName: String?,
    val activeFolderFileCount: Int,
    val activeChannelId: Long?,
    val activeChannelTitle: String?,
    val recentActivity: List<RecentActivityEntry>,
    val snackbarMessage: String?,
)

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
