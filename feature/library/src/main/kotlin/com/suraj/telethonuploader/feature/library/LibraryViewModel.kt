package com.suraj.telethonuploader.feature.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.data.repository.AuthRepository
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.DryRunReport
import com.suraj.telethonuploader.domain.model.ScanRoot
import com.suraj.telethonuploader.domain.model.ScanSummary
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import com.suraj.telethonuploader.domain.usecase.DryRunUseCase
import com.suraj.telethonuploader.domain.usecase.ImportSharedVideosUseCase
import com.suraj.telethonuploader.domain.usecase.ScanFolderUseCase
import com.suraj.telethonuploader.domain.usecase.UploadServiceController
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
    val recentRoots: List<ScanRoot> = emptyList(),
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
    val defaultChannelTitle: String? = null,
    val deleteSourceAfterUpload: Boolean = false,
    val availableChannels: List<TargetChannel> = emptyList(),
    val isLoadingChannels: Boolean = false,
    val isImportingSharedVideos: Boolean = false,
    val sharedImportMessage: String? = null,
)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val uploadRepository: UploadRepository,
    private val authRepository: AuthRepository,
    settingsRepository: SettingsRepository,
    private val scanFolderUseCase: ScanFolderUseCase,
    private val dryRunUseCase: DryRunUseCase,
    private val uploadServiceController: UploadServiceController,
    private val importSharedVideosUseCase: ImportSharedVideosUseCase,
) : ViewModel() {

    private val queryFlow = MutableStateFlow("")
    private val scanningFlow = MutableStateFlow(false)
    private val deletingFlow = MutableStateFlow(false)
    private val lastSummaryFlow = MutableStateFlow<ScanSummary?>(null)
    private val deleteMessageFlow = MutableStateFlow<String?>(null)
    private val dryRunFlow = MutableStateFlow<DryRunReport?>(null)
    private val errorFlow = MutableStateFlow<String?>(null)
    private val availableChannelsFlow = MutableStateFlow<List<TargetChannel>>(emptyList())
    private val loadingChannelsFlow = MutableStateFlow(false)
    private val shareImportState = MutableStateFlow(false to null as String?)
    private var lastHandledShareRequestId: Long? = null

    private val baseUiState: StateFlow<LibraryUiState> = combine(
        uploadRepository.scanRoots,
        uploadRepository.activeRootItems,
        queryFlow,
        combine(scanningFlow, deletingFlow, loadingChannelsFlow) { s, d, c -> Triple(s, d, c) },
        combine(
            lastSummaryFlow,
            deleteMessageFlow,
            dryRunFlow,
            errorFlow,
        ) { s, del, d, e -> Quad(s, del, d, e) },
        combine(settingsRepository.settingsFlow, availableChannelsFlow) { st, ch -> st to ch },
    ) { arr ->
        @Suppress("UNCHECKED_CAST")
        val roots = arr[0] as List<ScanRoot>
        @Suppress("UNCHECKED_CAST")
        val items = arr[1] as List<UploadItem>
        val query = arr[2] as String
        @Suppress("UNCHECKED_CAST")
        val flags = arr[3] as Triple<Boolean, Boolean, Boolean>
        @Suppress("UNCHECKED_CAST")
        val extra = arr[4] as Quad<ScanSummary?, String?, DryRunReport?, String?>
        @Suppress("UNCHECKED_CAST")
        val settingsAndChannels = arr[5] as Pair<com.suraj.telethonuploader.domain.model.UploadSettings, List<TargetChannel>>

        val filtered = if (query.isBlank()) {
            items
        } else {
            val q = query.trim().lowercase()
            items.filter { it.fileName.lowercase().contains(q) || it.relativePath.lowercase().contains(q) }
        }
        val deletable = items.filter {
            it.status == UploadStatus.UPLOADED &&
                (it.telegramMessageId ?: 0L) > 0L &&
                !it.sourceMissing &&
                !it.treeUri.startsWith("shared://")
        }
        LibraryUiState(
            activeRoot = roots.firstOrNull { it.isActive } ?: roots.firstOrNull(),
            recentRoots = roots,
            videos = filtered,
            searchQuery = query,
            isScanning = flags.first,
            isDeletingUploaded = flags.second,
            isLoadingChannels = flags.third,
            deletableUploadedCount = deletable.size,
            deletableUploadedBytes = deletable.sumOf { it.sizeBytes },
            lastScanSummary = extra.first,
            deleteStatusMessage = extra.second,
            dryRunReport = extra.third,
            errorMessage = extra.fourth,
            defaultChannelTitle = settingsAndChannels.first.selectedChannelTitle,
            deleteSourceAfterUpload = settingsAndChannels.first.deleteSourceAfterUpload,
            availableChannels = settingsAndChannels.second,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(),
    )

    val uiState: StateFlow<LibraryUiState> = combine(baseUiState, shareImportState) { base, share ->
        base.copy(isImportingSharedVideos = share.first, sharedImportMessage = share.second)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LibraryUiState(),
    )

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun onSearchQueryChanged(query: String) {
        queryFlow.value = query
    }

    fun importSharedVideos(requestId: Long, uriStrings: List<String>) {
        if (lastHandledShareRequestId == requestId) return
        lastHandledShareRequestId = requestId
        viewModelScope.launch {
            shareImportState.value = true to "Importing shared videos into a private app folder…"
            runCatching { importSharedVideosUseCase(uriStrings) }
                .onSuccess { result ->
                    val message = when {
                        result.importedCount > 0 && result.rejectedCount > 0 ->
                            "${result.importedCount} video(s) added. ${result.rejectedCount} item(s) skipped. ${result.errors.firstOrNull().orEmpty()}".trim()
                        result.importedCount > 0 ->
                            "${result.importedCount} video(s) added to the queue. The originals remain in their source app."
                        else -> result.errors.firstOrNull() ?: "No supported videos were shared."
                    }
                    shareImportState.value = false to message
                }
                .onFailure { error ->
                    shareImportState.value = false to (error.message ?: "Could not import the shared videos.")
                }
        }
    }

    fun setItemIncluded(itemId: Long, included: Boolean) {
        viewModelScope.launch {
            uploadRepository.setItemSkipped(itemId, skipped = !included)
        }
    }

    fun includeAllPending() {
        viewModelScope.launch {
            uiState.value.videos.filter { it.status == UploadStatus.PENDING && it.isSkipped }
                .forEach { uploadRepository.setItemSkipped(it.id, skipped = false) }
        }
    }

    fun clearPendingSelection() {
        viewModelScope.launch {
            uiState.value.videos.filter { it.status == UploadStatus.PENDING && !it.isSkipped }
                .forEach { uploadRepository.setItemSkipped(it.id, skipped = true) }
        }
    }

    fun startSelectedUploads() {
        uploadServiceController.startUpload(includeFailed = false)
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

    fun switchFolder(treeUri: String) {
        viewModelScope.launch {
            scanningFlow.value = true
            errorFlow.value = null
            runCatching { uploadRepository.switchActiveFolder(treeUri) }
                .onSuccess { lastSummaryFlow.value = it }
                .onFailure { errorFlow.value = it.message ?: "Failed switching folder" }
            scanningFlow.value = false
        }
    }

    fun loadChannelsForPicker() {
        viewModelScope.launch {
            loadingChannelsFlow.value = true
            runCatching { authRepository.listWritableChannels() }
                .onSuccess { availableChannelsFlow.value = it }
                .onFailure { errorFlow.value = it.message ?: "Unable to load Telegram channels" }
            loadingChannelsFlow.value = false
        }
    }

    fun setActiveFolderChannel(channel: TargetChannel?) {
        val activeUri = uiState.value.activeRoot?.treeUri ?: return
        viewModelScope.launch {
            uploadRepository.setFolderTargetChannel(activeUri, channel)
        }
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
