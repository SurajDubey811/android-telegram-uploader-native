package com.suraj.telethonuploader.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.suraj.telethonuploader.domain.model.TransitionReason
import com.suraj.telethonuploader.domain.model.UploadStateMachine
import com.suraj.telethonuploader.domain.model.UploadStatus
import kotlinx.coroutines.flow.Flow

data class StartupRecoveryReport(
    val resetDownloadingIds: List<Long>,
    val ambiguousUploadingIds: List<Long>,
    val orphanedStagedPaths: List<String>,
)

@Dao
interface UploadDao {
    @Query(
        """
        SELECT
            COUNT(*) AS totalDiscovered,
            COALESCE(SUM(CASE WHEN status = 'UPLOADED' THEN 1 ELSE 0 END), 0) AS uploadedCount,
            COALESCE(SUM(CASE WHEN status = 'PENDING' AND is_skipped = 0 THEN 1 ELSE 0 END), 0) AS pendingCount,
            COALESCE(SUM(CASE WHEN status = 'DOWNLOADING' THEN 1 ELSE 0 END), 0) AS downloadingCount,
            COALESCE(SUM(CASE WHEN status = 'UPLOADING' THEN 1 ELSE 0 END), 0) AS uploadingCount,
            COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failedCount,
            COALESCE(SUM(CASE WHEN status = 'AMBIGUOUS' THEN 1 ELSE 0 END), 0) AS ambiguousCount,
            COALESCE(SUM(size_bytes), 0) AS totalBytesDiscovered,
            COALESCE(SUM(CASE WHEN status = 'UPLOADED' THEN size_bytes ELSE 0 END), 0) AS totalBytesUploaded
        FROM upload_items
        WHERE (
            NOT EXISTS (SELECT 1 FROM scan_roots WHERE is_active = 1)
            OR tree_uri IN (SELECT tree_uri FROM scan_roots WHERE is_active = 1)
        )
        """
    )
    fun observeQueueSummary(): Flow<QueueSummaryTuple>

    @Query("SELECT * FROM upload_items ORDER BY created_at_ms ASC, relative_path ASC")
    fun observeAllItems(): Flow<List<UploadItemEntity>>

    @Query(
        """
        SELECT * FROM upload_items
        WHERE (
            NOT EXISTS (SELECT 1 FROM scan_roots WHERE is_active = 1)
            OR tree_uri IN (SELECT tree_uri FROM scan_roots WHERE is_active = 1)
        )
        ORDER BY created_at_ms ASC, relative_path ASC
        """
    )
    fun observeActiveRootItems(): Flow<List<UploadItemEntity>>

    @Query("SELECT * FROM upload_items WHERE status IN (:statuses) ORDER BY updated_at_ms DESC, id DESC")
    fun observeByStatuses(statuses: List<UploadStatus>): Flow<List<UploadItemEntity>>

    @Query("SELECT * FROM upload_activity_events ORDER BY id DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 50): Flow<List<UploadActivityEntity>>

    @Query("SELECT * FROM scan_roots ORDER BY last_scanned_at_ms DESC")
    fun observeScanRoots(): Flow<List<ScanRootEntity>>

    @Query("SELECT * FROM upload_items WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): UploadItemEntity?

    @Query("SELECT * FROM upload_items WHERE metadata_fingerprint = :fingerprint LIMIT 1")
    suspend fun findByFingerprint(fingerprint: String): UploadItemEntity?

    @Query(
        "SELECT * FROM upload_items WHERE tree_uri = :treeUri AND relative_path = :relativePath ORDER BY id DESC LIMIT 1"
    )
    suspend fun findByTreeAndPath(treeUri: String, relativePath: String): UploadItemEntity?

    @Query(
        "SELECT * FROM upload_items WHERE content_hash = :contentHash AND status = 'UPLOADED' LIMIT 1"
    )
    suspend fun findUploadedByContentHash(contentHash: String): UploadItemEntity?

    @Query(
        """
        SELECT * FROM upload_items
        WHERE status IN (:statuses) AND source_missing = 0
        ORDER BY
            CASE WHEN status = 'AMBIGUOUS' THEN 0 ELSE 1 END,
            created_at_ms ASC,
            id ASC
        """
    )
    suspend fun listQueueCandidates(statuses: List<UploadStatus>): List<UploadItemEntity>

    @Query(
        """
        SELECT * FROM upload_items
        WHERE status IN (:statuses)
          AND source_missing = 0
          AND is_skipped = 0
          AND (
              NOT EXISTS (SELECT 1 FROM scan_roots WHERE is_active = 1)
              OR tree_uri IN (SELECT tree_uri FROM scan_roots WHERE is_active = 1)
          )
        ORDER BY
            CASE WHEN status = 'AMBIGUOUS' THEN 0 ELSE 1 END,
            priority_order DESC,
            created_at_ms ASC,
            id ASC
        """
    )
    suspend fun listActiveQueueCandidates(statuses: List<UploadStatus>): List<UploadItemEntity>

    @Query(
        """
        SELECT * FROM upload_items
        WHERE status = :status
          AND (
              NOT EXISTS (SELECT 1 FROM scan_roots WHERE is_active = 1)
              OR tree_uri IN (SELECT tree_uri FROM scan_roots WHERE is_active = 1)
          )
        """
    )
    suspend fun listActiveByStatus(status: UploadStatus): List<UploadItemEntity>

    @Query("SELECT * FROM upload_items WHERE status = 'UPLOADED' AND temp_cleaned = 0 AND staged_file_path IS NOT NULL")
    suspend fun listUploadedWithUncleanedTemp(): List<UploadItemEntity>

    @Query(
        """
        SELECT * FROM upload_items
        WHERE status = 'UPLOADED'
          AND telegram_message_id IS NOT NULL
          AND telegram_message_id > 0
          AND source_missing = 0
        ORDER BY uploaded_at_ms ASC, id ASC
        """
    )
    suspend fun listUploadedWithSourceOnDevice(): List<UploadItemEntity>

    @Query(
        """
        SELECT * FROM upload_items
        WHERE status = 'UPLOADED'
          AND telegram_message_id IS NOT NULL
          AND telegram_message_id > 0
          AND source_missing = 0
          AND (
              NOT EXISTS (SELECT 1 FROM scan_roots WHERE is_active = 1)
              OR tree_uri IN (SELECT tree_uri FROM scan_roots WHERE is_active = 1)
          )
        ORDER BY uploaded_at_ms ASC, id ASC
        """
    )
    suspend fun listActiveUploadedWithSourceOnDevice(): List<UploadItemEntity>

    @Query("SELECT * FROM upload_items WHERE status = :status")
    suspend fun listByStatus(status: UploadStatus): List<UploadItemEntity>

    @Query("SELECT * FROM upload_items WHERE tree_uri = :treeUri")
    suspend fun listByTreeUri(treeUri: String): List<UploadItemEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertItem(entity: UploadItemEntity): Long

    @Update
    suspend fun updateItem(entity: UploadItemEntity)

    @Insert
    suspend fun insertEvent(event: UploadActivityEntity): Long

    @Query("DELETE FROM upload_activity_events WHERE id NOT IN (SELECT id FROM upload_activity_events ORDER BY id DESC LIMIT :keepCount)")
    suspend fun trimOldEvents(keepCount: Int = 500)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertScanRoot(root: ScanRootEntity)

    @Query("UPDATE scan_roots SET is_active = 0 WHERE tree_uri != :activeTreeUri")
    suspend fun deactivateOtherScanRoots(activeTreeUri: String)

    @Query("UPDATE scan_roots SET is_active = 1 WHERE tree_uri = :treeUri")
    suspend fun setScanRootActive(treeUri: String)

    @Query("SELECT * FROM scan_roots WHERE is_active = 1 LIMIT 1")
    suspend fun getActiveScanRoot(): ScanRootEntity?

    @Query("SELECT * FROM scan_roots WHERE tree_uri = :treeUri LIMIT 1")
    suspend fun getScanRoot(treeUri: String): ScanRootEntity?

    @Query("UPDATE scan_roots SET target_channel_id = :channelId, target_channel_label = :channelLabel WHERE tree_uri = :treeUri")
    suspend fun updateScanRootChannel(treeUri: String, channelId: Long?, channelLabel: String?)

    @Transaction
    suspend fun activateScanRoot(treeUri: String) {
        deactivateOtherScanRoots(treeUri)
        setScanRootActive(treeUri)
    }

    @Query("UPDATE upload_items SET is_skipped = :skipped, updated_at_ms = :nowMs WHERE id = :id")
    suspend fun setSkipped(id: Long, skipped: Boolean, nowMs: Long)

    @Query("UPDATE upload_items SET priority_order = :priorityOrder, is_skipped = 0, updated_at_ms = :nowMs WHERE id = :id")
    suspend fun prioritizeItem(id: Long, priorityOrder: Long, nowMs: Long)

    @Query("SELECT COALESCE(MAX(priority_order), 0) FROM upload_items")
    suspend fun maxPriorityOrder(): Long

    @Query("UPDATE upload_items SET source_missing = :missing, updated_at_ms = :nowMs WHERE id = :id")
    suspend fun setSourceMissing(id: Long, missing: Boolean, nowMs: Long)

    @Transaction
    suspend fun logEventBounded(
        uploadItemId: Long?,
        eventType: String,
        message: String,
        createdAtMs: Long,
    ) {
        insertEvent(
            UploadActivityEntity(
                uploadItemId = uploadItemId,
                eventType = eventType,
                message = message,
                createdAtMs = createdAtMs,
            )
        )
        trimOldEvents(500)
    }

    /**
     * Inserts newly discovered video or refreshes metadata for an existing entry cleanly:
     * - Exact same fingerprint: refreshes URI/missing status while preserving UPLOADED/AMBIGUOUS/FAILED state.
     * - Different fingerprint at same path: preserves historical UPLOADED rows and inserts/updates a PENDING row for the changed content.
     */
    @Transaction
    suspend fun upsertDiscoveredVideo(
        treeUri: String,
        documentUri: String,
        relativePath: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        lastModifiedMs: Long,
        metadataFingerprint: String,
        uploadMarker: String,
        nowMs: Long,
    ): DiscoveryUpsertResult {
        val existingByFp = findByFingerprint(metadataFingerprint)
        if (existingByFp != null) {
            updateItem(
                existingByFp.copy(
                    documentUri = documentUri,
                    fileName = fileName,
                    mimeType = mimeType,
                    sourceMissing = false,
                    updatedAtMs = nowMs,
                )
            )
            return if (existingByFp.status == UploadStatus.UPLOADED) {
                DiscoveryUpsertResult(existingByFp.id, DiscoveryDisposition.ALREADY_UPLOADED)
            } else {
                DiscoveryUpsertResult(existingByFp.id, DiscoveryDisposition.EXISTING_ACTIVE_OR_PENDING)
            }
        }

        val samePathPrevious = findByTreeAndPath(treeUri, relativePath)
        val insertedId = insertItem(
            UploadItemEntity(
                treeUri = treeUri,
                documentUri = documentUri,
                relativePath = relativePath,
                fileName = fileName,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                lastModifiedMs = lastModifiedMs,
                metadataFingerprint = metadataFingerprint,
                uploadMarker = uploadMarker,
                status = UploadStatus.PENDING,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            )
        )
        val disposition = if (samePathPrevious != null) {
            DiscoveryDisposition.MODIFIED_NEW_VERSION
        } else {
            DiscoveryDisposition.NEWLY_DISCOVERED
        }
        return DiscoveryUpsertResult(insertedId, disposition)
    }

    @Transaction
    suspend fun insertSharedInboxVideos(
        inboxTreeUri: String,
        displayName: String,
        entities: List<UploadItemEntity>,
        nowMs: Long,
    ): List<Long> {
        val existingRoot = getScanRoot(inboxTreeUri)
        deactivateOtherScanRoots(inboxTreeUri)
        val ids = entities.map { insertItem(it) }
        val existingCount = listByTreeUri(inboxTreeUri).size - ids.size
        upsertScanRoot(
            ScanRootEntity(
                treeUri = inboxTreeUri,
                displayName = displayName,
                lastScannedAtMs = nowMs,
                lastFileCount = existingCount.coerceAtLeast(0) + entities.size,
                isActive = true,
                targetChannelId = existingRoot?.targetChannelId,
                targetChannelLabel = existingRoot?.targetChannelLabel,
            )
        )
        return ids
    }

    @Transaction
    suspend fun transitionToDownloading(id: Long, nowMs: Long): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.DOWNLOADING)
        val updated = current.copy(
            status = UploadStatus.DOWNLOADING,
            lastErrorCode = null,
            lastErrorMessage = null,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun transitionDownloadingToUploading(
        id: Long,
        stagedFilePath: String,
        contentHash: String?,
        channelId: Long,
        channelLabel: String?,
        nowMs: Long,
    ): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.UPLOADING)
        val updated = current.copy(
            status = UploadStatus.UPLOADING,
            stagedFilePath = stagedFilePath,
            contentHash = contentHash ?: current.contentHash,
            targetChannelId = channelId,
            targetChannelLabel = channelLabel,
            tempCleaned = false,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun updateStagedMetadata(
        id: Long,
        stagedFilePath: String,
        contentHash: String?,
        nowMs: Long,
    ) {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        updateItem(
            current.copy(
                stagedFilePath = stagedFilePath,
                contentHash = contentHash ?: current.contentHash,
                tempCleaned = false,
                updatedAtMs = nowMs,
            )
        )
    }

    @Transaction
    suspend fun transitionDownloadingBackToPending(id: Long, reasonMessage: String?, nowMs: Long): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.PENDING)
        val updated = current.copy(
            status = UploadStatus.PENDING,
            stagedFilePath = null,
            tempCleaned = true,
            lastErrorCode = reasonMessage?.let { "STAGING_CANCELLED" },
            lastErrorMessage = reasonMessage,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun commitUploadedBeforeCleanup(
        id: Long,
        messageId: Long,
        channelId: Long,
        channelLabel: String?,
        captionSent: String?,
        contentHash: String?,
        uploadedAtMs: Long,
        reason: TransitionReason = TransitionReason.NORMAL,
    ): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.UPLOADED, reason)
        val updated = current.copy(
            status = UploadStatus.UPLOADED,
            telegramMessageId = messageId,
            targetChannelId = channelId,
            targetChannelLabel = channelLabel ?: current.targetChannelLabel,
            captionSent = captionSent ?: current.captionSent,
            contentHash = contentHash ?: current.contentHash,
            lastErrorCode = null,
            lastErrorMessage = null,
            nextRetryAtMs = null,
            uploadedAtMs = uploadedAtMs,
            updatedAtMs = uploadedAtMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun markTempCleaned(id: Long, nowMs: Long) {
        val current = findById(id) ?: return
        updateItem(
            current.copy(
                stagedFilePath = null,
                tempCleaned = true,
                updatedAtMs = nowMs,
            )
        )
    }

    @Transaction
    suspend fun markAmbiguous(
        id: Long,
        errorCode: String,
        errorMessage: String,
        channelId: Long?,
        channelLabel: String?,
        nowMs: Long,
    ): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.AMBIGUOUS)
        val updated = current.copy(
            status = UploadStatus.AMBIGUOUS,
            targetChannelId = channelId ?: current.targetChannelId,
            targetChannelLabel = channelLabel ?: current.targetChannelLabel,
            lastErrorCode = errorCode,
            lastErrorMessage = errorMessage,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun markFailed(
        id: Long,
        errorCode: String,
        errorMessage: String,
        incrementRetry: Boolean,
        nextRetryAtMs: Long?,
        nowMs: Long,
    ): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.FAILED)
        val updated = current.copy(
            status = UploadStatus.FAILED,
            retryCount = if (incrementRetry) current.retryCount + 1 else current.retryCount,
            nextRetryAtMs = nextRetryAtMs,
            lastErrorCode = errorCode,
            lastErrorMessage = errorMessage,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun resetFailedForRetry(nowMs: Long): Int {
        val failedItems = listActiveByStatus(UploadStatus.FAILED)
        for (item in failedItems) {
            UploadStateMachine.assertCanTransition(item.status, UploadStatus.PENDING)
            updateItem(
                item.copy(
                    status = UploadStatus.PENDING,
                    nextRetryAtMs = null,
                    lastErrorCode = null,
                    lastErrorMessage = null,
                    updatedAtMs = nowMs,
                )
            )
        }
        return failedItems.size
    }

    @Transaction
    suspend fun resetSingleFailedForRetry(id: Long, nowMs: Long): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        check(current.status == UploadStatus.FAILED) {
            "Blind retry rejected: status is ${current.status}. AMBIGUOUS items require explicit verification."
        }
        UploadStateMachine.assertCanTransition(current.status, UploadStatus.PENDING)
        val updated = current.copy(
            status = UploadStatus.PENDING,
            nextRetryAtMs = null,
            lastErrorCode = null,
            lastErrorMessage = null,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun confirmSafeRequeueFromAmbiguous(
        id: Long,
        reasonMessage: String,
        nowMs: Long,
    ): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(
            from = current.status,
            to = UploadStatus.PENDING,
            reason = TransitionReason.EXPLICIT_USER_CONFIRMED_REQUEUE,
        )
        val updated = current.copy(
            status = UploadStatus.PENDING,
            lastErrorCode = "REQUEUED_AFTER_CHECK",
            lastErrorMessage = reasonMessage,
            nextRetryAtMs = null,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    @Transaction
    suspend fun markUploadedManuallyFromAmbiguous(
        id: Long,
        messageId: Long,
        channelId: Long?,
        channelLabel: String?,
        nowMs: Long,
    ): UploadItemEntity {
        val current = requireNotNull(findById(id)) { "UploadItem id=$id not found" }
        UploadStateMachine.assertCanTransition(
            from = current.status,
            to = UploadStatus.UPLOADED,
            reason = TransitionReason.EXPLICIT_USER_MARK_UPLOADED,
        )
        val resolvedChannelId = channelId ?: current.targetChannelId ?: 0L
        val updated = current.copy(
            status = UploadStatus.UPLOADED,
            telegramMessageId = messageId,
            targetChannelId = resolvedChannelId,
            targetChannelLabel = channelLabel ?: current.targetChannelLabel,
            lastErrorCode = null,
            lastErrorMessage = null,
            uploadedAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        updateItem(updated)
        return updated
    }

    /**
     * Startup / process-restart recovery:
     * - DOWNLOADING -> PENDING (returns staged paths to clean up safely)
     * - UPLOADING -> AMBIGUOUS (preserves staged path so recovery avoids blind re-copy/re-upload)
     */
    @Transaction
    suspend fun resetInterruptedOnStartup(nowMs: Long): StartupRecoveryReport {
        val downloading = listByStatus(UploadStatus.DOWNLOADING)
        val uploading = listByStatus(UploadStatus.UPLOADING)
        val orphanPaths = mutableListOf<String>()

        for (item in downloading) {
            item.stagedFilePath?.let { orphanPaths += it }
            updateItem(
                item.copy(
                    status = UploadStateMachine.startupRecoveryTarget(item.status),
                    stagedFilePath = null,
                    tempCleaned = true,
                    lastErrorCode = "INTERRUPTED_STAGING",
                    lastErrorMessage = "Staging interrupted when app stopped; reset to pending.",
                    updatedAtMs = nowMs,
                )
            )
        }

        for (item in uploading) {
            updateItem(
                item.copy(
                    status = UploadStateMachine.startupRecoveryTarget(item.status),
                    lastErrorCode = "INTERRUPTED_UPLOAD",
                    lastErrorMessage = "Process stopped while upload was in flight; channel check required before retry.",
                    updatedAtMs = nowMs,
                )
            )
        }

        return StartupRecoveryReport(
            resetDownloadingIds = downloading.map { it.id },
            ambiguousUploadingIds = uploading.map { it.id },
            orphanedStagedPaths = orphanPaths,
        )
    }
}

enum class DiscoveryDisposition {
    NEWLY_DISCOVERED,
    MODIFIED_NEW_VERSION,
    EXISTING_ACTIVE_OR_PENDING,
    ALREADY_UPLOADED,
}

data class DiscoveryUpsertResult(
    val id: Long,
    val disposition: DiscoveryDisposition,
)
