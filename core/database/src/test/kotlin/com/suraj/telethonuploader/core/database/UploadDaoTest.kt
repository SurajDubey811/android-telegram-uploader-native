package com.suraj.telethonuploader.core.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.suraj.telethonuploader.domain.model.IllegalStateTransitionException
import com.suraj.telethonuploader.domain.model.UploadStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UploadDaoTest {
    private lateinit var database: UploadDatabase
    private lateinit var dao: UploadDao

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, UploadDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.uploadDao()
    }

    @After
    fun teardown() {
        database.close()
    }

    @Test
    fun upsertAndLifecycleCommitBeforeCleanupAndQueueSummary() = runTest {
        val first = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/1",
            relativePath = "Action/clip 01.mp4",
            fileName = "clip 01.mp4",
            mimeType = "video/mp4",
            sizeBytes = 5_000L,
            lastModifiedMs = 100L,
            metadataFingerprint = "aaaa111122223333444455556666777788889999aaaabbbbccccddddeeeeffff",
            uploadMarker = "[vid:aaaa111122223333]",
            nowMs = 1_000L,
        )
        assertEquals(DiscoveryDisposition.NEWLY_DISCOVERED, first.disposition)

        // Same fingerprint re-scan returns ALREADY_ACTIVE_OR_PENDING cleanly without duplicating rows
        val duplicateScan = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/1",
            relativePath = "Action/clip 01.mp4",
            fileName = "clip 01.mp4",
            mimeType = "video/mp4",
            sizeBytes = 5_000L,
            lastModifiedMs = 100L,
            metadataFingerprint = "aaaa111122223333444455556666777788889999aaaabbbbccccddddeeeeffff",
            uploadMarker = "[vid:aaaa111122223333]",
            nowMs = 1_100L,
        )
        assertEquals(first.id, duplicateScan.id)
        assertEquals(DiscoveryDisposition.EXISTING_ACTIVE_OR_PENDING, duplicateScan.disposition)

        dao.transitionToDownloading(first.id, 1_200L)
        dao.transitionDownloadingToUploading(
            id = first.id,
            stagedFilePath = "/tmp/job_1/clip_01.mp4",
            contentHash = "sha256:hash1",
            channelId = -1001234567890L,
            channelLabel = "@mychannel",
            nowMs = 1_300L,
        )

        // Commit UPLOADED while tempCleaned is still 0 (commit strictly precedes temp delete)
        val committed = dao.commitUploadedBeforeCleanup(
            id = first.id,
            messageId = 42L,
            channelId = -1001234567890L,
            channelLabel = "@mychannel",
            captionSent = "clip 01.mp4\n[vid:aaaa111122223333]",
            contentHash = "sha256:hash1",
            uploadedAtMs = 1_400L,
        )
        assertEquals(UploadStatus.UPLOADED, committed.status)
        assertEquals(false, committed.tempCleaned)
        assertEquals(42L, committed.telegramMessageId)

        // Cleanup confirmed after commit
        dao.markTempCleaned(first.id, 1_500L)
        val afterCleanup = dao.findById(first.id)!!
        assertTrue(afterCleanup.tempCleaned)
        assertNull(afterCleanup.stagedFilePath)

        // Same path modified (size changed) creates a new PENDING version while preserving history
        val modified = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/1-new",
            relativePath = "Action/clip 01.mp4",
            fileName = "clip 01.mp4",
            mimeType = "video/mp4",
            sizeBytes = 7_500L,
            lastModifiedMs = 200L,
            metadataFingerprint = "bbbb111122223333444455556666777788889999aaaabbbbccccddddeeeeffff",
            uploadMarker = "[vid:bbbb111122223333]",
            nowMs = 1_600L,
        )
        assertNotEquals(first.id, modified.id)
        assertEquals(DiscoveryDisposition.MODIFIED_NEW_VERSION, modified.disposition)

        val summary = dao.observeQueueSummary().first()
        assertEquals(2, summary.totalDiscovered)
        assertEquals(1, summary.uploadedCount)
        assertEquals(1, summary.pendingCount)
        assertEquals(12_500L, summary.totalBytesDiscovered)
        assertEquals(5_000L, summary.totalBytesUploaded)
    }

    @Test
    fun startupRecoveryAndAmbiguousIsolationPreventsBlindRetry() = runTest {
        val dl = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/dl",
            relativePath = "dl.mp4",
            fileName = "dl.mp4",
            mimeType = "video/mp4",
            sizeBytes = 1_000L,
            lastModifiedMs = 10L,
            metadataFingerprint = "1111",
            uploadMarker = "[vid:1111]",
            nowMs = 100L,
        ).id
        dao.transitionToDownloading(dl, 200L)
        dao.updateStagedMetadata(dl, "/cache/job_1/dl.mp4.part", null, 250L)

        val ul = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/ul",
            relativePath = "ul.mp4",
            fileName = "ul.mp4",
            mimeType = "video/mp4",
            sizeBytes = 2_000L,
            lastModifiedMs = 20L,
            metadataFingerprint = "2222",
            uploadMarker = "[vid:2222]",
            nowMs = 100L,
        ).id
        dao.transitionToDownloading(ul, 200L)
        dao.transitionDownloadingToUploading(ul, "/cache/job_2/ul.mp4", "hash2", -1001L, "Test", 300L)

        val failed = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/fail",
            relativePath = "fail.mp4",
            fileName = "fail.mp4",
            mimeType = "video/mp4",
            sizeBytes = 3_000L,
            lastModifiedMs = 30L,
            metadataFingerprint = "3333",
            uploadMarker = "[vid:3333]",
            nowMs = 100L,
        ).id
        dao.markFailed(failed, "IO_ERR", "Disk read failed", incrementRetry = true, nextRetryAtMs = null, nowMs = 300L)

        val report = dao.resetInterruptedOnStartup(400L)
        assertEquals(listOf(dl), report.resetDownloadingIds)
        assertEquals(listOf(ul), report.ambiguousUploadingIds)
        assertEquals(listOf("/cache/job_1/dl.mp4.part"), report.orphanedStagedPaths)

        assertEquals(UploadStatus.PENDING, dao.findById(dl)!!.status)
        val ulAfter = dao.findById(ul)!!
        assertEquals(UploadStatus.AMBIGUOUS, ulAfter.status)
        // Staged file path preserved on AMBIGUOUS
        assertEquals("/cache/job_2/ul.mp4", ulAfter.stagedFilePath)

        // Retry Failed must ONLY reset FAILED rows, NEVER AMBIGUOUS rows
        val retriedCount = dao.resetFailedForRetry(500L)
        assertEquals(1, retriedCount)
        assertEquals(UploadStatus.PENDING, dao.findById(failed)!!.status)
        assertEquals(UploadStatus.AMBIGUOUS, dao.findById(ul)!!.status)

        // Blind single-item retry on AMBIGUOUS must throw
        var rejected = false
        try {
            dao.resetSingleFailedForRetry(ul, 600L)
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue(rejected)

        // Explicit user-confirmed safe requeue after check succeeds
        dao.confirmSafeRequeueFromAmbiguous(ul, "Verified missing on channel", 700L)
        assertEquals(UploadStatus.PENDING, dao.findById(ul)!!.status)
    }

    @Test
    fun rejectsUploadStateRegressionAfterCommit() = runTest {
        val id = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/done",
            relativePath = "done.mp4",
            fileName = "done.mp4",
            mimeType = "video/mp4",
            sizeBytes = 100L,
            lastModifiedMs = 1L,
            metadataFingerprint = "9999",
            uploadMarker = "[vid:9999]",
            nowMs = 100L,
        ).id
        dao.transitionToDownloading(id, 150L)
        dao.transitionDownloadingToUploading(id, "/cache/job/done.mp4", "h", -100L, "Chan", 200L)
        dao.commitUploadedBeforeCleanup(id, 77L, -100L, "Chan", "done.mp4", "h", 300L)

        var threw = false
        try {
            dao.markFailed(id, "CLEANUP_ERR", "Cleanup failed", false, null, 400L)
        } catch (_: IllegalStateTransitionException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(UploadStatus.UPLOADED, dao.findById(id)!!.status)
        assertNotNull(dao.findUploadedByContentHash("h"))
    }
}
