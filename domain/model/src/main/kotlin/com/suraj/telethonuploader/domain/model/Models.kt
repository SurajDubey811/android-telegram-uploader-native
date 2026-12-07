package com.suraj.telethonuploader.domain.model

data class UploadItem(
    val id: Long = 0L,
    val treeUri: String,
    val documentUri: String,
    val relativePath: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val metadataFingerprint: String,
    val contentHash: String? = null,
    val uploadMarker: String,
    val status: UploadStatus = UploadStatus.PENDING,
    val stagedFilePath: String? = null,
    val tempCleaned: Boolean = false,
    val retryCount: Int = 0,
    val nextRetryAtMs: Long? = null,
    val targetChannelId: Long? = null,
    val targetChannelLabel: String? = null,
    val telegramMessageId: Long? = null,
    val captionSent: String? = null,
    val lastErrorCode: String? = null,
    val lastErrorMessage: String? = null,
    val sourceMissing: Boolean = false,
    val isSkipped: Boolean = false,
    val priorityOrder: Long = 0L,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val uploadedAtMs: Long? = null,
)

data class UploadActivityEvent(
    val id: Long = 0L,
    val uploadItemId: Long? = null,
    val eventType: String,
    val message: String,
    val createdAtMs: Long,
)

data class ScanRoot(
    val treeUri: String,
    val displayName: String,
    val lastScannedAtMs: Long?,
    val lastFileCount: Int,
    val isActive: Boolean,
    val targetChannelId: Long? = null,
    val targetChannelLabel: String? = null,
)

data class QueueSummary(
    val totalDiscovered: Int = 0,
    val uploadedCount: Int = 0,
    val pendingCount: Int = 0,
    val downloadingCount: Int = 0,
    val uploadingCount: Int = 0,
    val failedCount: Int = 0,
    val ambiguousCount: Int = 0,
    val totalBytesDiscovered: Long = 0L,
    val totalBytesUploaded: Long = 0L,
) {
    val overallProgressFraction: Float
        get() = if (totalBytesDiscovered <= 0L) {
            if (totalDiscovered > 0) uploadedCount.toFloat() / totalDiscovered.toFloat() else 0f
        } else {
            (totalBytesUploaded.toDouble() / totalBytesDiscovered.toDouble()).toFloat().coerceIn(0f, 1f)
        }
}

data class ScanSummary(
    val treeUri: String,
    val totalFound: Int,
    val newlyAdded: Int,
    val alreadyUploaded: Int,
    val modifiedOrRequeued: Int,
    val missingMarked: Int,
    val totalBytes: Long,
)

data class DryRunEntry(
    val itemId: Long,
    val fileName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val disposition: DryRunDisposition,
    val reason: String,
)

enum class DryRunDisposition {
    WOULD_UPLOAD,
    ALREADY_UPLOADED,
    OVERSIZED,
    NEEDS_RECOVERY,
    SOURCE_MISSING,
}

data class DryRunReport(
    val entries: List<DryRunEntry>,
    val maxAllowedBytes: Long,
) {
    val wouldUploadCount: Int get() = entries.count { it.disposition == DryRunDisposition.WOULD_UPLOAD }
    val alreadyUploadedCount: Int get() = entries.count { it.disposition == DryRunDisposition.ALREADY_UPLOADED }
    val oversizedCount: Int get() = entries.count { it.disposition == DryRunDisposition.OVERSIZED }
    val needsRecoveryCount: Int get() = entries.count { it.disposition == DryRunDisposition.NEEDS_RECOVERY }
    val wouldUploadBytes: Long get() = entries.filter { it.disposition == DryRunDisposition.WOULD_UPLOAD }.sumOf { it.sizeBytes }
}

data class TelegramCredentials(
    val apiId: Int,
    val apiHash: String,
) {
    val isValid: Boolean
        get() = apiId > 0 && apiHash.isNotBlank() && apiHash.length >= 16
}

data class TelegramAccount(
    val userId: Long,
    val displayName: String,
    val username: String?,
    val maskedPhone: String,
    val isPremium: Boolean,
)

sealed interface TelegramAuthState {
    data object Unconfigured : TelegramAuthState
    data object Initializing : TelegramAuthState
    data object WaitPhoneNumber : TelegramAuthState
    data class WaitCode(val codeLength: Int? = null, val deliveryType: String? = null) : TelegramAuthState
    data class WaitPassword(val hint: String = "", val recoveryPattern: String? = null) : TelegramAuthState
    data class Ready(val account: TelegramAccount) : TelegramAuthState
    data object LoggingOut : TelegramAuthState
    data object Closed : TelegramAuthState
    data class Error(val message: String, val recoverable: Boolean = true) : TelegramAuthState
}

data class TargetChannel(
    val chatId: Long,
    val title: String,
    val username: String?,
    val isChannel: Boolean,
    val isSupergroup: Boolean,
)

data class ChannelPermissionStatus(
    val canPost: Boolean,
    val isCreator: Boolean,
    val isAdmin: Boolean,
    val summary: String,
)

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

enum class QueueSortOrder(val label: String) {
    DEFAULT_OLDEST_FIRST("Oldest First"),
    NEWEST_FIRST("Newest First"),
    NAME_ASC("Name A–Z"),
    SIZE_ASC("Smallest First"),
    SIZE_DESC("Largest First"),
}

enum class CaptionStyle(val label: String) {
    FILENAME_AND_MARKER("Filename + Marker"),
    FILENAME_SUBFOLDER_TAGS("Filename + Folder #Tags"),
    MARKER_ONLY("Marker Only"),
}

data class UploadSettings(
    val maxRetries: Int = 5,
    val baseRetryDelayMs: Long = 2_000L,
    val maxRetryDelayMs: Long = 120_000L,
    val wifiOnly: Boolean = false,
    val requireCharging: Boolean = false,
    val autoResumeOnNetworkRecovery: Boolean = false,
    val deduplicateByContentHash: Boolean = true,
    val forcePremiumOverride: Boolean? = null,
    val maxStagingCapBytes: Long = 4L * 1024L * 1024L * 1024L,
    val selectedChannelQuery: String = "",
    val selectedChannelId: Long? = null,
    val selectedChannelTitle: String? = null,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val floodWaitMaxSeconds: Long = 3_600L,
    val deleteSourceAfterUpload: Boolean = false,
    val queueSortOrder: QueueSortOrder = QueueSortOrder.DEFAULT_OLDEST_FIRST,
    val captionStyle: CaptionStyle = CaptionStyle.FILENAME_AND_MARKER,
)

data class SourceDeleteSummary(
    val deletedCount: Int = 0,
    val freedBytes: Long = 0L,
    val alreadyMissingCount: Int = 0,
    val permissionDeniedCount: Int = 0,
    val failedCount: Int = 0,
)

data class PhoneStorageStatus(
    val totalDeviceBytes: Long = 0L,
    val availableDeviceBytes: Long = 0L,
    val stagingUsedBytes: Long = 0L,
    val tdlibCacheBytes: Long = 0L,
    val reclaimableUploadedCount: Int = 0,
    val reclaimableUploadedBytes: Long = 0L,
) {
    val usedDeviceBytes: Long
        get() = (totalDeviceBytes - availableDeviceBytes).coerceAtLeast(0L)

    val usedFraction: Float
        get() = if (totalDeviceBytes <= 0L) 0f else (usedDeviceBytes.toDouble() / totalDeviceBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}

enum class EnginePhase {
    IDLE,
    CHECKING_PREREQUISITES,
    STAGING,
    UPLOADING,
    WAITING_RETRY_OR_FLOOD,
    PAUSING_AFTER_CURRENT,
    PAUSED,
    STOPPING,
    COMPLETED,
    FAILED,
}

data class UploadProgressSnapshot(
    val isRunning: Boolean = false,
    val phase: EnginePhase = EnginePhase.IDLE,
    val currentItemId: Long? = null,
    val currentFileName: String? = null,
    val currentRelativePath: String? = null,
    val currentBytesTransferred: Long = 0L,
    val currentTotalBytes: Long = 0L,
    val currentSpeedBytesPerSec: Double = 0.0,
    val etaSeconds: Long? = null,
    val retryAttempt: Int = 0,
    val maxRetries: Int = 5,
    val floodWaitRemainingSeconds: Long = 0L,
    val processedInRun: Int = 0,
    val totalInRun: Int = 0,
    val statusMessage: String = "Idle",
    val lastError: String? = null,
    val nextStagingFileName: String? = null,
    val nextStagingBytes: Long = 0L,
    val nextStagingTotalBytes: Long = 0L,
    val remainingQueueBytes: Long = 0L,
    val totalQueueEtaSeconds: Long? = null,
) {
    val currentFraction: Float
        get() = if (currentTotalBytes <= 0L) 0f else (currentBytesTransferred.toDouble() / currentTotalBytes.toDouble()).toFloat().coerceIn(0f, 1f)

    val nextStagingFraction: Float
        get() = if (nextStagingTotalBytes <= 0L) 0f else (nextStagingBytes.toDouble() / nextStagingTotalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}

enum class ReconciliationDecision {
    MARK_UPLOADED_MANUAL,
    CONFIRMED_MISSING_REQUEUE,
}

sealed interface ReconciliationOutcome {
    data class MatchedOnTelegram(val messageId: Long) : ReconciliationOutcome
    data object ConfirmedMissingFromChannel : ReconciliationOutcome
    data class ChannelCheckFailed(val error: String) : ReconciliationOutcome
    data class UpdatedManually(val newStatus: UploadStatus) : ReconciliationOutcome
}
