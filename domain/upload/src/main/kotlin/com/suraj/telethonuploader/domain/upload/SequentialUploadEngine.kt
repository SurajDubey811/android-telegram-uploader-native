package com.suraj.telethonuploader.domain.upload

import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.domain.model.EnginePhase
import com.suraj.telethonuploader.domain.model.ReconciliationDecision
import com.suraj.telethonuploader.domain.model.ReconciliationOutcome
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramLimits
import com.suraj.telethonuploader.domain.model.TransitionReason
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadProgressSnapshot
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.domain.model.UploadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

data class EngineRunOptions(
    val includeFailed: Boolean = false,
)

data class EngineRunSummary(
    val alreadyRunning: Boolean = false,
    val totalConsidered: Int = 0,
    val uploadedCount: Int = 0,
    val dedupSkippedCount: Int = 0,
    val failedCount: Int = 0,
    val ambiguousCount: Int = 0,
    val pausedByUser: Boolean = false,
    val stoppedByUser: Boolean = false,
    val failureReason: String? = null,
)

@Singleton
class SequentialUploadEngine @Inject constructor(
    private val store: UploadStoreGateway,
    private val mediaStage: MediaStageGateway,
    private val telegram: TelegramGateway,
    private val errorClassifier: ErrorClassifier,
    private val clock: Clock,
    private val logger: RedactingLogger,
) {
    private val runMutex = Mutex()
    private val pauseAfterCurrentRequested = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var activeExecutionJob: Job? = null

    private val _progress = MutableStateFlow(UploadProgressSnapshot())
    val progress: StateFlow<UploadProgressSnapshot> = _progress.asStateFlow()

    val isRunning: Boolean
        get() = runMutex.isLocked

    fun requestPauseAfterCurrent() {
        pauseAfterCurrentRequested.set(true)
        val current = _progress.value
        if (current.isRunning) {
            _progress.value = current.copy(
                phase = EnginePhase.PAUSING_AFTER_CURRENT,
                statusMessage = "Finishing current upload before pausing...",
            )
        }
    }

    fun requestStopNow() {
        stopRequested.set(true)
        val current = _progress.value
        if (current.isRunning) {
            _progress.value = current.copy(
                phase = EnginePhase.STOPPING,
                statusMessage = "Stopping upload safely...",
            )
        }
        activeExecutionJob?.cancel(CancellationException("User requested stop"))
    }

    suspend fun run(
        settings: UploadSettings,
        options: EngineRunOptions = EngineRunOptions(),
        canTransferNow: () -> Boolean = { true },
    ): EngineRunSummary {
        if (!runMutex.tryLock()) {
            logger.warn(TAG, "Ignored concurrent upload start request while engine is busy")
            return EngineRunSummary(alreadyRunning = true)
        }

        pauseAfterCurrentRequested.set(false)
        stopRequested.set(false)
        var uploaded = 0
        var dedupSkipped = 0
        var failed = 0
        var ambiguous = 0
        var pausedByUser = false
        var stoppedByUser = false

        try {
            _progress.value = UploadProgressSnapshot(
                isRunning = true,
                phase = EnginePhase.CHECKING_PREREQUISITES,
                statusMessage = "Running startup crash recovery...",
                maxRetries = settings.maxRetries,
            )

            // 1. Always sanitize any stale crash state before processing
            val recovery = store.resetInterruptedOnStartup()
            recovery.orphanedStagedPaths.forEach { orphan ->
                runCatching { mediaStage.deleteOrphanPath(orphan) }
            }
            val protectedIds = store.listProtectedJobIds()
            mediaStage.enforceStagingCapAndSweepOrphans(protectedIds, settings.maxStagingCapBytes)

            // 2. Validate network, auth, channel & write permission
            if (!canTransferNow()) {
                val msg = if (settings.wifiOnly) {
                    "Upload paused: unmetered Wi-Fi required by settings."
                } else {
                    "Upload paused: no active internet connection."
                }
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.FAILED,
                    statusMessage = msg,
                    lastError = msg,
                )
                return EngineRunSummary(failureReason = msg)
            }

            val channelId = settings.selectedChannelId
            if (channelId == null) {
                val msg = "No target Telegram channel configured."
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.FAILED,
                    statusMessage = msg,
                    lastError = msg,
                )
                return EngineRunSummary(failureReason = msg)
            }

            telegram.initializeIfConfigured()
            val account = telegram.getCurrentAccount()
            if (telegram.authState.value !is TelegramAuthState.Ready || account == null) {
                val msg = "Telegram account is not authenticated."
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.FAILED,
                    statusMessage = msg,
                    lastError = msg,
                )
                return EngineRunSummary(failureReason = msg)
            }

            val perm = telegram.checkChannelPermission(channelId)
            if (!perm.canPost) {
                val msg = "Channel permission check failed: ${perm.summary}"
                store.recordActivity(null, "FAILED", msg)
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.FAILED,
                    statusMessage = msg,
                    lastError = msg,
                )
                return EngineRunSummary(failureReason = msg)
            }

            val isPremium = settings.forcePremiumOverride ?: account.isPremium
            val maxAllowedBytes = TelegramLimits.maxUploadBytes(isPremium)
            val candidates = store.listRunCandidates(includeFailed = options.includeFailed)

            if (candidates.isEmpty()) {
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.COMPLETED,
                    statusMessage = "No pending videos in queue.",
                )
                return EngineRunSummary(totalConsidered = 0)
            }

            _progress.value = _progress.value.copy(
                totalInRun = candidates.size,
                processedInRun = 0,
                statusMessage = "Processing ${candidates.size} queued video(s)...",
            )

            for ((index, candidate) in candidates.withIndex()) {
                if (stopRequested.get()) {
                    stoppedByUser = true
                    break
                }
                if (pauseAfterCurrentRequested.get()) {
                    pausedByUser = true
                    break
                }
                if (!canTransferNow()) {
                    pausedByUser = true
                    _progress.value = _progress.value.copy(
                        statusMessage = "Network constraint unmet; stopping safely."
                    )
                    break
                }

                // Re-read authoritative row from Room DB
                val item = store.getById(candidate.id) ?: continue
                if (item.status == UploadStatus.UPLOADED) continue
                if (item.status == UploadStatus.AMBIGUOUS) {
                    // Safety rule: never blindly process AMBIGUOUS items inside normal upload loop
                    ambiguous++
                    continue
                }

                val itemJob = Job(kotlin.coroutines.coroutineContext[Job])
                activeExecutionJob = itemJob
                val outcome = try {
                    withContext(itemJob) {
                        processSingleItem(
                            item = item,
                            index = index,
                            total = candidates.size,
                            channelId = channelId,
                            channelLabel = settings.selectedChannelTitle,
                            maxAllowedBytes = maxAllowedBytes,
                            settings = settings,
                        )
                    }
                } catch (cancel: CancellationException) {
                    if (stopRequested.get()) ItemOutcome.STOPPED else throw cancel
                } finally {
                    activeExecutionJob = null
                    itemJob.cancel()
                }

                when (outcome) {
                    ItemOutcome.UPLOADED -> uploaded++
                    ItemOutcome.DEDUP_MATCHED -> dedupSkipped++
                    ItemOutcome.FAILED -> failed++
                    ItemOutcome.AMBIGUOUS -> ambiguous++
                    ItemOutcome.STOPPED -> {
                        stoppedByUser = true
                        break
                    }
                }
            }

            val finalPhase = when {
                stoppedByUser -> EnginePhase.IDLE
                pausedByUser -> EnginePhase.PAUSED
                else -> EnginePhase.COMPLETED
            }
            val summaryText = when {
                pausedByUser -> "Paused cleanly after $uploaded upload(s)"
                stoppedByUser -> "Stopped safely ($uploaded uploaded, $ambiguous ambiguous)"
                else -> "Completed ($uploaded uploaded, $dedupSkipped deduped, $failed failed, $ambiguous ambiguous)"
            }
            _progress.value = UploadProgressSnapshot(
                isRunning = false,
                phase = finalPhase,
                processedInRun = uploaded + dedupSkipped + failed + ambiguous,
                totalInRun = candidates.size,
                statusMessage = summaryText,
            )

            return EngineRunSummary(
                totalConsidered = candidates.size,
                uploadedCount = uploaded,
                dedupSkippedCount = dedupSkipped,
                failedCount = failed,
                ambiguousCount = ambiguous,
                pausedByUser = pausedByUser,
                stoppedByUser = stoppedByUser,
            )
        } finally {
            activeExecutionJob = null
            runMutex.unlock()
        }
    }

    private enum class ItemOutcome {
        UPLOADED,
        DEDUP_MATCHED,
        FAILED,
        AMBIGUOUS,
        STOPPED,
    }

    private suspend fun processSingleItem(
        item: UploadItem,
        index: Int,
        total: Int,
        channelId: Long,
        channelLabel: String?,
        maxAllowedBytes: Long,
        settings: UploadSettings,
    ): ItemOutcome {
        // Pre-flight size enforcement BEFORE touching disk staging
        if (item.sizeBytes <= 0L || item.sizeBytes > maxAllowedBytes) {
            val reason = if (item.sizeBytes <= 0L) {
                "Invalid video size (${item.sizeBytes} bytes)"
            } else {
                "File exceeds Telegram limit (${item.sizeBytes} bytes > $maxAllowedBytes bytes)"
            }
            store.markFailed(item.id, "PERMANENT_FILE_TOO_LARGE", reason, incrementRetry = false)
            store.recordActivity(item.id, "FAILED", "${item.fileName}: $reason")
            return ItemOutcome.FAILED
        }

        val retryPolicy = BackoffRetryPolicy(
            maxRetries = settings.maxRetries,
            baseDelayMs = settings.baseRetryDelayMs,
            maxDelayMs = settings.maxRetryDelayMs,
            maxFloodWaitSeconds = settings.floodWaitMaxSeconds,
        )

        // Stage file into app-private isolated job directory
        var staged: StagedMediaResult? = null
        var stageAttempt = 0
        while (staged == null) {
            try {
                store.transitionToDownloading(item.id)
                store.recordActivity(item.id, "STAGE_START", "Staging ${item.fileName}")
                val startedAtMs = clock.nowMs()
                _progress.value = UploadProgressSnapshot(
                    isRunning = true,
                    phase = EnginePhase.STAGING,
                    currentItemId = item.id,
                    currentFileName = item.fileName,
                    currentRelativePath = item.relativePath,
                    currentBytesTransferred = 0L,
                    currentTotalBytes = item.sizeBytes,
                    retryAttempt = stageAttempt,
                    maxRetries = retryPolicy.maxRetries,
                    processedInRun = index,
                    totalInRun = total,
                    statusMessage = "Staging ${item.fileName} (${index + 1}/$total)",
                )
                staged = mediaStage.stageVideoCopy(item) { copied, expected ->
                    val elapsedSec = max(0.25, (clock.nowMs() - startedAtMs) / 1000.0)
                    val speed = copied / elapsedSec
                    val eta = if (speed > 0.0) ((expected - copied) / speed).toLong().coerceAtLeast(0L) else null
                    _progress.value = _progress.value.copy(
                        currentBytesTransferred = copied,
                        currentTotalBytes = expected,
                        currentSpeedBytesPerSec = speed,
                        etaSeconds = eta,
                    )
                }
                store.updateStagedMetadata(item.id, staged.stagedFilePath, staged.contentHash)
                store.recordActivity(item.id, "STAGE_DONE", "Verified staged copy for ${item.fileName}")
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    runCatching {
                        mediaStage.deleteStagedFileAndJobDir(null, item.id)
                        store.transitionDownloadingBackToPending(item.id, "Staging cancelled by user")
                    }
                }
                return ItemOutcome.STOPPED
            } catch (err: Throwable) {
                val classified = errorClassifier.classifyStagingError(err)
                if (classified is ClassifiedError.Permanent || stageAttempt >= retryPolicy.maxRetries) {
                    store.markFailed(item.id, classified.code, classified.message, incrementRetry = true)
                    store.recordActivity(item.id, "FAILED", "${item.fileName}: ${classified.message}")
                    return ItemOutcome.FAILED
                }
                val delayMs = retryPolicy.computeDelayMs(stageAttempt)
                stageAttempt++
                _progress.value = _progress.value.copy(
                    phase = EnginePhase.WAITING_RETRY_OR_FLOOD,
                    retryAttempt = stageAttempt,
                    statusMessage = "Staging error on ${item.fileName}; retrying in ${delayMs / 1000L}s",
                )
                delay(delayMs)
                // Re-prepare clean state before retrying staging loop
                runCatching { store.transitionDownloadingBackToPending(item.id, classified.message) }
            }
        }

        val verifiedStage = staged!!

        // Layer 2 Deduplication: Content hash match against previously UPLOADED item
        if (settings.deduplicateByContentHash) {
            val contentDup = store.findUploadedByContentHash(verifiedStage.contentHash)
            if (contentDup != null &&
                contentDup.id != item.id &&
                contentDup.telegramMessageId != null &&
                contentDup.targetChannelId == channelId
            ) {
                withContext(NonCancellable) {
                    store.commitUploadedBeforeCleanup(
                        id = item.id,
                        messageId = contentDup.telegramMessageId!!,
                        channelId = channelId,
                        channelLabel = channelLabel,
                        captionSent = contentDup.captionSent,
                        contentHash = verifiedStage.contentHash,
                    )
                    store.recordActivity(
                        item.id,
                        "UPLOAD_CONFIRMED",
                        "${item.fileName} matched uploaded duplicate content (msg ${contentDup.telegramMessageId})",
                    )
                    finalizeCleanupAfterCommit(item.id, verifiedStage.stagedFilePath)
                }
                return ItemOutcome.DEDUP_MATCHED
            }
        }

        // Layer 3 Deduplication: Pre-send Telegram channel marker history check
        val existingOnTelegram = try {
            telegram.findMessageByMarker(channelId, item.uploadMarker, TelegramLimits.HISTORY_SCAN_LIMIT)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                runCatching { store.transitionDownloadingBackToPending(item.id, "Cancelled during channel pre-check") }
            }
            return ItemOutcome.STOPPED
        } catch (err: Throwable) {
            val msg = "Pre-upload channel history check failed (${err.message}); refusing blind upload."
            store.markFailed(item.id, "HISTORY_CHECK_FAILED", msg, incrementRetry = true)
            store.recordActivity(item.id, "FAILED", "${item.fileName}: $msg")
            return ItemOutcome.FAILED
        }

        if (existingOnTelegram != null) {
            withContext(NonCancellable) {
                store.commitUploadedBeforeCleanup(
                    id = item.id,
                    messageId = existingOnTelegram.messageId,
                    channelId = channelId,
                    channelLabel = channelLabel,
                    captionSent = existingOnTelegram.captionText,
                    contentHash = verifiedStage.contentHash,
                )
                store.recordActivity(
                    item.id,
                    "RECONCILED",
                    "${item.fileName} already existed on channel (msg ${existingOnTelegram.messageId}); adopted safely",
                )
                finalizeCleanupAfterCommit(item.id, verifiedStage.stagedFilePath)
            }
            return ItemOutcome.DEDUP_MATCHED
        }

        // Transition DOWNLOADING -> UPLOADING BEFORE issuing Telegram send call
        store.transitionDownloadingToUploading(
            id = item.id,
            stagedFilePath = verifiedStage.stagedFilePath,
            contentHash = verifiedStage.contentHash,
            channelId = channelId,
            channelLabel = channelLabel,
        )
        store.recordActivity(item.id, "UPLOAD_START", "Uploading ${item.fileName} (${item.uploadMarker})")

        val caption = CaptionMarkerFormatter.buildCaption(item.fileName, item.uploadMarker)
        var floodWaitsUsed = 0

        while (true) {
            val sendStartMs = clock.nowMs()
            _progress.value = UploadProgressSnapshot(
                isRunning = true,
                phase = EnginePhase.UPLOADING,
                currentItemId = item.id,
                currentFileName = item.fileName,
                currentRelativePath = item.relativePath,
                currentBytesTransferred = 0L,
                currentTotalBytes = verifiedStage.sizeBytes,
                retryAttempt = floodWaitsUsed,
                maxRetries = retryPolicy.maxRetries,
                processedInRun = index,
                totalInRun = total,
                statusMessage = "Uploading ${item.fileName} (${index + 1}/$total)",
            )

            try {
                val sendResult = telegram.sendVideo(
                    chatId = channelId,
                    stagedFilePath = verifiedStage.stagedFilePath,
                    caption = caption,
                    durationSeconds = verifiedStage.durationSeconds,
                    width = verifiedStage.width,
                    height = verifiedStage.height,
                    onUploadProgress = { uploadedBytes, totalBytes ->
                        val elapsedSec = max(0.25, (clock.nowMs() - sendStartMs) / 1000.0)
                        val speed = uploadedBytes / elapsedSec
                        val eta = if (speed > 0.0) ((totalBytes - uploadedBytes) / speed).toLong().coerceAtLeast(0L) else null
                        _progress.value = _progress.value.copy(
                            currentBytesTransferred = uploadedBytes,
                            currentTotalBytes = totalBytes,
                            currentSpeedBytesPerSec = speed,
                            etaSeconds = eta,
                        )
                    },
                )

                if (sendResult.messageId <= 0L) {
                    throw AmbiguousUploadException("Telegram did not return a valid positive message ID")
                }

                // STRICT CRITICAL INVARIANT:
                // Commit UPLOADED in Room BEFORE attempting staged file deletion!
                withContext(NonCancellable) {
                    store.commitUploadedBeforeCleanup(
                        id = item.id,
                        messageId = sendResult.messageId,
                        channelId = channelId,
                        channelLabel = channelLabel,
                        captionSent = sendResult.captionSent,
                        contentHash = verifiedStage.contentHash,
                    )
                    store.recordActivity(
                        item.id,
                        "UPLOAD_CONFIRMED",
                        "Uploaded ${item.fileName} (msg ${sendResult.messageId})",
                    )
                    finalizeCleanupAfterCommit(item.id, verifiedStage.stagedFilePath)
                }
                return ItemOutcome.UPLOADED
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    store.markAmbiguous(
                        id = item.id,
                        errorCode = "CANCELLED_MID_UPLOAD",
                        errorMessage = "Upload stopped while sending to Telegram; staged file preserved until channel verification.",
                        channelId = channelId,
                        channelLabel = channelLabel,
                    )
                    store.recordActivity(
                        item.id,
                        "AMBIGUOUS_MARKED",
                        "${item.fileName} marked AMBIGUOUS after cancellation during send",
                    )
                }
                return ItemOutcome.STOPPED
            } catch (err: Throwable) {
                when (val classified = errorClassifier.classifyUploadSendError(err)) {
                    is ClassifiedError.FloodWait -> {
                        if (classified.waitSeconds > settings.floodWaitMaxSeconds || floodWaitsUsed >= retryPolicy.maxFloodWaits) {
                            val nextRetryAt = clock.nowMs() + retryPolicy.floodWaitSleepMs(classified.waitSeconds)
                            store.markFailed(
                                id = item.id,
                                errorCode = "FLOOD_WAIT_LIMIT",
                                errorMessage = "Telegram FloodWait (${classified.waitSeconds}s) exceeded configured ceiling.",
                                incrementRetry = false,
                                nextRetryAtMs = nextRetryAt,
                            )
                            store.recordActivity(item.id, "FLOOD_WAIT", "${item.fileName}: FloodWait ${classified.waitSeconds}s too long; paused item safely")
                            return ItemOutcome.FAILED
                        }
                        floodWaitsUsed++
                        val sleepSeconds = classified.waitSeconds + 1L
                        store.recordActivity(item.id, "FLOOD_WAIT", "FloodWait ${classified.waitSeconds}s before retrying ${item.fileName}")
                        for (remaining in sleepSeconds downTo 1L) {
                            if (stopRequested.get()) {
                                store.markFailed(
                                    id = item.id,
                                    errorCode = "STOPPED_DURING_FLOOD_WAIT",
                                    errorMessage = "Stopped while waiting for Telegram rate limit.",
                                    incrementRetry = false,
                                )
                                return ItemOutcome.STOPPED
                            }
                            _progress.value = _progress.value.copy(
                                phase = EnginePhase.WAITING_RETRY_OR_FLOOD,
                                floodWaitRemainingSeconds = remaining,
                                statusMessage = "Telegram FloodWait: resuming ${item.fileName} in ${remaining}s",
                            )
                            delay(1_000L)
                        }
                    }

                    is ClassifiedError.Permanent -> {
                        store.markFailed(
                            id = item.id,
                            errorCode = classified.code,
                            errorMessage = classified.message,
                            incrementRetry = false,
                        )
                        store.recordActivity(item.id, "FAILED", "${item.fileName}: ${classified.message}")
                        return ItemOutcome.FAILED
                    }

                    is ClassifiedError.AmbiguousSend,
                    is ClassifiedError.Transient -> {
                        // Conservative duplicate-prevention rule: any network/timeout/uncertain failure after send call starts
                        // goes straight to AMBIGUOUS with staged file retained — NEVER blind retry!
                        store.markAmbiguous(
                            id = item.id,
                            errorCode = classified.code,
                            errorMessage = classified.message,
                            channelId = channelId,
                            channelLabel = channelLabel,
                        )
                        store.recordActivity(item.id, "AMBIGUOUS_MARKED", "${item.fileName}: ${classified.message}")
                        return ItemOutcome.AMBIGUOUS
                    }
                }
            }
        }
    }

    /**
     * Only invoked AFTER `commitUploadedBeforeCleanup` has committed `UPLOADED` in Room.
     * Any IO failure here logs a warning and keeps `UPLOADED` intact.
     */
    private suspend fun finalizeCleanupAfterCommit(itemId: Long, stagedFilePath: String) {
        val cleanupSucceeded = runCatching {
            mediaStage.deleteStagedFileAndJobDir(stagedFilePath, itemId)
        }.onFailure { err ->
            logger.warn(TAG, "Post-commit temp cleanup failed for item=$itemId", err)
            runCatching {
                store.recordActivity(
                    itemId,
                    "CLEANUP_WARNING",
                    "Video uploaded safely, but temp cleanup failed: ${err.message}",
                )
            }
        }.getOrDefault(false)

        if (cleanupSucceeded) {
            runCatching { store.markTempCleaned(itemId) }
        } else {
            runCatching {
                store.recordActivity(
                    itemId,
                    "CLEANUP_WARNING",
                    "Uploaded item #$itemId still has temporary artifact at $stagedFilePath",
                )
            }
        }
    }

    companion object {
        private const val TAG = "SequentialUploadEngine"
    }
}

@Singleton
class ReconcileAmbiguousEngine @Inject constructor(
    private val store: UploadStoreGateway,
    private val telegram: TelegramGateway,
    private val mediaStage: MediaStageGateway,
    private val logger: RedactingLogger,
) {
    /**
     * Checks Telegram channel history (up to HISTORY_SCAN_LIMIT) for `[vid:...]`:
     * - If found: adopts confirmed message ID and cleans staged file AFTER commit.
     * - If verified absent (`null`): leaves status untouched until caller decides whether to confirm requeue.
     * - If lookup fails: returns `ChannelCheckFailed` without losing AMBIGUOUS quarantine.
     */
    suspend fun checkChannelForAmbiguousItem(
        itemId: Long,
        fallbackChannelId: Long?,
        fallbackChannelLabel: String?,
    ): ReconciliationOutcome {
        val item = store.getById(itemId)
            ?: return ReconciliationOutcome.ChannelCheckFailed("Item #$itemId no longer exists")
        val targetChannelId = item.targetChannelId ?: fallbackChannelId
            ?: return ReconciliationOutcome.ChannelCheckFailed("No Telegram channel associated with this upload")

        return try {
            val match = telegram.findMessageByMarker(
                chatId = targetChannelId,
                marker = item.uploadMarker,
                limit = TelegramLimits.HISTORY_SCAN_LIMIT,
            )
            if (match != null) {
                store.commitUploadedBeforeCleanup(
                    id = item.id,
                    messageId = match.messageId,
                    channelId = targetChannelId,
                    channelLabel = item.targetChannelLabel ?: fallbackChannelLabel,
                    captionSent = match.captionText,
                    contentHash = item.contentHash,
                )
                store.recordActivity(
                    item.id,
                    "RECONCILED",
                    "Verified ${item.fileName} on Telegram (msg ${match.messageId})",
                )
                item.stagedFilePath?.let { path ->
                    val cleaned = runCatching { mediaStage.deleteStagedFileAndJobDir(path, item.id) }
                        .onFailure { logger.warn("Reconcile", "Post-reconcile cleanup failed", it) }
                        .getOrDefault(false)
                    if (cleaned) {
                        runCatching { store.markTempCleaned(item.id) }
                    }
                }
                ReconciliationOutcome.MatchedOnTelegram(match.messageId)
            } else {
                ReconciliationOutcome.ConfirmedMissingFromChannel
            }
        } catch (t: Throwable) {
            ReconciliationOutcome.ChannelCheckFailed(t.message ?: "Failed querying Telegram history")
        }
    }

    suspend fun applyManualDecision(
        itemId: Long,
        decision: ReconciliationDecision,
        manualMessageId: Long? = null,
        fallbackChannelId: Long? = null,
        fallbackChannelLabel: String? = null,
    ): ReconciliationOutcome {
        val item = store.getById(itemId)
            ?: return ReconciliationOutcome.ChannelCheckFailed("Item #$itemId not found")
        return when (decision) {
            ReconciliationDecision.MARK_UPLOADED_MANUAL -> {
                val msgId = (manualMessageId ?: 0L).takeIf { it > 0L }
                    ?: return ReconciliationOutcome.ChannelCheckFailed("Positive Telegram message ID is required")
                store.markUploadedManuallyFromAmbiguous(
                    id = item.id,
                    messageId = msgId,
                    channelId = item.targetChannelId ?: fallbackChannelId,
                    channelLabel = item.targetChannelLabel ?: fallbackChannelLabel,
                )
                store.recordActivity(item.id, "RECONCILED", "Marked ${item.fileName} uploaded manually (msg $msgId)")
                item.stagedFilePath?.let { path ->
                    if (runCatching { mediaStage.deleteStagedFileAndJobDir(path, item.id) }.getOrDefault(false)) {
                        runCatching { store.markTempCleaned(item.id) }
                    }
                }
                ReconciliationOutcome.UpdatedManually(UploadStatus.UPLOADED)
            }

            ReconciliationDecision.CONFIRMED_MISSING_REQUEUE -> {
                store.confirmSafeRequeueFromAmbiguous(
                    id = item.id,
                    reason = "User verified absence on channel and confirmed safe requeue",
                )
                store.recordActivity(item.id, "RECONCILED", "Requeued ${item.fileName} after safe absence confirmation")
                ReconciliationOutcome.UpdatedManually(UploadStatus.PENDING)
            }
        }
    }
}
