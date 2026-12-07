package com.suraj.telethonuploader.feature.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.DryRunReport
import com.suraj.telethonuploader.domain.model.ScanRoot
import com.suraj.telethonuploader.domain.model.ScanSummary
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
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
    val isDeletingUploaded: Boolean = false,
    val deletableUploadedCount: Int = 0,
    val deletableUploadedBytes: Long = 0L,
    val lastScanSummary: ScanSummary? = null,
    val deleteStatusMessage: String? = null,
    val dryRunReport: DryRunReport? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val uploadRepository: UploadRepository,
    private val scanFolderUseCase: ScanFolderUseCase,
    private val dryRunUseCase: DryRunUseCase,
) : ViewModel() {

    private val queryFlow = MutableStateFlow("")
    private val scanningFlow = MutableStateFlow(false)
    private val deletingFlow = MutableStateFlow(false)
    private val lastSummaryFlow = MutableStateFlow<ScanSummary?>(null)
    private val deleteMessageFlow = MutableStateFlow<String?>(null)
    private val dryRunFlow = MutableStateFlow<DryRunReport?>(null)
    private val errorFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<LibraryUiState> = combine(
        uploadRepository.scanRoots,
        uploadRepository.activeRootItems,
        queryFlow,
        combine(scanningFlow, deletingFlow) { s, d -> s to d },
        combine(lastSummaryFlow, deleteMessageFlow, dryRunFlow, errorFlow) { s, del, d, e -> Quad(s, del, d, e) },
    ) { roots, items, query, flags, extra ->
        val filtered = if (query.isBlank()) {
            items
        } else {
            val q = query.trim().lowercase()
            items.filter { it.fileName.lowercase().contains(q) || it.relativePath.lowercase().contains(q) }
        }
        val deletable = items.filter {
            it.status == UploadStatus.UPLOADED &&
                (it.telegramMessageId ?: 0L) > 0L &&
                !it.sourceMissing
        }
        LibraryUiState(
            activeRoot = roots.firstOrNull { it.isActive } ?: roots.firstOrNull(),
            videos = filtered,
            searchQuery = query,
            isScanning = flags.first,
            isDeletingUploaded = flags.second,
            deletableUploadedCount = deletable.size,
            deletableUploadedBytes = deletable.sumOf { it.sizeBytes },
            lastScanSummary = extra.first,
            deleteStatusMessage = extra.second,
            dryRunReport = extra.third,
            errorMessage = extra.fourth,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(),
    )

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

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

    fun deleteUploadedFromPhone() {
        viewModelScope.launch {
            deletingFlow.value = true
            errorFlow.value = null
            deleteMessageFlow.value = null
            runCatching { uploadRepository.deleteUploadedSourceFiles(activeFolderOnly = true) }
                .onSuccess { res ->
                    deleteMessageFlow.value = buildString {
                        append("Deleted ${res.deletedCount} file(s) (${Formatting.formatBytes(res.freedBytes)} freed)")
                        if (res.alreadyMissingCount > 0) {
                            append(" • ${res.alreadyMissingCount} already removed")
                        }
                        if (res.permissionDeniedCount > 0) {
                            append(" • ${res.permissionDeniedCount} denied (tap Choose Folder to re-grant write permission)")
                        }
                        if (res.failedCount > 0) {
                            append(" • ${res.failedCount} failed")
                        }
                    }
                }
                .onFailure { err ->
                    errorFlow.value = err.message ?: "Failed deleting uploaded files"
                }
            deletingFlow.value = false
        }
    }
}
