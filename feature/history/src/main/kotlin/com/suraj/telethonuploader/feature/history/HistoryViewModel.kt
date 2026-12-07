package com.suraj.telethonuploader.feature.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class HistoryUiState(
    val searchQuery: String = "",
    val selectedStatus: UploadStatus? = null,
    val items: List<UploadItem> = emptyList(),
)

@HiltViewModel
class HistoryViewModel @Inject constructor(
    uploadRepository: UploadRepository,
) : ViewModel() {

    private val queryFlow = MutableStateFlow("")
    private val statusFilterFlow = MutableStateFlow<UploadStatus?>(null)

    val uiState: StateFlow<HistoryUiState> = combine(
        uploadRepository.allItems,
        queryFlow,
        statusFilterFlow,
    ) { all, query, filterStatus ->
        val filtered = all
            .filter { filterStatus == null || it.status == filterStatus }
            .filter {
                if (query.isBlank()) true
                else {
                    val q = query.trim().lowercase()
                    it.fileName.lowercase().contains(q) ||
                        it.relativePath.lowercase().contains(q) ||
                        it.uploadMarker.lowercase().contains(q)
                }
            }
            .sortedByDescending { it.updatedAtMs }

        HistoryUiState(
            searchQuery = query,
            selectedStatus = filterStatus,
            items = filtered,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HistoryUiState(),
    )

    fun onQueryChanged(query: String) {
        queryFlow.value = query
    }

    fun onStatusSelected(status: UploadStatus?) {
        statusFilterFlow.value = status
    }
}
