package com.suraj.telethonuploader.domain.upload

import com.suraj.telethonuploader.domain.model.ChannelPermissionStatus
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.TelegramAccount
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import com.suraj.telethonuploader.domain.model.TelegramLimits
import com.suraj.telethonuploader.domain.model.UploadItem
import kotlinx.coroutines.flow.StateFlow

data class VideoDimensions(
    val durationSeconds: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val thumbnailPath: String? = null,
    val thumbnailWidth: Int = 0,
    val thumbnailHeight: Int = 0,
)

data class DiscoveredSafVideo(
    val treeUri: String,
    val documentUri: String,
    val relativePath: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

data class StagedMediaResult(
    val stagedFilePath: String,
    val sizeBytes: Long,
    val contentHash: String,
    val durationSeconds: Int,
    val width: Int,
    val height: Int,
    val reusedExisting: Boolean,
    val thumbnailPath: String? = null,
    val thumbnailWidth: Int = 0,
    val thumbnailHeight: Int = 0,
)

data class TelegramSendResult(
    val messageId: Long,
    val captionSent: String,
)

data class ChannelHistoryMatch(
    val messageId: Long,
    val captionText: String,
    val dateEpochSec: Int,
)

data class StartupRecoverySummary(
    val resetDownloadingIds: List<Long>,
    val ambiguousUploadingIds: List<Long>,
    val orphanedStagedPaths: List<String>,
)

interface MediaStageGateway {
    suspend fun stageVideoCopy(
        item: UploadItem,
        onCopyProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): StagedMediaResult

    suspend fun isStagedCopyIntact(stagedFilePath: String?, expectedSizeBytes: Long): Boolean

    suspend fun computeContentHash(stagedFilePath: String): String

    suspend fun readVideoMetadata(stagedFilePath: String): VideoDimensions

    suspend fun deleteStagedFileAndJobDir(stagedFilePath: String?, jobId: Long): Boolean

    suspend fun deleteOrphanPath(path: String): Boolean

    suspend fun enforceStagingCapAndSweepOrphans(
        protectedJobIds: Set<Long>,
        maxStagingCapBytes: Long,
    )

    suspend fun deleteSourceDocument(documentUri: String): Boolean = false

    suspend fun cleanupImportedSourceCopy(documentUri: String): Boolean = true

    fun isImportedSourceCopy(documentUri: String): Boolean = false
}

interface TelegramGateway {
    val authState: StateFlow<TelegramAuthState>

    suspend fun initializeIfConfigured()

    suspend fun saveCredentialsAndInit(credentials: TelegramCredentials)

    suspend fun submitPhoneNumber(phone: String)

    suspend fun submitOtpCode(code: String)

    suspend fun submit2FaPassword(password: String)

    suspend fun logout()

    suspend fun getCurrentAccount(refresh: Boolean = false): TelegramAccount?

    suspend fun listWritableChannels(): List<TargetChannel>

    suspend fun resolveChannel(query: String): TargetChannel

    suspend fun checkChannelPermission(chatId: Long): ChannelPermissionStatus

    suspend fun findMessageByMarker(
        chatId: Long,
        marker: String,
        limit: Int = TelegramLimits.HISTORY_SCAN_LIMIT,
    ): ChannelHistoryMatch?

    suspend fun sendVideo(
        chatId: Long,
        stagedFilePath: String,
        caption: String,
        durationSeconds: Int,
        width: Int,
        height: Int,
        onUploadProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        thumbnailPath: String? = null,
        thumbnailWidth: Int = 0,
        thumbnailHeight: Int = 0,
    ): TelegramSendResult
}

interface UploadStoreGateway {
    suspend fun getById(id: Long): UploadItem?

    suspend fun listRunCandidates(includeFailed: Boolean): List<UploadItem>

    suspend fun getActiveScanRoot(): com.suraj.telethonuploader.domain.model.ScanRoot? = null

    suspend fun findUploadedByContentHash(contentHash: String): UploadItem?

    suspend fun listProtectedJobIds(): Set<Long>

    suspend fun transitionToDownloading(id: Long): UploadItem

    suspend fun updateStagedMetadata(id: Long, stagedFilePath: String, contentHash: String)

    suspend fun transitionDownloadingToUploading(
        id: Long,
        stagedFilePath: String,
        contentHash: String,
        channelId: Long,
        channelLabel: String?,
    ): UploadItem

    suspend fun transitionDownloadingBackToPending(id: Long, reason: String?): UploadItem

    suspend fun commitUploadedBeforeCleanup(
        id: Long,
        messageId: Long,
        channelId: Long,
        channelLabel: String?,
        captionSent: String?,
        contentHash: String?,
    ): UploadItem

    suspend fun markTempCleaned(id: Long)

    suspend fun markSourceMissing(id: Long) = Unit

    suspend fun markAmbiguous(
        id: Long,
        errorCode: String,
        errorMessage: String,
        channelId: Long?,
        channelLabel: String?,
    ): UploadItem

    suspend fun markFailed(
        id: Long,
        errorCode: String,
        errorMessage: String,
        incrementRetry: Boolean,
        nextRetryAtMs: Long? = null,
    ): UploadItem

    suspend fun confirmSafeRequeueFromAmbiguous(id: Long, reason: String): UploadItem

    suspend fun markUploadedManuallyFromAmbiguous(
        id: Long,
        messageId: Long,
        channelId: Long?,
        channelLabel: String?,
    ): UploadItem

    suspend fun resetInterruptedOnStartup(): StartupRecoverySummary

    suspend fun recordActivity(itemId: Long?, eventType: String, message: String)
}
