package com.suraj.telethonuploader.domain.upload

import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.domain.model.EnginePhase
import com.suraj.telethonuploader.domain.model.QueueSortOrder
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    val pausedForNetwork: Boolean = false,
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
    private val progressLock = Any()
    private val pauseAfterCurrentRequested = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var activeExecutionJob: Job? = null

    @Volatile
    private var preStageJob: Job? = null

    private var foregroundItemId: Long? = null
    private var latestBackgroundStaging: StagingSnapshot? = null

    private val _progress = MutableStateFlow(UploadProgressSnapshot())
    val progress: StateFlow<UploadProgressSnapshot> = _progress.asStateFlow()

    val isRunning: Boolean
        get() = runMutex.isLocked

    fun requestPauseAfterCurrent() {
        pauseAfterCurrentRequested.set(true)
        preStageJob?.cancel(CancellationException("User requested pause after current"))
        synchronized(progressLock) {
            latestBackgroundStaging = null
            val current = _progress.value
            if (current.isRunning) {
                _progress.value = current.copy(
                    phase = EnginePhase.PAUSING_AFTER_CURRENT,
                    statusMessage = "Finishing current upload before pausing...",
                    nextStagingFileName = null,
                    nextStagingBytes = 0L,
                    nextStagingTotalBytes = 0L,
                )
            }
        }
    }

    fun requestStopNow() {
        stopRequested.set(true)
        preStageJob?.cancel(CancellationException("User requested stop"))
        activeExecutionJob?.cancel(CancellationException("User requested stop"))
        synchronized(progressLock) {
            latestBackgroundStaging = null
            val current = _progress.value
            if (current.isRunning) {
                _progress.value = current.copy(
                    phase = EnginePhase.STOPPING,
                    statusMessage = "Stopping upload safely...",
                    nextStagingFileName = null,
                    nextStagingBytes = 0L,
                    nextStagingTotalBytes = 0L,
                )
            }
        }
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
        var pausedForNetwork = false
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
                return EngineRunSummary(pausedForNetwork = true, failureReason = msg)
            }

            val activeRoot = store.getActiveScanRoot()
            val channelId = activeRoot?.targetChannelId ?: settings.selectedChannelId
            val channelLabel = activeRoot?.targetChannelLabel ?: settings.selectedChannelTitle
            if (channelId == null) {
                val msg = "No target Telegram channel configured."
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.FAILED,
                    statusMessage = msg,
                    lastError = msg,
                )
                return EngineRunSummary(pausedForNetwork = true, failureReason = msg)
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
                return EngineRunSummary(pausedForNetwork = true, failureReason = msg)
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
                return EngineRunSummary(pausedForNetwork = true, failureReason = msg)
            }

            val isPremium = settings.forcePremiumOverride ?: account.isPremium
            val maxAllowedBytes = TelegramLimits.maxUploadBytes(isPremium)
            val rawCandidates = store.listRunCandidates(includeFailed = options.includeFailed)
            val candidates = sortCandidates(rawCandidates, settings.queueSortOrder)
            val remainingQueueBytesCounter = AtomicLong(candidates.sumOf { it.sizeBytes.coerceAtLeast(0L) })

            if (candidates.isEmpty()) {
                _progress.value = UploadProgressSnapshot(
                    isRunning = false,
                    phase = EnginePhase.COMPLETED,
                    statusMessage = "No pending videos in queue.",
                )
                return EngineRunSummary(totalConsidered = 0)
            }

            synchronized(progressLock) {
                foregroundItemId = null
                latestBackgroundStaging = null
                _progress.value = _progress.value.copy(
                    totalInRun = candidates.size,
                    processedInRun = 0,
                    statusMessage = "Processing ${candidates.size} queued video(s)...",
                )
            }

            val retryPolicy = BackoffRetryPolicy(
                maxRetries = settings.maxRetries,
                baseDelayMs = settings.baseRetryDelayMs,
                maxDelayMs = settings.maxRetryDelayMs,
                maxFloodWaitSeconds = settings.floodWaitMaxSeconds,
            )

            // 1-item lookahead pipeline:
            // Producer stages item N+1 on disk while consumer uploads item N over the network.
            // RENDEZVOUS capacity ensures at most 1 staged lookahead item sits ahead of the uploader.
            val stageChannel = Channel<PipelineItem>(capacity = Channel.RENDEZVOUS)
            val reservationMutex = Mutex()
            val diskReservations = MutableStateFlow<Map<Long, Long>>(emptyMap())

            suspend fun reserveDisk(itemId: Long, sizeBytes: Long) {
                diskReservations.first { reserved ->
                    val used = reserved.values.sum()
                    used == 0L || used + sizeBytes <= settings.maxStagingCapBytes
                }
                reservationMutex.withLock {
                    diskReservations.value = diskReservations.value + (itemId to sizeBytes)
                }
            }

            suspend fun releaseDisk(itemId: Long) {
                reservationMutex.withLock {
                    diskReservations.value = diskReservations.value - itemId
                }
            }

            coroutineScope {
                val stagerJob = launch {
                    try {
                        for ((index, candidate) in candidates.withIndex()) {
                            if (stopRequested.get() || pauseAfterCurrentRequested.get() || !canTransferNow()) {
                                break
                            }

                            val item = store.getById(candidate.id) ?: continue
                            if (item.status == UploadStatus.UPLOADED) continue
                            if (item.status == UploadStatus.AMBIGUOUS) {
                                stageChannel.send(PipelineItem.Outcome(index, ItemOutcome.AMBIGUOUS, item.sizeBytes))
                                continue
                            }

                            // Pre-flight size enforcement BEFORE reserving disk or touching staging
                            if (item.sizeBytes <= 0L || item.sizeBytes > maxAllowedBytes) {
                                val reason = if (item.sizeBytes <= 0L) {
                                    "Invalid video size (${item.sizeBytes} bytes)"
                                } else {
                                    "File exceeds Telegram limit (${item.sizeBytes} bytes > $maxAllowedBytes bytes)"
                                }
                                store.markFailed(item.id, "PERMANENT_FILE_TOO_LARGE", reason, incrementRetry = false)
                                store.recordActivity(item.id, "FAILED", "${item.fileName}: $reason")
                                stageChannel.send(PipelineItem.Outcome(index, ItemOutcome.FAILED, item.sizeBytes))
                                continue
                            }

                            reserveDisk(item.id, item.sizeBytes)

                            val stageResult = try {
                                stageCandidateItem(
                                    item = item,
                                    index = index,
                                    total = candidates.size,
                                    retryPolicy = retryPolicy,
                                )
                            } catch (cancel: CancellationException) {
                                withContext(NonCancellable) {
                                    releaseDisk(item.id)
                                }
                                throw cancel
                            }

                            when (stageResult) {
                                is StageAttemptOutcome.Staged -> {
                                    try {
                                        stageChannel.send(
                                            PipelineItem.Ready(
                                                item = item,
                                                index = index,
                                                staged = stageResult.staged,
                                            )
                                        )
                                    } catch (cancel: CancellationException) {
                                        withContext(NonCancellable) {
                                            rollbackStagedItem(
                                                itemId = item.id,
                                                stagedFilePath = stageResult.staged.stagedFilePath,
                                                reason = "Staging cancelled before upload started",
                                            )
                                            releaseDisk(item.id)
                                        }
                                        throw cancel
                                    }
                                }
                                StageAttemptOutcome.Failed -> {
                                    withContext(NonCancellable) {
                                        releaseDisk(item.id)
                                    }
                                    stageChannel.send(PipelineItem.Outcome(index, ItemOutcome.FAILED, item.sizeBytes))
                                }
                                StageAttemptOutcome.Stopped -> {
                                    withContext(NonCancellable) {
                                        releaseDisk(item.id)
                                    }
                                    break
                                }
                            }
                        }
                    } finally {
                        clearBackgroundStagingProgress()
                        stageChannel.close()
                    }
                }
                preStageJob = stagerJob

                try {
                    for (pipelineItem in stageChannel) {
                        if (stopRequested.get()) {
                            if (pipelineItem is PipelineItem.Ready) {
                                withContext(NonCancellable) {
                                    rollbackStagedItem(pipelineItem.item.id, pipelineItem.staged.stagedFilePath, "Stopped before upload")
                                    releaseDisk(pipelineItem.item.id)
                                }
                            }
                            stoppedByUser = true
                            break
                        }
                        if (pauseAfterCurrentRequested.get()) {
                            if (pipelineItem is PipelineItem.Ready) {
                                withContext(NonCancellable) {
                                    rollbackStagedItem(pipelineItem.item.id, pipelineItem.staged.stagedFilePath, "Paused before upload")
                                    releaseDisk(pipelineItem.item.id)
                                }
                            }
                            pausedByUser = true
                            break
                        }
                        if (!canTransferNow()) {
                            if (pipelineItem is PipelineItem.Ready) {
                                withContext(NonCancellable) {
                                    rollbackStagedItem(pipelineItem.item.id, pipelineItem.staged.stagedFilePath, "Network constraint unmet before upload")
                                    releaseDisk(pipelineItem.item.id)
                                }
                            }
                            pausedForNetwork = true
                            synchronized(progressLock) {
                                _progress.value = _progress.value.copy(
                                    statusMessage = "Network constraint unmet; stopping safely."
                                )
                            }
                            break
                        }

                        val outcome = when (pipelineItem) {
                            is PipelineItem.Outcome -> {
                                remainingQueueBytesCounter.addAndGet(-pipelineItem.sizeBytes.coerceAtLeast(0L))
                                pipelineItem.outcome
                            }
                            is PipelineItem.Ready -> {
                                val itemJob = Job(kotlin.coroutines.coroutineContext[Job])
                                activeExecutionJob = itemJob
                                setForegroundItem(pipelineItem.item.id)
                                try {
                                    withContext(itemJob) {
                                        processPreparedItem(
                                            item = pipelineItem.item,
                                            verifiedStage = pipelineItem.staged,
                                            index = pipelineItem.index,
                                            total = candidates.size,
                                            channelId = channelId,
                                            channelLabel = channelLabel,
                                            retryPolicy = retryPolicy,
                                            settings = settings,
                                            remainingQueueBytesCounter = remainingQueueBytesCounter,
                                        )
                                    }
                                } catch (cancel: CancellationException) {
                                    if (stopRequested.get()) ItemOutcome.STOPPED else throw cancel
                                } finally {
                                    activeExecutionJob = null
                                    itemJob.cancel()
                                    remainingQueueBytesCounter.addAndGet(-pipelineItem.item.sizeBytes.coerceAtLeast(0L))
                                    withContext(NonCancellable) {
                                        clearForegroundItem(pipelineItem.item.id, total = candidates.size, maxRetries = retryPolicy.maxRetries)
                                        releaseDisk(pipelineItem.item.id)
                                    }
                                }
                            }
                        }

                        when (outcome) {
                            ItemOutcome.UPLOADED -> uploaded++
                            ItemOutcome.DEDUP_MATCHED -> dedupSkipped++
                            ItemOutcome.FAILED -> failed++
                            ItemOutcome.AMBIGUOUS -> ambiguous++
                            ItemOutcome.STOPPED -> {
                                stoppedByUser = true
                                stagerJob.cancel(CancellationException("Upload stopped"))
                                break
                            }
                        }

                        if (stopRequested.get()) {
                            stoppedByUser = true
                            stagerJob.cancel(CancellationException("User requested stop"))
                            break
                        }
                        if (pauseAfterCurrentRequested.get()) {
                            pausedByUser = true
                            stagerJob.cancel(CancellationException("User requested pause after current"))
                            break
                        }
                        if (!canTransferNow()) {
                            pausedForNetwork = true
                            stagerJob.cancel(CancellationException("Network constraint unmet"))
                            synchronized(progressLock) {
                                _progress.value = _progress.value.copy(
                                    statusMessage = "Network constraint unmet; stopping safely."
                                )
                            }
                            break
                        }
                    }
                } finally {
                    if (stagerJob.isActive) {
                        stagerJob.cancel(CancellationException("Upload loop finished"))
                    }
                    withContext(NonCancellable) {
                        stagerJob.join()
                    }
                    preStageJob = null
                }
            }

            if (stopRequested.get()) {
                stoppedByUser = true
            } else if (pauseAfterCurrentRequested.get()) {
                pausedByUser = true
            }

            val finalPhase = when {
                stoppedByUser -> EnginePhase.IDLE
                pausedByUser || pausedForNetwork -> EnginePhase.PAUSED
                else -> EnginePhase.COMPLETED
            }
            val summaryText = when {
                pausedForNetwork -> "Paused for network constraints after $uploaded upload(s)"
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
                pausedForNetwork = pausedForNetwork,
                stoppedByUser = stoppedByUser,
            )
        } finally {
            activeExecutionJob = null
            preStageJob = null
            synchronized(progressLock) {
                foregroundItemId = null
                latestBackgroundStaging = null
            }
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

    private sealed interface PipelineItem {
        data class Ready(
            val item: UploadItem,
            val index: Int,
            val staged: StagedMediaResult,
        ) : PipelineItem

        data class Outcome(
            val index: Int,
            val outcome: ItemOutcome,
            val sizeBytes: Long = 0L,
        ) : PipelineItem
    }

    private sealed interface StageAttemptOutcome {
        data class Staged(val staged: StagedMediaResult) : StageAttemptOutcome
        data object Failed : StageAttemptOutcome
        data object Stopped : StageAttemptOutcome
    }

    private data class StagingSnapshot(
        val itemId: Long,
        val fileName: String,
        val relativePath: String,
        val index: Int,
        val copiedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Double,
        val etaSeconds: Long?,
        val retryAttempt: Int,
    )

    private fun setForegroundItem(itemId: Long) {
        synchronized(progressLock) {
            foregroundItemId = itemId
            if (latestBackgroundStaging?.itemId == itemId) {
                latestBackgroundStaging = null
                _progress.value = _progress.value.copy(
                    nextStagingFileName = null,
                    nextStagingBytes = 0L,
                    nextStagingTotalBytes = 0L,
                )
            }
        }
    }

    private fun clearForegroundItem(itemId: Long, total: Int, maxRetries: Int) {
        synchronized(progressLock) {
            if (foregroundItemId != itemId) return
            foregroundItemId = null
            val bg = latestBackgroundStaging
            if (bg != null) {
                _progress.value = UploadProgressSnapshot(
                    isRunning = true,
                    phase = if (pauseAfterCurrentRequested.get()) EnginePhase.PAUSING_AFTER_CURRENT else EnginePhase.STAGING,
                    currentItemId = bg.itemId,
                    currentFileName = bg.fileName,
                    currentRelativePath = bg.relativePath,
                    currentBytesTransferred = bg.copiedBytes,
                    currentTotalBytes = bg.totalBytes,
                    currentSpeedBytesPerSec = bg.speedBytesPerSec,
                    etaSeconds = bg.etaSeconds,
                    retryAttempt = bg.retryAttempt,
                    maxRetries = maxRetries,
                    processedInRun = bg.index,
                    totalInRun = total,
                    statusMessage = "Staging ${bg.fileName} (${bg.index + 1}/$total)",
                )
            }
        }
    }

    private fun clearBackgroundStagingProgress() {
        synchronized(progressLock) {
            latestBackgroundStaging = null
            if (foregroundItemId != null) {
                _progress.value = _progress.value.copy(
                    nextStagingFileName = null,
                    nextStagingBytes = 0L,
                    nextStagingTotalBytes = 0L,
                )
            }
        }
    }

    private fun updateStagingProgress(snapshot: StagingSnapshot, total: Int, maxRetries: Int) {
        synchronized(progressLock) {
            latestBackgroundStaging = snapshot
            if (foregroundItemId == null) {
                _progress.value = UploadProgressSnapshot(
                    isRunning = true,
                    phase = EnginePhase.STAGING,
                    currentItemId = snapshot.itemId,
                    currentFileName = snapshot.fileName,
                    currentRelativePath = snapshot.relativePath,
                    currentBytesTransferred = snapshot.copiedBytes,
                    currentTotalBytes = snapshot.totalBytes,
                    currentSpeedBytesPerSec = snapshot.speedBytesPerSec,
                    etaSeconds = snapshot.etaSeconds,
                    retryAttempt = snapshot.retryAttempt,
                    maxRetries = maxRetries,
                    processedInRun = snapshot.index,
                    totalInRun = total,
                    statusMessage = "Staging ${snapshot.fileName} (${snapshot.index + 1}/$total)",
                )
            } else {
                _progress.value = _progress.value.copy(
                    nextStagingFileName = snapshot.fileName,
                    nextStagingBytes = snapshot.copiedBytes,
                    nextStagingTotalBytes = snapshot.totalBytes,
                )
            }
        }
    }

    private suspend fun rollbackStagedItem(itemId: Long, stagedFilePath: String?, reason: String) {
        runCatching {
            mediaStage.deleteStagedFileAndJobDir(stagedFilePath, itemId)
            store.transitionDownloadingBackToPending(itemId, reason)
        }
    }

    private suspend fun stageCandidateItem(
        item: UploadItem,
        index: Int,
        total: Int,
        retryPolicy: BackoffRetryPolicy,
    ): StageAttemptOutcome {
        var stageAttempt = 0
        while (true) {
            try {
                store.transitionToDownloading(item.id)
                store.recordActivity(item.id, "STAGE_START", "Staging ${item.fileName}")
                val startedAtMs = clock.nowMs()
                updateStagingProgress(
                    snapshot = StagingSnapshot(
                        itemId = item.id,
                        fileName = item.fileName,
                        relativePath = item.relativePath,
                        index = index,
                        copiedBytes = 0L,
                        totalBytes = item.sizeBytes,
                        speedBytesPerSec = 0.0,
                        etaSeconds = null,
                        retryAttempt = stageAttempt,
                    ),
                    total = total,
                    maxRetries = retryPolicy.maxRetries,
                )
                val staged = mediaStage.stageVideoCopy(item) { copied, expected ->
                    val elapsedSec = max(0.25, (clock.nowMs() - startedAtMs) / 1000.0)
                    val speed = copied / elapsedSec
                    val eta = if (speed > 0.0) ((expected - copied) / speed).toLong().coerceAtLeast(0L) else null
                    updateStagingProgress(
                        snapshot = StagingSnapshot(
                            itemId = item.id,
                            fileName = item.fileName,
                            relativePath = item.relativePath,
                            index = index,
                            copiedBytes = copied,
                            totalBytes = expected,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            retryAttempt = stageAttempt,
                        ),
                        total = total,
                        maxRetries = retryPolicy.maxRetries,
                    )
                }
                store.updateStagedMetadata(item.id, staged.stagedFilePath, staged.contentHash)
                store.recordActivity(item.id, "STAGE_DONE", "Verified staged copy for ${item.fileName}")
                return StageAttemptOutcome.Staged(staged)
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    rollbackStagedItem(item.id, null, "Staging cancelled by user")
                    synchronized(progressLock) {
                        if (latestBackgroundStaging?.itemId == item.id) {
                            latestBackgroundStaging = null
                        }
                    }
                }
                return StageAttemptOutcome.Stopped
            } catch (err: Throwable) {
                val classified = errorClassifier.classifyStagingError(err)
                if (classified is ClassifiedError.Permanent || stageAttempt >= retryPolicy.maxRetries) {
                    store.markFailed(item.id, classified.code, classified.message, incrementRetry = true)
                    store.recordActivity(item.id, "FAILED", "${item.fileName}: ${classified.message}")
                    synchronized(progressLock) {
                        if (latestBackgroundStaging?.itemId == item.id) {
                            latestBackgroundStaging = null
                        }
                    }
                    return StageAttemptOutcome.Failed
                }
                val delayMs = retryPolicy.computeDelayMs(stageAttempt)
                stageAttempt++
                synchronized(progressLock) {
                    if (foregroundItemId == null) {
                        _progress.value = _progress.value.copy(
                            phase = EnginePhase.WAITING_RETRY_OR_FLOOD,
                            retryAttempt = stageAttempt,
                            statusMessage = "Staging error on ${item.fileName}; retrying in ${delayMs / 1000L}s",
                        )
                    }
                }
                delay(delayMs)
                runCatching { store.transitionDownloadingBackToPending(item.id, classified.message) }
            }
        }
    }

    private fun sortCandidates(items: List<UploadItem>, sortOrder: QueueSortOrder): List<UploadItem> {
        val comparator = when (sortOrder) {
            QueueSortOrder.DEFAULT_OLDEST_FIRST -> compareByDescending<UploadItem> { it.priorityOrder }
                .thenBy { it.createdAtMs }
                .thenBy { it.id }
            QueueSortOrder.NEWEST_FIRST -> compareByDescending<UploadItem> { it.priorityOrder }
                .thenByDescending { it.createdAtMs }
                .thenByDescending { it.id }
            QueueSortOrder.NAME_ASC -> compareByDescending<UploadItem> { it.priorityOrder }
                .thenBy { it.fileName.lowercase() }
                .thenBy { it.id }
            QueueSortOrder.SIZE_ASC -> compareByDescending<UploadItem> { it.priorityOrder }
                .thenBy { it.sizeBytes }
                .thenBy { it.id }
            QueueSortOrder.SIZE_DESC -> compareByDescending<UploadItem> { it.priorityOrder }
                .thenByDescending { it.sizeBytes }
                .thenBy { it.id }
        }
        return items.sortedWith(comparator)
    }

    private suspend fun processPreparedItem(
        item: UploadItem,
        verifiedStage: StagedMediaResult,
        index: Int,
        total: Int,
        channelId: Long,
        channelLabel: String?,
        retryPolicy: BackoffRetryPolicy,
        settings: UploadSettings,
        remainingQueueBytesCounter: AtomicLong,
    ): ItemOutcome {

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
                    cleanupImportedSourceCopy(item)
                }
                return ItemOutcome.DEDUP_MATCHED
            }
        }

        // Layer 3 Deduplication: Pre-send Telegram channel marker history check
        val existingOnTelegram = try {
            telegram.findMessageByMarker(channelId, item.uploadMarker, TelegramLimits.HISTORY_SCAN_LIMIT)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                rollbackStagedItem(item.id, verifiedStage.stagedFilePath, "Cancelled during channel pre-check")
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
                cleanupImportedSourceCopy(item)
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

        val caption = CaptionMarkerFormatter.buildCaption(
            fileName = item.fileName,
            uploadMarker = item.uploadMarker,
            relativePath = item.relativePath,
            captionStyle = settings.captionStyle,
        )
        var floodWaitsUsed = 0

        while (true) {
            val sendStartMs = clock.nowMs()
            val speedEstimator = RollingSpeedEstimator(sendStartMs)
            synchronized(progressLock) {
                val existingNextName = _progress.value.nextStagingFileName
                val existingNextBytes = _progress.value.nextStagingBytes
                val existingNextTotal = _progress.value.nextStagingTotalBytes
                _progress.value = UploadProgressSnapshot(
                    isRunning = true,
                    phase = if (pauseAfterCurrentRequested.get()) EnginePhase.PAUSING_AFTER_CURRENT else EnginePhase.UPLOADING,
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
                    nextStagingFileName = existingNextName,
                    nextStagingBytes = existingNextBytes,
                    nextStagingTotalBytes = existingNextTotal,
                )
            }

            try {
                val sendResult = telegram.sendVideo(
                    chatId = channelId,
                    stagedFilePath = verifiedStage.stagedFilePath,
                    caption = caption,
                    durationSeconds = verifiedStage.durationSeconds,
                    width = verifiedStage.width,
                    height = verifiedStage.height,
                    thumbnailPath = verifiedStage.thumbnailPath,
                    thumbnailWidth = verifiedStage.thumbnailWidth,
                    thumbnailHeight = verifiedStage.thumbnailHeight,
                    onUploadProgress = { uploadedBytes, totalBytes ->
                        val speed = speedEstimator.record(clock.nowMs(), uploadedBytes)
                        val currentRemaining = (totalBytes - uploadedBytes).coerceAtLeast(0L)
                        val eta = if (speed > 0.0) (currentRemaining / speed).toLong().coerceAtLeast(0L) else null
                        val otherRemaining = (remainingQueueBytesCounter.get() - item.sizeBytes).coerceAtLeast(0L)
                        val totalQueueRemaining = otherRemaining + currentRemaining
                        val totalQueueEta = if (speed > 0.0) (totalQueueRemaining / speed).toLong().coerceAtLeast(0L) else null
                        synchronized(progressLock) {
                            _progress.value = _progress.value.copy(
                                currentBytesTransferred = uploadedBytes,
                                currentTotalBytes = totalBytes,
                                currentSpeedBytesPerSec = speed,
                                etaSeconds = eta,
                                remainingQueueBytes = totalQueueRemaining,
                                totalQueueEtaSeconds = totalQueueEta,
                            )
                        }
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
                    val importedSource = mediaStage.isImportedSourceCopy(item.documentUri)
                    cleanupImportedSourceCopy(item)
                    if (settings.deleteSourceAfterUpload && !importedSource) {
                        val deleted = runCatching { mediaStage.deleteSourceDocument(item.documentUri) }.getOrDefault(false)
                        if (deleted) {
                            runCatching { store.markSourceMissing(item.id) }
                            runCatching {
                                store.recordActivity(
                                    item.id,
                                    "SOURCE_DELETED",
                                    "Deleted uploaded file ${item.fileName} from phone storage",
                                )
                            }
                        } else {
                            runCatching {
                                store.recordActivity(
                                    item.id,
                                    "CLEANUP_WARNING",
                                    "Uploaded ${item.fileName}, but could not delete phone file (re-choose folder to grant write access)",
                                )
                            }
                        }
                    }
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
                            synchronized(progressLock) {
                                _progress.value = _progress.value.copy(
                                    phase = EnginePhase.WAITING_RETRY_OR_FLOOD,
                                    floodWaitRemainingSeconds = remaining,
                                    statusMessage = "Telegram FloodWait: resuming ${item.fileName} in ${remaining}s",
                                )
                            }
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

    private suspend fun cleanupImportedSourceCopy(item: UploadItem) {
        val cleaned = runCatching { mediaStage.cleanupImportedSourceCopy(item.documentUri) }
            .onFailure { logger.warn(TAG, "Post-upload imported-copy cleanup failed for item=${item.id}", it) }
            .getOrDefault(false)
        if (!cleaned) {
            runCatching {
                store.recordActivity(
                    item.id,
                    "CLEANUP_WARNING",
                    "Upload confirmed, but the app could not remove its temporary shared-video copy.",
                )
            }
        }
    }

    companion object {
        private const val TAG = "SequentialUploadEngine"
    }
}

internal class RollingSpeedEstimator(
    startMs: Long,
    private val windowMs: Long = 6_000L,
) {
    private val samples = ArrayDeque<Pair<Long, Long>>().apply {
        addLast(startMs to 0L)
    }

    @Synchronized
    fun record(nowMs: Long, bytesTransferred: Long): Double {
        val last = samples.lastOrNull()
        if (last != null && nowMs <= last.first) {
            samples[samples.lastIndex] = last.first to max(last.second, bytesTransferred)
        } else {
            samples.addLast(nowMs to bytesTransferred)
        }
        while (samples.size > 2 && nowMs - samples.first().first > windowMs) {
            samples.removeFirst()
        }
        val first = samples.first()
        val newest = samples.last()
        val deltaBytes = (newest.second - first.second).coerceAtLeast(0L)
        val deltaSec = max(0.25, (newest.first - first.first) / 1000.0)
        return deltaBytes / deltaSec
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
                runCatching { mediaStage.cleanupImportedSourceCopy(item.documentUri) }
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
                runCatching { mediaStage.cleanupImportedSourceCopy(item.documentUri) }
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
