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

    @Test
    fun skipAndPriorityOrderFilterAndSortQueueCandidates() = runTest {
        val first = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/1",
            relativePath = "a.mp4",
            fileName = "a.mp4",
            mimeType = "video/mp4",
            sizeBytes = 100L,
            lastModifiedMs = 1L,
            metadataFingerprint = "fp1",
            uploadMarker = "[vid:fp1]",
            nowMs = 100L,
        ).id
        val second = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/2",
            relativePath = "b.mp4",
            fileName = "b.mp4",
            mimeType = "video/mp4",
            sizeBytes = 200L,
            lastModifiedMs = 2L,
            metadataFingerprint = "fp2",
            uploadMarker = "[vid:fp2]",
            nowMs = 200L,
        ).id
        val third = dao.upsertDiscoveredVideo(
            treeUri = "content://tree/1",
            documentUri = "content://doc/3",
            relativePath = "c.mp4",
            fileName = "c.mp4",
            mimeType = "video/mp4",
            sizeBytes = 300L,
            lastModifiedMs = 3L,
            metadataFingerprint = "fp3",
            uploadMarker = "[vid:fp3]",
            nowMs = 300L,
        ).id

        dao.setSkipped(first, true, 400L)
        dao.prioritizeItem(third, 5L, 500L)

        val summary = dao.observeQueueSummary().first()
        assertEquals(2, summary.pendingCount)

        val candidates = dao.listActiveQueueCandidates(listOf(UploadStatus.PENDING))
        assertEquals(listOf(third, second), candidates.map { it.id })
    }

    @Test
    fun migration1To2AddsColumnsAndPreservesRows() {
        val db = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext())
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS upload_items (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                tree_uri TEXT NOT NULL,
                                document_uri TEXT NOT NULL,
                                relative_path TEXT NOT NULL,
                                file_name TEXT NOT NULL,
                                mime_type TEXT NOT NULL,
                                size_bytes INTEGER NOT NULL,
                                last_modified_ms INTEGER NOT NULL,
                                metadata_fingerprint TEXT NOT NULL,
                                content_hash TEXT,
                                upload_marker TEXT NOT NULL,
                                status TEXT NOT NULL,
                                staged_file_path TEXT,
                                temp_cleaned INTEGER NOT NULL,
                                retry_count INTEGER NOT NULL,
                                next_retry_at_ms INTEGER,
                                target_channel_id INTEGER,
                                target_channel_label TEXT,
                                telegram_message_id INTEGER,
                                caption_sent TEXT,
                                last_error_code TEXT,
                                last_error_message TEXT,
                                source_missing INTEGER NOT NULL,
                                created_at_ms INTEGER NOT NULL,
                                updated_at_ms INTEGER NOT NULL,
                                uploaded_at_ms INTEGER
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS scan_roots (
                                tree_uri TEXT PRIMARY KEY NOT NULL,
                                display_name TEXT NOT NULL,
                                last_scanned_at_ms INTEGER,
                                last_file_count INTEGER NOT NULL,
                                is_active INTEGER NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            "INSERT INTO scan_roots VALUES ('content://tree/legacy', 'Legacy', 100, 1, 1)"
                        )
                    }

                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        ).writableDatabase

        try {
            UploadDatabase.MIGRATION_1_2.migrate(db)
            db.query("SELECT is_skipped, priority_order FROM upload_items").close()
            db.query("SELECT target_channel_id, target_channel_label FROM scan_roots WHERE tree_uri = 'content://tree/legacy'").use { c ->
                assertTrue(c.moveToFirst())
                assertTrue(c.isNull(0))
                assertTrue(c.isNull(1))
            }
        } finally {
            db.close()
        }
    }
}
