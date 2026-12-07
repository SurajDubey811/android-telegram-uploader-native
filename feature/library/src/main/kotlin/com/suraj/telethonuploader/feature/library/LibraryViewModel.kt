package com.suraj.telethonuploader.feature.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.DryRunReport
import com.suraj.telethonuploader.domain.model.ScanRoot
import com.suraj.telethonuploader.domain.model.ScanSummary
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.usecase.DryRunUseCase
import com.suraj.telethonuploader.domain.usecase.ScanFolderUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LibraryUiState(
    val activeRoot: ScanRoot? = null,
    val videos: List<UploadItem> = emptyList(),
    val searchQuery: String = "",
    val isScanning: Boolean = false,
    val lastScanSummary: ScanSummary? = null,
    val dryRunReport: DryRunReport? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    uploadRepository: UploadRepository,
    private val scanFolderUseCase: ScanFolderUseCase,
    private val dryRunUseCase: DryRunUseCase,
) : ViewModel() {

    private val queryFlow = MutableStateFlow("")
    private val scanningFlow = MutableStateFlow(false)
    private val lastSummaryFlow = MutableStateFlow<ScanSummary?>(null)
    private val dryRunFlow = MutableStateFlow<DryRunReport?>(null)
    private val errorFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<LibraryUiState> = combine(
        uploadRepository.scanRoots,
        uploadRepository.allItems,
        queryFlow,
        scanningFlow,
        combine(lastSummaryFlow, dryRunFlow, errorFlow) { s, d, e -> Triple(s, d, e) },
    ) { roots, items, query, scanning, extra ->
        val filtered = if (query.isBlank()) {
            items
        } else {
            val q = query.trim().lowercase()
            items.filter { it.fileName.lowercase().contains(q) || it.relativePath.lowercase().contains(q) }
        }
        LibraryUiState(
            activeRoot = roots.firstOrNull { it.isActive } ?: roots.firstOrNull(),
            videos = filtered,
            searchQuery = query,
            isScanning = scanning,
            lastScanSummary = extra.first,
            dryRunReport = extra.second,
            errorMessage = extra.third,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(),
    )

    fun onSearchQueryChanged(query: String) {
        queryFlow.value = query
    }

    fun scanSelectedTree(uri: Uri) {
        viewModelScope.launch {
            scanningFlow.value = true
            errorFlow.value = null
            runCatching { scanFolderUseCase(uri.toString()) }
                .onSuccess { lastSummaryFlow.value = it }
                .onFailure { errorFlow.value = it.message ?: "Folder scan failed" }
            scanningFlow.value = false
        }
    }

    fun rescanActiveRoot() {
        val activeUri = uiState.value.activeRoot?.treeUri ?: return
        scanSelectedTree(Uri.parse(activeUri))
    }

    fun runDryRun() {
        viewModelScope.launch {
            errorFlow.value = null
            runCatching { dryRunUseCase() }
                .onSuccess { dryRunFlow.value = it }
                .onFailure { errorFlow.value = it.message ?: "Dry run failed" }
        }
    }

    fun dismissDryRun() {
        dryRunFlow.value = null
    }
}
