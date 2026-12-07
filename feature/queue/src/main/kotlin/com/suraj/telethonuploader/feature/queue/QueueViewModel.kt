package com.suraj.telethonuploader.feature.queue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.QueueSortOrder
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

enum class QueueFilter { ALL_ACTIVE, PENDING, FAILED, SKIPPED }

data class QueueUiState(
    val filter: QueueFilter = QueueFilter.ALL_ACTIVE,
    val sortOrder: QueueSortOrder = QueueSortOrder.DEFAULT_OLDEST_FIRST,
    val items: List<UploadItem> = emptyList(),
    val failedCount: Int = 0,
    val skippedCount: Int = 0,
    val isRunning: Boolean = false,
)

@HiltViewModel
class QueueViewModel @Inject constructor(
    private val uploadRepository: UploadRepository,
    private val settingsRepository: SettingsRepository,
    private val retryFailedUseCase: RetryFailedUseCase,
) : ViewModel() {

    private val filterFlow = MutableStateFlow(QueueFilter.ALL_ACTIVE)

    val uiState: StateFlow<QueueUiState> = combine(
        uploadRepository.activeRootItems,
        uploadRepository.progress,
        settingsRepository.settingsFlow,
        filterFlow,
    ) { all, progress, settings, filter ->
        val nonUploaded = all.filter {
            it.status == UploadStatus.PENDING ||
                it.status == UploadStatus.DOWNLOADING ||
                it.status == UploadStatus.UPLOADING ||
                it.status == UploadStatus.FAILED
        }
        val activePool = nonUploaded.filter { !it.isSkipped }
        val skippedPool = nonUploaded.filter { it.isSkipped }
        val rawFiltered = when (filter) {
            QueueFilter.ALL_ACTIVE -> activePool
            QueueFilter.PENDING -> activePool.filter { it.status == UploadStatus.PENDING }
            QueueFilter.FAILED -> activePool.filter { it.status == UploadStatus.FAILED }
            QueueFilter.SKIPPED -> skippedPool
        }
        val sorted = rawFiltered.sortedWith(comparatorFor(settings.queueSortOrder))
        QueueUiState(
            filter = filter,
            sortOrder = settings.queueSortOrder,
            items = sorted,
            failedCount = activePool.count { it.status == UploadStatus.FAILED },
            skippedCount = skippedPool.size,
            isRunning = progress.isRunning,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = QueueUiState(),
    )

    private fun comparatorFor(sortOrder: QueueSortOrder): Comparator<UploadItem> = when (sortOrder) {
        QueueSortOrder.DEFAULT_OLDEST_FIRST -> compareByDescending<UploadItem> { it.priorityOrder }
            .thenBy { it.createdAtMs }
            .thenBy { it.id }
        QueueSortOrder.NEWEST_FIRST -> compareByDescending<UploadItem> { it.priorityOrder }
            .thenByDescending { it.createdAtMs }
            .thenByDescending { it.id }
        QueueSortOrder.NAME_ASC -> compareByDescending<UploadItem> { it.priorityOrder }
            .thenBy { it.fileName.lowercase() }
            .thenBy { it.id }
        QueueSortOrder.SIZE_ASC -> compareByDescending<UploadItem> { it.priorityOrder }
            .thenBy { it.sizeBytes }
            .thenBy { it.id }
        QueueSortOrder.SIZE_DESC -> compareByDescending<UploadItem> { it.priorityOrder }
            .thenByDescending { it.sizeBytes }
            .thenBy { it.id }
    }

    fun setFilter(filter: QueueFilter) {
        filterFlow.value = filter
    }

    fun setSortOrder(order: QueueSortOrder) {
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(queueSortOrder = order) }
        }
    }

    fun skipItem(itemId: Long) {
        viewModelScope.launch { uploadRepository.setItemSkipped(itemId, true) }
    }

    fun restoreItem(itemId: Long) {
        viewModelScope.launch { uploadRepository.setItemSkipped(itemId, false) }
    }

    fun prioritizeItem(itemId: Long) {
        viewModelScope.launch { uploadRepository.prioritizeQueueItem(itemId) }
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
