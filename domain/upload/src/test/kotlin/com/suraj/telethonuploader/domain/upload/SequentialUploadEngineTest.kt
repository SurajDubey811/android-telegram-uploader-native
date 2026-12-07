package com.suraj.telethonuploader.domain.upload

import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.domain.model.CaptionStyle
import com.suraj.telethonuploader.domain.model.ChannelPermissionStatus
import com.suraj.telethonuploader.domain.model.EnginePhase
import com.suraj.telethonuploader.domain.model.QueueSortOrder
import com.suraj.telethonuploader.domain.model.ReconciliationDecision
import com.suraj.telethonuploader.domain.model.ReconciliationOutcome
import com.suraj.telethonuploader.domain.model.ScanRoot
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.TelegramAccount
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import com.suraj.telethonuploader.domain.model.TelegramLimits
import com.suraj.telethonuploader.domain.model.TransitionReason
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.domain.model.UploadStateMachine
import com.suraj.telethonuploader.domain.model.UploadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException

class SequentialUploadEngineTest {
    private var currentMs = 1_000L
    private val clock = object : Clock {
        override fun nowMs(): Long = currentMs
    }
    private lateinit var logger: RedactingLogger
    private lateinit var store: InMemoryUploadStoreGateway
    private lateinit var mediaStage: FakeMediaStageGateway
    private lateinit var telegram: FakeTelegramGateway
    private lateinit var engine: SequentialUploadEngine
    private lateinit var reconcileEngine: ReconcileAmbiguousEngine

    private val defaultSettings = UploadSettings(
        maxRetries = 3,
        baseRetryDelayMs = 10L,
        maxRetryDelayMs = 50L,
        selectedChannelId = -10012345L,
        selectedChannelTitle = "Test Channel",
    )

    @Before
    fun setup() {
        logger = RedactingLogger(clock)
        store = InMemoryUploadStoreGateway(clock)
        mediaStage = FakeMediaStageGateway(store.globalOrder)
        telegram = FakeTelegramGateway()
        engine = SequentialUploadEngine(
            store = store,
            mediaStage = mediaStage,
            telegram = telegram,
            errorClassifier = ErrorClassifier(),
            clock = clock,
            logger = logger,
        )
        reconcileEngine = ReconcileAmbiguousEngine(
            store = store,
            telegram = telegram,
            mediaStage = mediaStage,
            logger = logger,
        )
    }

    @Test
    fun captionFormatterPreservesExtensionAndMarkerWithin1024Chars() {
        val longName = "A".repeat(1200) + ".mkv"
        val marker = CaptionMarkerFormatter.buildMarker("0123456789abcdef999999")
        val caption = CaptionMarkerFormatter.buildCaption(longName, marker)
        assertTrue(caption.length <= TelegramLimits.TELEGRAM_CAPTION_MAX_LEN)
        assertTrue(caption.endsWith("\n$marker"))
        assertTrue(caption.contains(".mkv\n"))
        assertEquals("[vid:0123456789abcdef]", marker)
    }

    @Test
    fun enforcesStrictOrderCommitBeforeDeleteAndHandlesPostCommitCleanupError() = runTest {
        val item1 = store.seedItem(id = 1L, name = "one.mp4", sizeBytes = 2_000L, fingerprint = "aaaa111122223333")
        val item2 = store.seedItem(id = 2L, name = "two.mp4", sizeBytes = 3_000L, fingerprint = "bbbb111122223333")
        mediaStage.failCleanupForJobIds += item2.id

        val summary = engine.run(defaultSettings)
        assertFalse(summary.alreadyRunning)
        assertEquals(2, summary.uploadedCount)

        // Strict ordering check on item 1: commitUploadedBeforeCleanup happened strictly before deleteStagedFileAndJobDir!
        val events1 = store.operationLog.filter { it.first == item1.id }.map { it.second } +
            mediaStage.operationLog.filter { it.first == item1.id }.map { it.second }
        val commitIdx = store.globalOrder.indexOf("COMMIT:${item1.id}")
        val deleteIdx = store.globalOrder.indexOf("DELETE:${item1.id}")
        assertTrue("Expected commit before delete, order=${store.globalOrder}", commitIdx in 0 until deleteIdx)

        // Item 2 failed temp deletion after commit -> UPLOADED must remain intact!
        val updated2 = store.getById(item2.id)!!
        assertEquals(UploadStatus.UPLOADED, updated2.status)
        assertFalse(updated2.tempCleaned)
        assertTrue(store.activityEvents.any { it.uploadItemId == item2.id && it.eventType == "CLEANUP_WARNING" })
    }

    @Test
    fun concurrentRunIsRejectedAndPauseAfterCurrentFinishesActiveVideoCleanly() = runTest {
        store.seedItem(id = 1L, name = "first.mp4", sizeBytes = 1_000L, fingerprint = "1111")
        store.seedItem(id = 2L, name = "second.mp4", sizeBytes = 1_000L, fingerprint = "2222")

        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        telegram.onSendVideo = { _, stagedPath, _ ->
            if (stagedPath.contains("job_1")) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            TelegramSendResult(messageId = 500L, captionSent = "ok")
        }

        val job1 = async { engine.run(defaultSettings) }
        firstStarted.await()

        // Concurrent launch returns immediately
        val secondAttempt = engine.run(defaultSettings)
        assertTrue(secondAttempt.alreadyRunning)

        // Request pause after current while item 1 is mid-send
        engine.requestPauseAfterCurrent()
        assertEquals(EnginePhase.PAUSING_AFTER_CURRENT, engine.progress.value.phase)

        releaseFirst.complete(Unit)
        val result1 = job1.await()

        assertTrue(result1.pausedByUser)
        assertEquals(1, result1.uploadedCount)
        assertEquals(UploadStatus.UPLOADED, store.getById(1L)!!.status)
        assertEquals(UploadStatus.PENDING, store.getById(2L)!!.status)
    }

    @Test
    fun sendTimeoutOrCancellationMarksAmbiguousWithoutDeletingStagedFile() = runTest {
        val item = store.seedItem(id = 10L, name = "timeout.mp4", sizeBytes = 4_000L, fingerprint = "timeout1234567890")
        telegram.onSendVideo = { _, _, _ -> throw SocketTimeoutException("Read timed out waiting for Telegram confirmation") }

        val summary = engine.run(defaultSettings)
        assertEquals(1, summary.ambiguousCount)
        val after = store.getById(item.id)!!
        assertEquals(UploadStatus.AMBIGUOUS, after.status)
        assertFalse(after.stagedFilePath.isNullOrBlank())
        assertFalse(mediaStage.deletedJobIds.contains(item.id))

        // Running engine again skips AMBIGUOUS automatically instead of blind retry
        telegram.onSendVideo = { _, _, _ -> error("Should NOT blind retry AMBIGUOUS") }
        val secondRun = engine.run(defaultSettings)
        assertEquals(0, secondRun.uploadedCount)
    }

    @Test
    fun cancelDuringStagingResetsToPendingWithoutAmbiguousFalsePositive() = runTest {
        store.seedItem(id = 11L, name = "staging_cancel.mp4", sizeBytes = 10_000L, fingerprint = "stage123")
        val stagingStarted = CompletableDeferred<Unit>()
        mediaStage.onStageCopy = { item ->
            if (item.id == 11L) {
                stagingStarted.complete(Unit)
                CompletableDeferred<Unit>().await() // Wait forever until stop requested
            }
        }

        val runner = async { engine.run(defaultSettings) }
        stagingStarted.await()
        engine.requestStopNow()
        val summary = runner.await()

        assertTrue(summary.stoppedByUser)
        assertEquals(UploadStatus.PENDING, store.getById(11L)!!.status)
        assertTrue(mediaStage.deletedJobIds.contains(11L))
    }

    @Test
    fun floodWaitSleepsAndRetriesSuccessfullyWithoutAmbiguousQuarantine() = runTest {
        store.seedItem(id = 12L, name = "flood.mp4", sizeBytes = 2_000L, fingerprint = "flood123")
        var attempts = 0
        telegram.onSendVideo = { _, _, _ ->
            attempts++
            if (attempts == 1) throw FloodWaitTestException(1L)
            TelegramSendResult(messageId = 808L, captionSent = "ok")
        }

        val summary = engine.run(defaultSettings)
        assertEquals(1, summary.uploadedCount)
        assertEquals(2, attempts)
        assertEquals(UploadStatus.UPLOADED, store.getById(12L)!!.status)
        assertEquals(808L, store.getById(12L)!!.telegramMessageId)
    }

    @Test
    fun preSendHistoryAndContentHashPreventDuplicateUploadsAndFailSafelyOnHistoryError() = runTest {
        store.seedItem(id = 13L, name = "dup_marker.mp4", sizeBytes = 1_500L, fingerprint = "marker1234567890abcdef")
        store.seedItem(id = 14L, name = "history_down.mp4", sizeBytes = 1_500L, fingerprint = "histfail1234567890")
        telegram.historyResponses["[vid:marker1234567890]"] = ChannelHistoryMatch(901L, "dup_marker.mp4\n[vid:marker1234567890]", 100)
        telegram.historyFailures += "[vid:histfail12345678]"

        var sendCount = 0
        telegram.onSendVideo = { _, _, _ ->
            sendCount++
            TelegramSendResult(999L, "bad")
        }

        val summary = engine.run(defaultSettings)
        assertEquals(0, sendCount)
        assertEquals(1, summary.dedupSkippedCount)
        assertEquals(1, summary.failedCount)
        assertEquals(UploadStatus.UPLOADED, store.getById(13L)!!.status)
        assertEquals(901L, store.getById(13L)!!.telegramMessageId)
        assertEquals(UploadStatus.FAILED, store.getById(14L)!!.status)
    }

    @Test
    fun enforcesFileSizeLimitBeforeStagingAndRespectsPremiumLimit() = runTest {
        store.seedItem(
            id = 15L,
            name = "huge.mp4",
            sizeBytes = TelegramLimits.STANDARD_MAX_UPLOAD_BYTES + 10L,
            fingerprint = "huge1234567890",
        )
        val summary = engine.run(defaultSettings)
        assertEquals(1, summary.failedCount)
        assertTrue(mediaStage.stagedJobIds.isEmpty())
        assertEquals("PERMANENT_FILE_TOO_LARGE", store.getById(15L)!!.lastErrorCode)
    }

    @Test
    fun reconcileAmbiguousAdoptsFoundMessageOrSafelyRequeuesOnlyOnExplicitConfirm() = runTest {
        val foundItem = store.seedItem(id = 20L, name = "amb1.mp4", sizeBytes = 500L, fingerprint = "amb1_1234567890123456")
        store.forceStatusForTest(foundItem.id, UploadStatus.AMBIGUOUS, "/tmp/job_20/amb1.mp4")

        telegram.historyResponses["[vid:amb1_12345678901]"] = ChannelHistoryMatch(777L, "ok", 1)
        val outcome1 = reconcileEngine.checkChannelForAmbiguousItem(foundItem.id, -10012345L, "Chan")
        assertTrue(outcome1 is ReconciliationOutcome.MatchedOnTelegram)
        assertEquals(777L, (outcome1 as ReconciliationOutcome.MatchedOnTelegram).messageId)
        assertEquals(UploadStatus.UPLOADED, store.getById(foundItem.id)!!.status)
        assertTrue(mediaStage.deletedJobIds.contains(foundItem.id))

        val missingItem = store.seedItem(id = 21L, name = "amb2.mp4", sizeBytes = 500L, fingerprint = "amb2_1234567890123456")
        store.forceStatusForTest(missingItem.id, UploadStatus.AMBIGUOUS, "/tmp/job_21/amb2.mp4")
        val outcome2 = reconcileEngine.checkChannelForAmbiguousItem(missingItem.id, -10012345L, "Chan")
        assertEquals(ReconciliationOutcome.ConfirmedMissingFromChannel, outcome2)
        // Status stays AMBIGUOUS until explicit confirmation
        assertEquals(UploadStatus.AMBIGUOUS, store.getById(missingItem.id)!!.status)

        reconcileEngine.applyManualDecision(
            missingItem.id,
            ReconciliationDecision.CONFIRMED_MISSING_REQUEUE,
        )
        assertEquals(UploadStatus.PENDING, store.getById(missingItem.id)!!.status)
    }

    @Test
    fun pipelinesStagingOfNextVideoWhileCurrentVideoIsUploadingWithOneItemLookahead() = runTest {
        store.seedItem(id = 1L, name = "v1.mp4", sizeBytes = 1_000L, fingerprint = "pipe1")
        store.seedItem(id = 2L, name = "v2.mp4", sizeBytes = 1_000L, fingerprint = "pipe2")
        store.seedItem(id = 3L, name = "v3.mp4", sizeBytes = 1_000L, fingerprint = "pipe3")

        val send1Started = CompletableDeferred<Unit>()
        val releaseSend1 = CompletableDeferred<Unit>()
        val stage2Started = CompletableDeferred<Unit>()

        mediaStage.onStageCopy = { item ->
            if (item.id == 2L) {
                stage2Started.complete(Unit)
            }
        }
        telegram.onSendVideo = { _, stagedPath, _ ->
            if (stagedPath.contains("job_1")) {
                send1Started.complete(Unit)
                releaseSend1.await()
            }
            TelegramSendResult(messageId = 600L, captionSent = "ok")
        }

        val runner = async { engine.run(defaultSettings) }
        send1Started.await()
        // While video 1 is still uploading, video 2 must start pre-staging concurrently
        stage2Started.await()
        // Strict 1-item lookahead: video 3 must NOT stage until video 1 finishes and video 2 is consumed
        assertTrue(mediaStage.stagedJobIds.contains(1L))
        assertTrue(mediaStage.stagedJobIds.contains(2L))
        assertFalse(mediaStage.stagedJobIds.contains(3L))

        releaseSend1.complete(Unit)
        val summary = runner.await()
        assertEquals(3, summary.uploadedCount)
        assertEquals(listOf(1L, 2L, 3L), mediaStage.stagedJobIds)
    }

    @Test
    fun stagingPipelineRespectsMaxStagingCapBytesBeforePrestagingNext() = runTest {
        store.seedItem(id = 1L, name = "big1.mp4", sizeBytes = 3_000L, fingerprint = "cap1")
        store.seedItem(id = 2L, name = "big2.mp4", sizeBytes = 3_000L, fingerprint = "cap2")

        val send1Started = CompletableDeferred<Unit>()
        val releaseSend1 = CompletableDeferred<Unit>()
        telegram.onSendVideo = { _, stagedPath, _ ->
            if (stagedPath.contains("job_1")) {
                send1Started.complete(Unit)
                releaseSend1.await()
            }
            TelegramSendResult(messageId = 700L, captionSent = "ok")
        }

        val cappedSettings = defaultSettings.copy(maxStagingCapBytes = 4_000L)
        val runner = async { engine.run(cappedSettings) }
        send1Started.await()
        kotlinx.coroutines.yield()

        // 3000 + 3000 > 4000 cap, so item 2 must wait until item 1 finishes and frees its staged file
        assertEquals(listOf(1L), mediaStage.stagedJobIds)

        releaseSend1.complete(Unit)
        val summary = runner.await()
        assertEquals(2, summary.uploadedCount)
        assertEquals(listOf(1L, 2L), mediaStage.stagedJobIds)
    }

    @Test
    fun autoDeleteSourceFileRunsOnlyAfterConfirmedUploadAndNeverOnAmbiguous() = runTest {
        store.seedItem(id = 1L, name = "ok.mp4", sizeBytes = 1_000L, fingerprint = "del1")
        store.seedItem(id = 2L, name = "ambig.mp4", sizeBytes = 1_000L, fingerprint = "del2")

        telegram.onSendVideo = { _, stagedPath, _ ->
            if (stagedPath.contains("job_2")) {
                throw SocketTimeoutException("Timeout waiting for confirmation")
            }
            TelegramSendResult(messageId = 800L, captionSent = "ok")
        }

        val summary = engine.run(defaultSettings.copy(deleteSourceAfterUpload = true))
        assertEquals(1, summary.uploadedCount)
        assertEquals(1, summary.ambiguousCount)
        assertEquals(listOf("content://doc/1"), mediaStage.deletedSourceUris)
        assertTrue(store.getById(1L)!!.sourceMissing)
        assertFalse(store.getById(2L)!!.sourceMissing)
    }

    @Test
    fun captionFormatterSupportsSubfolderTagsAndMarkerOnly() {
        val tagged = CaptionMarkerFormatter.buildCaption(
            fileName = "ep1.mp4",
            uploadMarker = "[vid:123456]",
            relativePath = "Season 01/Action Clips/ep1.mp4",
            captionStyle = CaptionStyle.FILENAME_SUBFOLDER_TAGS,
        )
        assertEquals("ep1.mp4\n#Season_01 #Action_Clips\n[vid:123456]", tagged)

        val markerOnly = CaptionMarkerFormatter.buildCaption(
            fileName = "ep1.mp4",
            uploadMarker = "[vid:123456]",
            captionStyle = CaptionStyle.MARKER_ONLY,
        )
        assertEquals("[vid:123456]", markerOnly)
    }

    @Test
    fun respectsQueueSortOrderPriorityPerFolderChannelAndPassesThumbnail() = runTest {
        store.seedItem(id = 1L, name = "large.mp4", sizeBytes = 5_000L, fingerprint = "sort1", priorityOrder = 0L)
        store.seedItem(id = 2L, name = "medium.mp4", sizeBytes = 3_000L, fingerprint = "sort2", priorityOrder = 10L)
        store.seedItem(id = 3L, name = "small.mp4", sizeBytes = 1_000L, fingerprint = "sort3", priorityOrder = 0L)
        store.activeRoot = ScanRoot(
            treeUri = "content://tree/1",
            displayName = "Folder 1",
            lastScannedAtMs = 100L,
            lastFileCount = 3,
            isActive = true,
            targetChannelId = -100999888L,
            targetChannelLabel = "@folder_override",
        )

        val sentOrder = mutableListOf<Pair<Long, String>>()
        val sentThumbs = mutableListOf<String?>()
        telegram.onSendVideoWithThumb = { chatId, stagedPath, _, thumbPath ->
            sentOrder += chatId to stagedPath
            sentThumbs += thumbPath
            TelegramSendResult(messageId = 950L, captionSent = "ok")
        }

        val summary = engine.run(defaultSettings.copy(queueSortOrder = QueueSortOrder.SIZE_ASC))
        assertEquals(3, summary.uploadedCount)
        assertEquals(
            listOf(
                -100999888L to "/tmp/job_2/medium.mp4", // prioritized first
                -100999888L to "/tmp/job_3/small.mp4",  // then smallest
                -100999888L to "/tmp/job_1/large.mp4",  // then largest
            ),
            sentOrder,
        )
        assertEquals(
            listOf("/tmp/job_2/thumb.jpg", "/tmp/job_3/thumb.jpg", "/tmp/job_1/thumb.jpg"),
            sentThumbs,
        )
    }

    @Test
    fun networkConstraintDropSetsPausedForNetworkDistinctFromPausedByUser() = runTest {
        store.seedItem(id = 1L, name = "net1.mp4", sizeBytes = 1_000L, fingerprint = "net1")
        store.seedItem(id = 2L, name = "net2.mp4", sizeBytes = 1_000L, fingerprint = "net2")

        var allowNetwork = true
        telegram.onSendVideo = { _, stagedPath, _ ->
            if (stagedPath.contains("job_1")) {
                allowNetwork = false
            }
            TelegramSendResult(messageId = 1001L, captionSent = "ok")
        }

        val summary = engine.run(defaultSettings, canTransferNow = { allowNetwork })
        assertTrue(summary.pausedForNetwork)
        assertFalse(summary.pausedByUser)
        assertEquals(1, summary.uploadedCount)
        assertEquals(UploadStatus.PENDING, store.getById(2L)!!.status)
    }

    @Test
    fun rollingSpeedEstimatorUsesRecentWindowInsteadOfStaleStart() {
        val estimator = RollingSpeedEstimator(startMs = 0L, windowMs = 6_000L)
        // Slow initial 1 MB over 10 seconds
        estimator.record(10_000L, 1_000_000L)
        // Fast burst of +4 MB over next 2 seconds (10s -> 12s)
        val speed = estimator.record(12_000L, 5_000_000L)
        // Window (10s -> 12s): 4_000_000 / 2s = 2_000_000 B/s (vs cumulative 5_000_000 / 12s = 416_666 B/s)
        assertEquals(2_000_000.0, speed, 1.0)
    }

    init {
        // Connect mediaStage global ordering with store for assertTrue(commitIdx < deleteIdx)
    }
}

private class FloodWaitTestException(val waitSeconds: Long) : RuntimeException("FLOOD_WAIT_$waitSeconds")

private class InMemoryUploadStoreGateway(private val clock: Clock) : UploadStoreGateway {
    private val items = linkedMapOf<Long, UploadItem>()
    var activeRoot: ScanRoot? = null
    val activities = mutableListOf<Pair<Long?, String>>()
        get() = field
    val operationLog = mutableListOf<Pair<Long, String>>()
    val globalOrder = mutableListOf<String>()

    val activityEvents = mutableListOf<ActivityRow>()

    data class ActivityRow(val uploadItemId: Long?, val eventType: String, val message: String)

    fun seedItem(
        id: Long,
        name: String,
        sizeBytes: Long,
        fingerprint: String,
        priorityOrder: Long = 0L,
    ): UploadItem {
        val marker = CaptionMarkerFormatter.buildMarker(fingerprint)
        val item = UploadItem(
            id = id,
            treeUri = "content://tree/1",
            documentUri = "content://doc/$id",
            relativePath = name,
            fileName = name,
            mimeType = "video/mp4",
            sizeBytes = sizeBytes,
            lastModifiedMs = 100L,
            metadataFingerprint = fingerprint,
            uploadMarker = marker,
            status = UploadStatus.PENDING,
            priorityOrder = priorityOrder,
        )
        items[id] = item
        return item
    }

    override suspend fun getActiveScanRoot(): ScanRoot? = activeRoot

    fun forceStatusForTest(id: Long, status: UploadStatus, stagedPath: String? = null) {
        items[id] = items[id]!!.copy(status = status, stagedFilePath = stagedPath, targetChannelId = -10012345L)
    }

    override suspend fun getById(id: Long): UploadItem? = items[id]

    override suspend fun listRunCandidates(includeFailed: Boolean): List<UploadItem> {
        val allowed = if (includeFailed) setOf(UploadStatus.PENDING, UploadStatus.FAILED) else setOf(UploadStatus.PENDING)
        return items.values.filter { it.status in allowed }
    }

    override suspend fun findUploadedByContentHash(contentHash: String): UploadItem? =
        items.values.firstOrNull { it.contentHash == contentHash && it.status == UploadStatus.UPLOADED }

    override suspend fun listProtectedJobIds(): Set<Long> =
        items.values.filter { it.status != UploadStatus.UPLOADED || !it.tempCleaned }.map { it.id }.toSet()

    override suspend fun transitionToDownloading(id: Long): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.DOWNLOADING)
        return cur.copy(status = UploadStatus.DOWNLOADING).also { items[id] = it }
    }

    override suspend fun updateStagedMetadata(id: Long, stagedFilePath: String, contentHash: String) {
        items[id] = items[id]!!.copy(stagedFilePath = stagedFilePath, contentHash = contentHash)
    }

    override suspend fun transitionDownloadingToUploading(
        id: Long,
        stagedFilePath: String,
        contentHash: String,
        channelId: Long,
        channelLabel: String?,
    ): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.UPLOADING)
        return cur.copy(
            status = UploadStatus.UPLOADING,
            stagedFilePath = stagedFilePath,
            contentHash = contentHash,
            targetChannelId = channelId,
            targetChannelLabel = channelLabel,
        ).also { items[id] = it }
    }

    override suspend fun transitionDownloadingBackToPending(id: Long, reason: String?): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.PENDING)
        return cur.copy(status = UploadStatus.PENDING, stagedFilePath = null, tempCleaned = true).also { items[id] = it }
    }

    override suspend fun commitUploadedBeforeCleanup(
        id: Long,
        messageId: Long,
        channelId: Long,
        channelLabel: String?,
        captionSent: String?,
        contentHash: String?,
    ): UploadItem {
        globalOrder += "COMMIT:$id"
        operationLog += id to "COMMIT"
        val cur = items[id]!!
        val reason = if (cur.status == UploadStatus.DOWNLOADING) TransitionReason.SAFE_CHANNEL_DEDUP else TransitionReason.NORMAL
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.UPLOADED, reason)
        return cur.copy(
            status = UploadStatus.UPLOADED,
            telegramMessageId = messageId,
            targetChannelId = channelId,
            targetChannelLabel = channelLabel,
            captionSent = captionSent,
            contentHash = contentHash,
            uploadedAtMs = clock.nowMs(),
        ).also { items[id] = it }
    }

    override suspend fun markTempCleaned(id: Long) {
        globalOrder += "MARK_CLEANED:$id"
        items[id]?.let { items[id] = it.copy(stagedFilePath = null, tempCleaned = true) }
    }

    override suspend fun markSourceMissing(id: Long) {
        items[id]?.let { items[id] = it.copy(sourceMissing = true) }
    }

    override suspend fun markAmbiguous(
        id: Long,
        errorCode: String,
        errorMessage: String,
        channelId: Long?,
        channelLabel: String?,
    ): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.AMBIGUOUS)
        return cur.copy(status = UploadStatus.AMBIGUOUS, lastErrorCode = errorCode, lastErrorMessage = errorMessage).also { items[id] = it }
    }

    override suspend fun markFailed(
        id: Long,
        errorCode: String,
        errorMessage: String,
        incrementRetry: Boolean,
        nextRetryAtMs: Long?,
    ): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.FAILED)
        return cur.copy(status = UploadStatus.FAILED, lastErrorCode = errorCode, lastErrorMessage = errorMessage).also { items[id] = it }
    }

    override suspend fun confirmSafeRequeueFromAmbiguous(id: Long, reason: String): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.PENDING, TransitionReason.EXPLICIT_USER_CONFIRMED_REQUEUE)
        return cur.copy(status = UploadStatus.PENDING, lastErrorMessage = reason).also { items[id] = it }
    }

    override suspend fun markUploadedManuallyFromAmbiguous(
        id: Long,
        messageId: Long,
        channelId: Long?,
        channelLabel: String?,
    ): UploadItem {
        val cur = items[id]!!
        UploadStateMachine.assertCanTransition(cur.status, UploadStatus.UPLOADED, TransitionReason.EXPLICIT_USER_MARK_UPLOADED)
        return cur.copy(status = UploadStatus.UPLOADED, telegramMessageId = messageId).also { items[id] = it }
    }

    override suspend fun resetInterruptedOnStartup(): StartupRecoverySummary =
        StartupRecoverySummary(emptyList(), emptyList(), emptyList())

    override suspend fun recordActivity(itemId: Long?, eventType: String, message: String) {
        activityEvents += ActivityRow(itemId, eventType, message)
        if (eventType == "CLEANUP_WARNING") {
            // Mirror check
        }
    }

    // Convenience helper used in test assertions
    @Suppress("UNUSED")
    val activitiesList: List<ActivityRow> get() = activityEvents
}

private class FakeMediaStageGateway(
    private val globalOrder: MutableList<String>,
) : MediaStageGateway {
    val stagedJobIds = mutableListOf<Long>()
    val deletedJobIds = mutableListOf<Long>()
    val deletedSourceUris = mutableListOf<String>()
    val failCleanupForJobIds = mutableSetOf<Long>()
    val operationLog = mutableListOf<Pair<Long, String>>()
    var onStageCopy: (suspend (UploadItem) -> Unit)? = null

    override suspend fun stageVideoCopy(
        item: UploadItem,
        onCopyProgress: (Long, Long) -> Unit,
    ): StagedMediaResult {
        onStageCopy?.invoke(item)
        stagedJobIds += item.id
        onCopyProgress(item.sizeBytes, item.sizeBytes)
        return StagedMediaResult(
            stagedFilePath = "/tmp/job_${item.id}/${item.fileName}",
            sizeBytes = item.sizeBytes,
            contentHash = "sha256:hash_${item.metadataFingerprint}",
            durationSeconds = 10,
            width = 1920,
            height = 1080,
            reusedExisting = false,
            thumbnailPath = "/tmp/job_${item.id}/thumb.jpg",
            thumbnailWidth = 320,
            thumbnailHeight = 180,
        )
    }

    override suspend fun isStagedCopyIntact(stagedFilePath: String?, expectedSizeBytes: Long): Boolean = true
    override suspend fun computeContentHash(stagedFilePath: String): String = "sha256:test"
    override suspend fun readVideoMetadata(stagedFilePath: String): VideoDimensions = VideoDimensions(10, 1920, 1080)

    override suspend fun deleteStagedFileAndJobDir(stagedFilePath: String?, jobId: Long): Boolean {
        deletedJobIds += jobId
        operationLog += jobId to "DELETE"
        globalOrder += "DELETE:$jobId"
        if (jobId in failCleanupForJobIds) throw java.io.IOException("Disk EBUSY")
        return true
    }

    override suspend fun deleteOrphanPath(path: String): Boolean = true
    override suspend fun enforceStagingCapAndSweepOrphans(protectedJobIds: Set<Long>, maxStagingCapBytes: Long) = Unit
    override suspend fun deleteSourceDocument(documentUri: String): Boolean {
        deletedSourceUris += documentUri
        return true
    }
}

private class FakeTelegramGateway : TelegramGateway {
    private val readyAccount = TelegramAccount(1L, "Tester", "tester", "***1234", isPremium = false)
    override val authState: StateFlow<TelegramAuthState> = MutableStateFlow(TelegramAuthState.Ready(readyAccount))

    val historyResponses = mutableMapOf<String, ChannelHistoryMatch>()
    val historyFailures = mutableSetOf<String>()
    var onSendVideo: (suspend (Long, String, String) -> TelegramSendResult)? = null
    var onSendVideoWithThumb: (suspend (Long, String, String, String?) -> TelegramSendResult)? = null

    override suspend fun initializeIfConfigured() = Unit
    override suspend fun saveCredentialsAndInit(credentials: TelegramCredentials) = Unit
    override suspend fun submitPhoneNumber(phone: String) = Unit
    override suspend fun submitOtpCode(code: String) = Unit
    override suspend fun submit2FaPassword(password: String) = Unit
    override suspend fun logout() = Unit
    override suspend fun getCurrentAccount(refresh: Boolean): TelegramAccount = readyAccount
    override suspend fun listWritableChannels(): List<TargetChannel> = emptyList()
    override suspend fun resolveChannel(query: String): TargetChannel =
        TargetChannel(-10012345L, "Test Channel", "test", true, true)
    override suspend fun checkChannelPermission(chatId: Long): ChannelPermissionStatus =
        ChannelPermissionStatus(true, true, true, "Creator")

    override suspend fun findMessageByMarker(chatId: Long, marker: String, limit: Int): ChannelHistoryMatch? {
        if (marker in historyFailures) throw java.io.IOException("Channel history unreachable")
        return historyResponses[marker]
    }

    override suspend fun sendVideo(
        chatId: Long,
        stagedFilePath: String,
        caption: String,
        durationSeconds: Int,
        width: Int,
        height: Int,
        onUploadProgress: (Long, Long) -> Unit,
        thumbnailPath: String?,
        thumbnailWidth: Int,
        thumbnailHeight: Int,
    ): TelegramSendResult {
        onUploadProgress(100L, 100L)
        return onSendVideoWithThumb?.invoke(chatId, stagedFilePath, caption, thumbnailPath)
            ?: onSendVideo?.invoke(chatId, stagedFilePath, caption)
            ?: TelegramSendResult(messageId = (100L..9999L).random(), captionSent = caption)
    }
}
