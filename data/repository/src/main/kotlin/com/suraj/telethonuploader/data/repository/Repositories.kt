package com.suraj.telethonuploader.data.repository

import android.net.Uri
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.LogEntry
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.database.DiscoveryDisposition
import com.suraj.telethonuploader.core.database.ScanRootEntity
import com.suraj.telethonuploader.core.database.UploadDao
import com.suraj.telethonuploader.core.database.UploadItemEntity
import com.suraj.telethonuploader.core.database.toDomain
import com.suraj.telethonuploader.core.network.ConnectivityObserver
import com.suraj.telethonuploader.core.network.NetworkState
import com.suraj.telethonuploader.core.storage.CredentialStore
import com.suraj.telethonuploader.core.storage.DeviceStorageReader
import com.suraj.telethonuploader.core.storage.DeviceStorageStats
import com.suraj.telethonuploader.core.storage.FileDiagnosticLogSink
import com.suraj.telethonuploader.core.storage.SettingsStorage
import com.suraj.telethonuploader.data.media.FingerprintGenerator
import com.suraj.telethonuploader.data.media.SafDeleteOutcome
import com.suraj.telethonuploader.data.media.SafTreeReader
import com.suraj.telethonuploader.domain.model.ChannelPermissionStatus
import com.suraj.telethonuploader.domain.model.DryRunDisposition
import com.suraj.telethonuploader.domain.model.DryRunEntry
import com.suraj.telethonuploader.domain.model.DryRunReport
import com.suraj.telethonuploader.domain.model.QueueSummary
import com.suraj.telethonuploader.domain.model.ReconciliationDecision
import com.suraj.telethonuploader.domain.model.ReconciliationOutcome
import com.suraj.telethonuploader.domain.model.ScanRoot
import com.suraj.telethonuploader.domain.model.ScanSummary
import com.suraj.telethonuploader.domain.model.SourceDeleteSummary
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.TelegramAccount
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import com.suraj.telethonuploader.domain.model.TelegramLimits
import com.suraj.telethonuploader.domain.model.TransitionReason
import com.suraj.telethonuploader.domain.model.UploadActivityEvent
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadProgressSnapshot
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.domain.model.UploadStatus
import com.suraj.telethonuploader.domain.upload.CaptionMarkerFormatter
import com.suraj.telethonuploader.domain.upload.EngineRunOptions
import com.suraj.telethonuploader.domain.upload.EngineRunSummary
import com.suraj.telethonuploader.domain.upload.MediaStageGateway
import com.suraj.telethonuploader.domain.upload.ReconcileAmbiguousEngine
import com.suraj.telethonuploader.domain.upload.SequentialUploadEngine
import com.suraj.telethonuploader.domain.upload.StartupRecoverySummary
import com.suraj.telethonuploader.domain.upload.TelegramGateway
import com.suraj.telethonuploader.domain.upload.UploadStoreGateway
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class SharedInboxVideo(
    val importId: String,
    val fileUri: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

object SharedInboxConstants {
    const val TREE_URI = "shared://inbox"
    const val DISPLAY_NAME = "Shared videos"
}

@Singleton
class UploadStoreGatewayImpl @Inject constructor(
    private val dao: UploadDao,
    private val clock: Clock,
    private val logger: RedactingLogger,
) : UploadStoreGateway {
    override suspend fun getById(id: Long): UploadItem? = dao.findById(id)?.toDomain()

    override suspend fun getActiveScanRoot(): ScanRoot? = dao.getActiveScanRoot()?.toDomain()

    override suspend fun listRunCandidates(includeFailed: Boolean): List<UploadItem> {
        val statuses = if (includeFailed) {
            listOf(UploadStatus.PENDING, UploadStatus.FAILED)
        } else {
            listOf(UploadStatus.PENDING)
        }
        return dao.listActiveQueueCandidates(statuses).map { it.toDomain() }
    }

    override suspend fun findUploadedByContentHash(contentHash: String): UploadItem? =
        dao.findUploadedByContentHash(contentHash)?.toDomain()

    override suspend fun listProtectedJobIds(): Set<Long> {
        val allActiveOrPreserved = dao.listQueueCandidates(
            listOf(
                UploadStatus.PENDING,
                UploadStatus.DOWNLOADING,
                UploadStatus.UPLOADING,
                UploadStatus.FAILED,
                UploadStatus.AMBIGUOUS,
            )
        ).map { it.id }
        val uncleaned = dao.listUploadedWithUncleanedTemp().map { it.id }
        return (allActiveOrPreserved + uncleaned).toSet()
    }

    override suspend fun transitionToDownloading(id: Long): UploadItem =
        dao.transitionToDownloading(id, clock.nowMs()).toDomain()

    override suspend fun updateStagedMetadata(id: Long, stagedFilePath: String, contentHash: String) {
        dao.updateStagedMetadata(id, stagedFilePath, contentHash, clock.nowMs())
    }

    override suspend fun transitionDownloadingToUploading(
        id: Long,
        stagedFilePath: String,
        contentHash: String,
        channelId: Long,
        channelLabel: String?,
    ): UploadItem = dao.transitionDownloadingToUploading(
        id = id,
        stagedFilePath = stagedFilePath,
        contentHash = contentHash,
        channelId = channelId,
        channelLabel = channelLabel,
        nowMs = clock.nowMs(),
    ).toDomain()

    override suspend fun transitionDownloadingBackToPending(id: Long, reason: String?): UploadItem =
        dao.transitionDownloadingBackToPending(
            id = id,
            reasonMessage = reason?.let { logger.redact(it) },
            nowMs = clock.nowMs(),
        ).toDomain()

    override suspend fun commitUploadedBeforeCleanup(
        id: Long,
        messageId: Long,
        channelId: Long,
        channelLabel: String?,
        captionSent: String?,
        contentHash: String?,
    ): UploadItem {
        val current = dao.findById(id)?.toDomain()
        val reason = if (current?.status == UploadStatus.DOWNLOADING) {
            TransitionReason.SAFE_CHANNEL_DEDUP
        } else {
            TransitionReason.NORMAL
        }
        return dao.commitUploadedBeforeCleanup(
            id = id,
            messageId = messageId,
            channelId = channelId,
            channelLabel = channelLabel,
            captionSent = captionSent,
            contentHash = contentHash,
            uploadedAtMs = clock.nowMs(),
            reason = reason,
        ).toDomain()
    }

    override suspend fun markTempCleaned(id: Long) {
        dao.markTempCleaned(id, clock.nowMs())
    }

    override suspend fun markSourceMissing(id: Long) {
        dao.setSourceMissing(id, true, clock.nowMs())
    }

    override suspend fun markAmbiguous(
        id: Long,
        errorCode: String,
        errorMessage: String,
        channelId: Long?,
        channelLabel: String?,
    ): UploadItem = dao.markAmbiguous(
        id = id,
        errorCode = errorCode,
        errorMessage = logger.redact(errorMessage),
        channelId = channelId,
        channelLabel = channelLabel,
        nowMs = clock.nowMs(),
    ).toDomain()

    override suspend fun markFailed(
        id: Long,
        errorCode: String,
        errorMessage: String,
        incrementRetry: Boolean,
        nextRetryAtMs: Long?,
    ): UploadItem = dao.markFailed(
        id = id,
        errorCode = errorCode,
        errorMessage = logger.redact(errorMessage),
        incrementRetry = incrementRetry,
        nextRetryAtMs = nextRetryAtMs,
        nowMs = clock.nowMs(),
    ).toDomain()

    override suspend fun confirmSafeRequeueFromAmbiguous(id: Long, reason: String): UploadItem =
        dao.confirmSafeRequeueFromAmbiguous(id, logger.redact(reason), clock.nowMs()).toDomain()

    override suspend fun markUploadedManuallyFromAmbiguous(
        id: Long,
        messageId: Long,
        channelId: Long?,
        channelLabel: String?,
    ): UploadItem = dao.markUploadedManuallyFromAmbiguous(
        id = id,
        messageId = messageId,
        channelId = channelId,
        channelLabel = channelLabel,
        nowMs = clock.nowMs(),
    ).toDomain()

    override suspend fun resetInterruptedOnStartup(): StartupRecoverySummary {
        val report = dao.resetInterruptedOnStartup(clock.nowMs())
        return StartupRecoverySummary(
            resetDownloadingIds = report.resetDownloadingIds,
            ambiguousUploadingIds = report.ambiguousUploadingIds,
            orphanedStagedPaths = report.orphanedStagedPaths,
        )
    }

    override suspend fun recordActivity(itemId: Long?, eventType: String, message: String) {
        dao.logEventBounded(itemId, eventType, logger.redact(message), clock.nowMs())
    }
}

@Singleton
class UploadRepository @Inject constructor(
    private val dao: UploadDao,
    private val storeGateway: UploadStoreGateway,
    private val safTreeReader: SafTreeReader,
    private val fingerprintGenerator: FingerprintGenerator,
    private val mediaStage: MediaStageGateway,
    private val telegram: TelegramGateway,
    private val sequentialEngine: SequentialUploadEngine,
    private val reconcileEngine: ReconcileAmbiguousEngine,
    private val connectivityObserver: ConnectivityObserver,
    private val settingsStorage: SettingsStorage,
    private val deviceStorageReader: DeviceStorageReader,
    private val dispatchers: AppDispatchers,
    private val clock: Clock,
    private val logger: RedactingLogger,
) {
    val queueSummary: Flow<QueueSummary> = dao.observeQueueSummary().map { it.toDomain() }
    val allItems: Flow<List<UploadItem>> = dao.observeAllItems().map { list -> list.map { it.toDomain() } }
    val activeRootItems: Flow<List<UploadItem>> = dao.observeActiveRootItems().map { list -> list.map { it.toDomain() } }
    val ambiguousItems: Flow<List<UploadItem>> = dao.observeByStatuses(listOf(UploadStatus.AMBIGUOUS)).map { list -> list.map { it.toDomain() } }
    val failedItems: Flow<List<UploadItem>> = dao.observeByStatuses(listOf(UploadStatus.FAILED)).map { list -> list.map { it.toDomain() } }
    val recentEvents: Flow<List<UploadActivityEvent>> = dao.observeRecentEvents(60).map { list -> list.map { it.toDomain() } }
    val scanRoots: Flow<List<ScanRoot>> = dao.observeScanRoots().map { list -> list.map { it.toDomain() } }
    val progress: StateFlow<UploadProgressSnapshot> = sequentialEngine.progress
    val networkState: StateFlow<NetworkState> = connectivityObserver.networkState

    val isUploadRunning: Boolean
        get() = sequentialEngine.isRunning

    suspend fun scanFolder(treeUriString: String, takePermission: Boolean = true): ScanSummary =
        withContext(dispatchers.io) {
            val uri = Uri.parse(treeUriString)
            if (takePermission) {
                safTreeReader.takeReadPermission(uri)
            }
            val displayName = safTreeReader.getTreeDisplayName(uri)
            val videos = safTreeReader.scanVideosRecursively(uri)
            val now = clock.nowMs()
            val treeAuthorityKey = "${uri.authority.orEmpty()}:${uri.lastPathSegment.orEmpty()}"

            var newlyAdded = 0
            var alreadyUploaded = 0
            var modifiedOrRequeued = 0
            val activeFingerprints = HashSet<String>(videos.size)

            for (video in videos) {
                val fingerprint = fingerprintGenerator.computeMetadataFingerprint(
                    treeAuthorityKey = treeAuthorityKey,
                    relativePath = video.relativePath,
                    sizeBytes = video.sizeBytes,
                    lastModifiedMs = video.lastModifiedMs,
                )
                activeFingerprints += fingerprint
                val marker = CaptionMarkerFormatter.buildMarker(fingerprint)
                val res = dao.upsertDiscoveredVideo(
                    treeUri = treeUriString,
                    documentUri = video.documentUri,
                    relativePath = video.relativePath,
                    fileName = video.fileName,
                    mimeType = video.mimeType,
                    sizeBytes = video.sizeBytes,
                    lastModifiedMs = video.lastModifiedMs,
                    metadataFingerprint = fingerprint,
                    uploadMarker = marker,
                    nowMs = now,
                )
                when (res.disposition) {
                    DiscoveryDisposition.NEWLY_DISCOVERED -> newlyAdded++
                    DiscoveryDisposition.ALREADY_UPLOADED -> alreadyUploaded++
                    DiscoveryDisposition.MODIFIED_NEW_VERSION -> modifiedOrRequeued++
                    DiscoveryDisposition.EXISTING_ACTIVE_OR_PENDING -> Unit
                }
            }

            var missingMarked = 0
            val existingInTree = dao.listByTreeUri(treeUriString)
            for (existing in existingInTree) {
                if (existing.metadataFingerprint !in activeFingerprints && !existing.sourceMissing && existing.status != UploadStatus.UPLOADED) {
                    dao.setSourceMissing(existing.id, true, now)
                    missingMarked++
                }
            }

            val existingRoot = dao.getScanRoot(treeUriString)
            dao.deactivateOtherScanRoots(treeUriString)
            dao.upsertScanRoot(
                ScanRootEntity(
                    treeUri = treeUriString,
                    displayName = displayName,
                    lastScannedAtMs = now,
                    lastFileCount = videos.size,
                    isActive = true,
                    targetChannelId = existingRoot?.targetChannelId,
                    targetChannelLabel = existingRoot?.targetChannelLabel,
                )
            )
            storeGateway.recordActivity(
                null,
                "SCAN",
                "Scanned \"$displayName\": ${videos.size} video(s) found ($newlyAdded new, $alreadyUploaded already uploaded)",
            )
            ScanSummary(
                treeUri = treeUriString,
                totalFound = videos.size,
                newlyAdded = newlyAdded,
                alreadyUploaded = alreadyUploaded,
                modifiedOrRequeued = modifiedOrRequeued,
                missingMarked = missingMarked,
                totalBytes = videos.sumOf { it.sizeBytes },
            )
        }

    suspend fun registerSharedVideos(sources: List<SharedInboxVideo>): Int = withContext(dispatchers.io) {
        if (sources.isEmpty()) return@withContext 0
        val now = clock.nowMs()
        val entities = sources.map { source ->
            val fingerprint = fingerprintGenerator.computeMetadataFingerprint(
                treeAuthorityKey = "shared:${source.importId}",
                relativePath = source.fileName,
                sizeBytes = source.sizeBytes,
                lastModifiedMs = source.lastModifiedMs,
            )
            UploadItemEntity(
                treeUri = SharedInboxConstants.TREE_URI,
                documentUri = source.fileUri,
                relativePath = source.fileName,
                fileName = source.fileName,
                mimeType = source.mimeType,
                sizeBytes = source.sizeBytes,
                lastModifiedMs = source.lastModifiedMs,
                metadataFingerprint = fingerprint,
                uploadMarker = CaptionMarkerFormatter.buildMarker(fingerprint),
                createdAtMs = now,
                updatedAtMs = now,
            )
        }
        dao.insertSharedInboxVideos(
            inboxTreeUri = SharedInboxConstants.TREE_URI,
            displayName = SharedInboxConstants.DISPLAY_NAME,
            entities = entities,
            nowMs = now,
        )
        storeGateway.recordActivity(null, "SCAN", "Imported ${entities.size} shared video(s) into the upload queue")
        entities.size
    }

    suspend fun dryRun(): DryRunReport {
        val settings = settingsStorage.getCurrentSettings()
        val account = telegram.getCurrentAccount()
        val isPremium = settings.forcePremiumOverride ?: (account?.isPremium == true)
        val maxBytes = TelegramLimits.maxUploadBytes(isPremium)
        val items = dao.observeActiveRootItems().first()
        val entries = items.map { entity ->
            val item = entity.toDomain()
            val (disposition, reason) = when {
                item.status == UploadStatus.UPLOADED ->
                    DryRunDisposition.ALREADY_UPLOADED to "Already uploaded (msg ${item.telegramMessageId ?: "?"})"
                item.status == UploadStatus.AMBIGUOUS ->
                    DryRunDisposition.NEEDS_RECOVERY to "Ambiguous status; verify Telegram channel first"
                item.sourceMissing ->
                    DryRunDisposition.SOURCE_MISSING to "Missing from source SAF folder"
                item.sizeBytes <= 0L || item.sizeBytes > maxBytes ->
                    DryRunDisposition.OVERSIZED to "Exceeds limit (${item.sizeBytes} bytes > $maxBytes bytes)"
                item.isSkipped ->
                    DryRunDisposition.ALREADY_UPLOADED to "Skipped by user"
                else ->
                    DryRunDisposition.WOULD_UPLOAD to "Queued (${item.status.name})"
            }
            DryRunEntry(
                itemId = item.id,
                fileName = item.fileName,
                relativePath = item.relativePath,
                sizeBytes = item.sizeBytes,
                disposition = disposition,
                reason = reason,
            )
        }
        return DryRunReport(entries = entries, maxAllowedBytes = maxBytes)
    }

    suspend fun runUploadPipeline(includeFailed: Boolean): EngineRunSummary {
        val settings = settingsStorage.getCurrentSettings()
        return sequentialEngine.run(
            settings = settings,
            options = EngineRunOptions(includeFailed = includeFailed),
            canTransferNow = { connectivityObserver.currentState().permitsUpload(settings.wifiOnly) },
        )
    }

    fun pauseAfterCurrent() = sequentialEngine.requestPauseAfterCurrent()

    fun stopNow() = sequentialEngine.requestStopNow()

    suspend fun retryFailedItems(): Int {
        val count = dao.resetFailedForRetry(clock.nowMs())
        if (count > 0) {
            storeGateway.recordActivity(null, "SCAN", "Re-queued $count FAILED upload(s) safely")
        }
        return count
    }

    suspend fun retrySingleFailedItem(id: Long) {
        dao.resetSingleFailedForRetry(id, clock.nowMs())
        storeGateway.recordActivity(id, "SCAN", "Re-queued FAILED upload #$id")
    }

    suspend fun switchActiveFolder(treeUriString: String): ScanSummary {
        dao.activateScanRoot(treeUriString)
        if (treeUriString == SharedInboxConstants.TREE_URI) {
            val items = dao.listByTreeUri(treeUriString).filterNot { it.sourceMissing }
            return ScanSummary(
                treeUri = treeUriString,
                totalFound = items.size,
                newlyAdded = 0,
                alreadyUploaded = items.count { it.status == UploadStatus.UPLOADED },
                modifiedOrRequeued = 0,
                missingMarked = 0,
                totalBytes = items.sumOf { it.sizeBytes },
            )
        }
        return scanFolder(treeUriString, takePermission = false)
    }

    suspend fun setFolderTargetChannel(treeUriString: String, channel: TargetChannel?) {
        val label = channel?.let { ch ->
            ch.username?.let { "@$it (${ch.title})" } ?: ch.title
        }
        dao.updateScanRootChannel(treeUriString, channel?.chatId, label)
        storeGateway.recordActivity(
            null,
            "SCAN",
            if (label != null) "Set folder target channel to $label" else "Reset folder to default target channel",
        )
    }

    suspend fun setItemSkipped(id: Long, skipped: Boolean) {
        dao.setSkipped(id, skipped, clock.nowMs())
    }

    suspend fun prioritizeQueueItem(id: Long) {
        val nextPriority = (dao.maxPriorityOrder() + 1L).coerceAtLeast(1L)
        dao.prioritizeItem(id, nextPriority, clock.nowMs())
    }

    suspend fun reconcileCheckTelegram(itemId: Long): ReconciliationOutcome {
        val settings = settingsStorage.getCurrentSettings()
        return reconcileEngine.checkChannelForAmbiguousItem(
            itemId = itemId,
            fallbackChannelId = settings.selectedChannelId,
            fallbackChannelLabel = settings.selectedChannelTitle,
        )
    }

    suspend fun reconcileManualDecision(
        itemId: Long,
        decision: ReconciliationDecision,
        manualMessageId: Long? = null,
    ): ReconciliationOutcome {
        val settings = settingsStorage.getCurrentSettings()
        return reconcileEngine.applyManualDecision(
            itemId = itemId,
            decision = decision,
            manualMessageId = manualMessageId,
            fallbackChannelId = settings.selectedChannelId,
            fallbackChannelLabel = settings.selectedChannelTitle,
        )
    }

    suspend fun runStartupRecovery(): StartupRecoverySummary {
        val report = storeGateway.resetInterruptedOnStartup()
        report.orphanedStagedPaths.forEach { path -> runCatching { mediaStage.deleteOrphanPath(path) } }
        val settings = settingsStorage.getCurrentSettings()
        mediaStage.enforceStagingCapAndSweepOrphans(storeGateway.listProtectedJobIds(), settings.maxStagingCapBytes)
        if (report.resetDownloadingIds.isNotEmpty() || report.ambiguousUploadingIds.isNotEmpty()) {
            storeGateway.recordActivity(
                null,
                "RECONCILED",
                "Startup recovery: ${report.resetDownloadingIds.size} staging reset, ${report.ambiguousUploadingIds.size} in-flight marked AMBIGUOUS",
            )
        }
        return report
    }

    suspend fun cleanupSafeTempArtifacts() {
        val settings = settingsStorage.getCurrentSettings()
        val protected = storeGateway.listProtectedJobIds()
        mediaStage.enforceStagingCapAndSweepOrphans(protected, settings.maxStagingCapBytes)
        // Ensure any UPLOADED rows that had failed temp deletion are also cleaned cleanly
        for (item in dao.listUploadedWithUncleanedTemp()) {
            val cleaned = runCatching { mediaStage.deleteStagedFileAndJobDir(item.stagedFilePath, item.id) }.getOrDefault(false)
            if (cleaned) {
                storeGateway.markTempCleaned(item.id)
            }
        }
        logger.info("UploadRepository", "Safe staging cleanup pass finished")
    }

    suspend fun getDeviceStorageStats(): DeviceStorageStats = withContext(dispatchers.io) {
        deviceStorageReader.readStats()
    }

    suspend fun deleteUploadedSourceFiles(activeFolderOnly: Boolean): SourceDeleteSummary =
        withContext(dispatchers.io) {
            val candidates = if (activeFolderOnly) {
                dao.listActiveUploadedWithSourceOnDevice()
            } else {
                dao.listUploadedWithSourceOnDevice()
            }.filterNot { it.treeUri == SharedInboxConstants.TREE_URI }
            var deletedCount = 0
            var freedBytes = 0L
            var alreadyMissingCount = 0
            var permissionDeniedCount = 0
            var failedCount = 0

            for (item in candidates) {
                if (item.status != UploadStatus.UPLOADED || (item.telegramMessageId ?: 0L) <= 0L) {
                    continue
                }
                when (safTreeReader.deleteDocument(Uri.parse(item.documentUri))) {
                    SafDeleteOutcome.DELETED -> {
                        dao.setSourceMissing(item.id, true, clock.nowMs())
                        deletedCount++
                        freedBytes += item.sizeBytes
                    }
                    SafDeleteOutcome.ALREADY_MISSING -> {
                        dao.setSourceMissing(item.id, true, clock.nowMs())
                        alreadyMissingCount++
                    }
                    SafDeleteOutcome.PERMISSION_DENIED -> {
                        permissionDeniedCount++
                    }
                    SafDeleteOutcome.FAILED -> {
                        failedCount++
                    }
                }
            }

            if (deletedCount > 0 || alreadyMissingCount > 0 || permissionDeniedCount > 0 || failedCount > 0) {
                storeGateway.recordActivity(
                    null,
                    "SOURCE_CLEANUP",
                    "Phone cleanup: $deletedCount deleted, $alreadyMissingCount already missing, $permissionDeniedCount permission denied, $failedCount failed",
                )
            }
            SourceDeleteSummary(
                deletedCount = deletedCount,
                freedBytes = freedBytes,
                alreadyMissingCount = alreadyMissingCount,
                permissionDeniedCount = permissionDeniedCount,
                failedCount = failedCount,
            )
        }
}

@Singleton
class SettingsRepository @Inject constructor(
    private val settingsStorage: SettingsStorage,
) {
    val settingsFlow: Flow<UploadSettings> = settingsStorage.settingsFlow

    suspend fun currentSettings(): UploadSettings = settingsStorage.getCurrentSettings()

    suspend fun updateSettings(transform: (UploadSettings) -> UploadSettings) {
        settingsStorage.updateSettings(transform)
    }

    suspend fun saveSelectedChannel(channel: TargetChannel, rawQuery: String) {
        val label = channel.username?.let { "@$it (${channel.title})" } ?: channel.title
        settingsStorage.updateSettings { cur ->
            cur.copy(
                selectedChannelQuery = rawQuery.trim(),
                selectedChannelId = channel.chatId,
                selectedChannelTitle = label,
            )
        }
    }
}

@Singleton
class AuthRepository @Inject constructor(
    private val telegram: TelegramGateway,
    private val credentialStore: CredentialStore,
    private val settingsRepository: SettingsRepository,
) {
    val authState: StateFlow<TelegramAuthState> = telegram.authState

    fun hasSavedCredentials(): Boolean = credentialStore.loadCredentials()?.isValid == true

    suspend fun initializeIfConfigured() = telegram.initializeIfConfigured()

    suspend fun saveCredentialsAndInit(apiId: Int, apiHash: String) {
        telegram.saveCredentialsAndInit(TelegramCredentials(apiId, apiHash.trim()))
    }

    fun clearCredentials() = credentialStore.clearCredentials()

    suspend fun submitPhoneNumber(phone: String) = telegram.submitPhoneNumber(phone)

    suspend fun submitOtpCode(code: String) = telegram.submitOtpCode(code)

    suspend fun submit2FaPassword(password: String) = telegram.submit2FaPassword(password)

    suspend fun logout() = telegram.logout()

    suspend fun listWritableChannels(): List<TargetChannel> = telegram.listWritableChannels()

    suspend fun resolveAndSelectChannel(query: String): Pair<TargetChannel, ChannelPermissionStatus> {
        val target = telegram.resolveChannel(query)
        val permission = telegram.checkChannelPermission(target.chatId)
        settingsRepository.saveSelectedChannel(target, query)
        return target to permission
    }

    suspend fun checkChannelPermission(chatId: Long): ChannelPermissionStatus =
        telegram.checkChannelPermission(chatId)
}

@Singleton
class LogRepository @Inject constructor(
    private val logger: RedactingLogger,
    private val fileLogSink: FileDiagnosticLogSink,
) {
    val recentLogs: StateFlow<List<LogEntry>> = logger.recentLogs
    fun readFileLines(limit: Int = 200): List<String> = fileLogSink.readRecentLines(limit)
    fun clearLogs() = fileLogSink.clearLogs()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds
    @Singleton
    abstract fun bindUploadStoreGateway(impl: UploadStoreGatewayImpl): UploadStoreGateway
}
