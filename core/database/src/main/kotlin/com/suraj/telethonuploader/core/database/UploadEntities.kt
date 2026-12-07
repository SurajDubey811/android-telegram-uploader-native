package com.suraj.telethonuploader.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import com.suraj.telethonuploader.domain.model.ScanRoot
import com.suraj.telethonuploader.domain.model.UploadActivityEvent
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus

class UploadStatusConverters {
    @TypeConverter
    fun fromStatus(status: UploadStatus): String = status.name

    @TypeConverter
    fun toStatus(value: String): UploadStatus = UploadStatus.valueOf(value)
}

@Entity(
    tableName = "upload_items",
    indices = [
        Index(value = ["metadata_fingerprint"], unique = true),
        Index(value = ["status"]),
        Index(value = ["content_hash"]),
        Index(value = ["upload_marker"]),
        Index(value = ["tree_uri", "relative_path"]),
    ],
)
data class UploadItemEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "tree_uri")
    val treeUri: String,
    @ColumnInfo(name = "document_uri")
    val documentUri: String,
    @ColumnInfo(name = "relative_path")
    val relativePath: String,
    @ColumnInfo(name = "file_name")
    val fileName: String,
    @ColumnInfo(name = "mime_type")
    val mimeType: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    @ColumnInfo(name = "last_modified_ms")
    val lastModifiedMs: Long,
    @ColumnInfo(name = "metadata_fingerprint")
    val metadataFingerprint: String,
    @ColumnInfo(name = "content_hash")
    val contentHash: String? = null,
    @ColumnInfo(name = "upload_marker")
    val uploadMarker: String,
    @ColumnInfo(name = "status")
    val status: UploadStatus = UploadStatus.PENDING,
    @ColumnInfo(name = "staged_file_path")
    val stagedFilePath: String? = null,
    @ColumnInfo(name = "temp_cleaned")
    val tempCleaned: Boolean = false,
    @ColumnInfo(name = "retry_count")
    val retryCount: Int = 0,
    @ColumnInfo(name = "next_retry_at_ms")
    val nextRetryAtMs: Long? = null,
    @ColumnInfo(name = "target_channel_id")
    val targetChannelId: Long? = null,
    @ColumnInfo(name = "target_channel_label")
    val targetChannelLabel: String? = null,
    @ColumnInfo(name = "telegram_message_id")
    val telegramMessageId: Long? = null,
    @ColumnInfo(name = "caption_sent")
    val captionSent: String? = null,
    @ColumnInfo(name = "last_error_code")
    val lastErrorCode: String? = null,
    @ColumnInfo(name = "last_error_message")
    val lastErrorMessage: String? = null,
    @ColumnInfo(name = "source_missing")
    val sourceMissing: Boolean = false,
    @ColumnInfo(name = "is_skipped")
    val isSkipped: Boolean = false,
    @ColumnInfo(name = "priority_order")
    val priorityOrder: Long = 0L,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
    @ColumnInfo(name = "uploaded_at_ms")
    val uploadedAtMs: Long? = null,
)

@Entity(
    tableName = "upload_activity_events",
    indices = [
        Index(value = ["upload_item_id"]),
        Index(value = ["created_at_ms"]),
    ],
)
data class UploadActivityEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "upload_item_id")
    val uploadItemId: Long? = null,
    @ColumnInfo(name = "event_type")
    val eventType: String,
    @ColumnInfo(name = "message")
    val message: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

@Entity(tableName = "scan_roots")
data class ScanRootEntity(
    @PrimaryKey
    @ColumnInfo(name = "tree_uri")
    val treeUri: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "last_scanned_at_ms")
    val lastScannedAtMs: Long? = null,
    @ColumnInfo(name = "last_file_count")
    val lastFileCount: Int = 0,
    @ColumnInfo(name = "is_active")
    val isActive: Boolean = true,
    @ColumnInfo(name = "target_channel_id")
    val targetChannelId: Long? = null,
    @ColumnInfo(name = "target_channel_label")
    val targetChannelLabel: String? = null,
)

data class QueueSummaryTuple(
    val totalDiscovered: Int = 0,
    val uploadedCount: Int = 0,
    val pendingCount: Int = 0,
    val downloadingCount: Int = 0,
    val uploadingCount: Int = 0,
    val failedCount: Int = 0,
    val ambiguousCount: Int = 0,
    val totalBytesDiscovered: Long = 0L,
    val totalBytesUploaded: Long = 0L,
)

fun UploadItemEntity.toDomain(): UploadItem = UploadItem(
    id = id,
    treeUri = treeUri,
    documentUri = documentUri,
    relativePath = relativePath,
    fileName = fileName,
    mimeType = mimeType,
    sizeBytes = sizeBytes,
    lastModifiedMs = lastModifiedMs,
    metadataFingerprint = metadataFingerprint,
    contentHash = contentHash,
    uploadMarker = uploadMarker,
    status = status,
    stagedFilePath = stagedFilePath,
    tempCleaned = tempCleaned,
    retryCount = retryCount,
    nextRetryAtMs = nextRetryAtMs,
    targetChannelId = targetChannelId,
    targetChannelLabel = targetChannelLabel,
    telegramMessageId = telegramMessageId,
    captionSent = captionSent,
    lastErrorCode = lastErrorCode,
    lastErrorMessage = lastErrorMessage,
    sourceMissing = sourceMissing,
    isSkipped = isSkipped,
    priorityOrder = priorityOrder,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
    uploadedAtMs = uploadedAtMs,
)

fun UploadItem.toEntity(): UploadItemEntity = UploadItemEntity(
    id = id,
    treeUri = treeUri,
    documentUri = documentUri,
    relativePath = relativePath,
    fileName = fileName,
    mimeType = mimeType,
    sizeBytes = sizeBytes,
    lastModifiedMs = lastModifiedMs,
    metadataFingerprint = metadataFingerprint,
    contentHash = contentHash,
    uploadMarker = uploadMarker,
    status = status,
    stagedFilePath = stagedFilePath,
    tempCleaned = tempCleaned,
    retryCount = retryCount,
    nextRetryAtMs = nextRetryAtMs,
    targetChannelId = targetChannelId,
    targetChannelLabel = targetChannelLabel,
    telegramMessageId = telegramMessageId,
    captionSent = captionSent,
    lastErrorCode = lastErrorCode,
    lastErrorMessage = lastErrorMessage,
    sourceMissing = sourceMissing,
    isSkipped = isSkipped,
    priorityOrder = priorityOrder,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
    uploadedAtMs = uploadedAtMs,
)

fun UploadActivityEntity.toDomain(): UploadActivityEvent = UploadActivityEvent(
    id = id,
    uploadItemId = uploadItemId,
    eventType = eventType,
    message = message,
    createdAtMs = createdAtMs,
)

fun ScanRootEntity.toDomain(): ScanRoot = ScanRoot(
    treeUri = treeUri,
    displayName = displayName,
    lastScannedAtMs = lastScannedAtMs,
    lastFileCount = lastFileCount,
    isActive = isActive,
    targetChannelId = targetChannelId,
    targetChannelLabel = targetChannelLabel,
)

fun QueueSummaryTuple.toDomain() = com.suraj.telethonuploader.domain.model.QueueSummary(
    totalDiscovered = totalDiscovered,
    uploadedCount = uploadedCount,
    pendingCount = pendingCount,
    downloadingCount = downloadingCount,
    uploadingCount = uploadingCount,
    failedCount = failedCount,
    ambiguousCount = ambiguousCount,
    totalBytesDiscovered = totalBytesDiscovered,
    totalBytesUploaded = totalBytesUploaded,
)
