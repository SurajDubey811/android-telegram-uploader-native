package com.suraj.telethonuploader.feature.queue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import com.suraj.telethonuploader.domain.usecase.RetryFailedUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class QueueFilter { ALL_ACTIVE, PENDING, FAILED }

data class QueueUiState(
    val filter: QueueFilter = QueueFilter.ALL_ACTIVE,
    val items: List<UploadItem> = emptyList(),
    val failedCount: Int = 0,
    val isRunning: Boolean = false,
)

@HiltViewModel
class QueueViewModel @Inject constructor(
    uploadRepository: UploadRepository,
    private val retryFailedUseCase: RetryFailedUseCase,
) : ViewModel() {

    private val filterFlow = MutableStateFlow(QueueFilter.ALL_ACTIVE)

    val uiState: StateFlow<QueueUiState> = combine(
        uploadRepository.activeRootItems,
        uploadRepository.progress,
        filterFlow,
    ) { all, progress, filter ->
        val queuePool = all.filter {
            it.status == UploadStatus.PENDING ||
                it.status == UploadStatus.DOWNLOADING ||
                it.status == UploadStatus.UPLOADING ||
                it.status == UploadStatus.FAILED
        }
        val filtered = when (filter) {
            QueueFilter.ALL_ACTIVE -> queuePool
            QueueFilter.PENDING -> queuePool.filter { it.status == UploadStatus.PENDING }
            QueueFilter.FAILED -> queuePool.filter { it.status == UploadStatus.FAILED }
        }
        QueueUiState(
            filter = filter,
            items = filtered,
            failedCount = queuePool.count { it.status == UploadStatus.FAILED },
            isRunning = progress.isRunning,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = QueueUiState(),
    )

    fun setFilter(filter: QueueFilter) {
        filterFlow.value = filter
    }

    fun retrySingleFailed(itemId: Long) {
        viewModelScope.launch {
            retryFailedUseCase.retrySingleFailedOnly(itemId)
        }
    }

    fun retryAllFailedAndStart() {
        viewModelScope.launch {
            retryFailedUseCase.retryAllFailedAndStart()
        }
    }
}
