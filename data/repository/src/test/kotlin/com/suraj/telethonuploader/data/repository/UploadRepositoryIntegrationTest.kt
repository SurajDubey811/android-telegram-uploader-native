package com.suraj.telethonuploader.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.database.UploadDatabase
import com.suraj.telethonuploader.core.network.ConnectivityObserver
import com.suraj.telethonuploader.core.network.NetworkState
import com.suraj.telethonuploader.core.storage.AppDirectoryProvider
import com.suraj.telethonuploader.core.storage.DeviceStorageReader
import com.suraj.telethonuploader.core.storage.SettingsStorage
import com.suraj.telethonuploader.data.media.FingerprintGenerator
import com.suraj.telethonuploader.data.media.SafDeleteOutcome
import com.suraj.telethonuploader.data.media.SafTreeReader
import com.suraj.telethonuploader.domain.model.ChannelPermissionStatus
import com.suraj.telethonuploader.domain.model.DryRunDisposition
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.TelegramAccount
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import com.suraj.telethonuploader.domain.upload.ChannelHistoryMatch
import com.suraj.telethonuploader.domain.upload.DiscoveredSafVideo
import com.suraj.telethonuploader.domain.upload.ErrorClassifier
import com.suraj.telethonuploader.domain.upload.MediaStageGateway
import com.suraj.telethonuploader.domain.upload.ReconcileAmbiguousEngine
import com.suraj.telethonuploader.domain.upload.SequentialUploadEngine
import com.suraj.telethonuploader.domain.upload.StagedMediaResult
import com.suraj.telethonuploader.domain.upload.TelegramGateway
import com.suraj.telethonuploader.domain.upload.TelegramSendResult
import com.suraj.telethonuploader.domain.upload.VideoDimensions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UploadRepositoryIntegrationTest {
    private lateinit var db: UploadDatabase
    private lateinit var repository: UploadRepository
    private lateinit var settingsStorage: SettingsStorage
    private var now = 5_000L

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = object : Clock { override fun nowMs(): Long = now }
        val logger = RedactingLogger(clock)
        db = Room.inMemoryDatabaseBuilder(context, UploadDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settingsStorage = SettingsStorage(context)
        val dao = db.uploadDao()
        val storeGateway = UploadStoreGatewayImpl(dao, clock, logger)
        val mediaStage = StubMediaStage()
        val telegram = StubTelegramGateway()
        val engine = SequentialUploadEngine(storeGateway, mediaStage, telegram, ErrorClassifier(), clock, logger)
        val reconcile = ReconcileAmbiguousEngine(storeGateway, telegram, mediaStage, logger)

        repository = UploadRepository(
            dao = dao,
            storeGateway = storeGateway,
            safTreeReader = StubSafReader(),
            fingerprintGenerator = FingerprintGenerator(),
            mediaStage = mediaStage,
            telegram = telegram,
            sequentialEngine = engine,
            reconcileEngine = reconcile,
            connectivityObserver = object : ConnectivityObserver {
                override val networkState: StateFlow<NetworkState> = MutableStateFlow(NetworkState(true, true, false, "Wi-Fi"))
                override fun currentState(): NetworkState = networkState.value
            },
            settingsStorage = settingsStorage,
            deviceStorageReader = DeviceStorageReader(AppDirectoryProvider(context)),
            dispatchers = AppDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Main),
            clock = clock,
            logger = logger,
        )
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun scanDryRunAndEndToEndUploadWithRoomPersistence() = runTest {
        settingsStorage.updateSettings {
            it.copy(selectedChannelId = -100123L, selectedChannelTitle = "Repo Channel")
        }

        val scan = repository.scanFolder("content://tree/videos")
        assertEquals(2, scan.totalFound)
        assertEquals(2, scan.newlyAdded)

        val dry = repository.dryRun()
        assertEquals(1, dry.wouldUploadCount)
        assertEquals(1, dry.oversizedCount)
        assertEquals(DryRunDisposition.WOULD_UPLOAD, dry.entries.first { it.fileName == "normal.mp4" }.disposition)
        assertEquals(DryRunDisposition.OVERSIZED, dry.entries.first { it.fileName == "oversized.mp4" }.disposition)

        val summary = repository.runUploadPipeline(includeFailed = false)
        assertEquals(1, summary.uploadedCount)
        assertEquals(1, summary.failedCount)

        val items = repository.allItems.first()
        val uploaded = items.first { it.fileName == "normal.mp4" }
        val failed = items.first { it.fileName == "oversized.mp4" }
        assertEquals(UploadStatus.UPLOADED, uploaded.status)
        assertEquals(333L, uploaded.telegramMessageId)
        assertEquals(true, uploaded.tempCleaned)
        assertEquals(UploadStatus.FAILED, failed.status)
    }

    @Test
    fun switchingFoldersScopesQueueDryRunAndUploadToActiveFolderOnly() = runTest {
        settingsStorage.updateSettings {
            it.copy(selectedChannelId = -100123L, selectedChannelTitle = "Repo Channel")
        }

        // Select Folder A (leaves items PENDING)
        repository.scanFolder("content://tree/folderA")
        assertEquals(2, repository.activeRootItems.first().size)

        // Switch to Folder B
        repository.scanFolder("content://tree/folderB")
        val activeItemsB = repository.activeRootItems.first()
        assertEquals(listOf("b_clip.mp4"), activeItemsB.map { it.fileName })
        assertEquals(1, repository.queueSummary.first().totalDiscovered)

        // Dry run & upload pipeline only process Folder B
        val dryB = repository.dryRun()
        assertEquals(listOf("b_clip.mp4"), dryB.entries.map { it.fileName })

        val summary = repository.runUploadPipeline(includeFailed = false)
        assertEquals(1, summary.uploadedCount)
        assertEquals(0, summary.failedCount)

        // Folder A's items remain untouched PENDING while Folder B is UPLOADED
        val all = repository.allItems.first()
        assertEquals(UploadStatus.UPLOADED, all.first { it.fileName == "b_clip.mp4" }.status)
        assertEquals(UploadStatus.PENDING, all.first { it.fileName == "normal.mp4" }.status)

        // Switching back to Folder A scopes active view back to Folder A without losing Folder B history
        repository.scanFolder("content://tree/folderA")
        assertEquals(listOf("normal.mp4", "oversized.mp4"), repository.activeRootItems.first().map { it.fileName })
        assertEquals(UploadStatus.UPLOADED, repository.allItems.first().first { it.fileName == "b_clip.mp4" }.status)
    }

    @Test
    fun deleteUploadedSourceFilesOnlyDeletesConfirmedUploadedItemsAndMarksSourceMissing() = runTest {
        settingsStorage.updateSettings {
            it.copy(selectedChannelId = -100123L, selectedChannelTitle = "Repo Channel")
        }
        repository.scanFolder("content://tree/videos")
        repository.runUploadPipeline(includeFailed = false)

        val delSummary = repository.deleteUploadedSourceFiles(activeFolderOnly = true)
        assertEquals(1, delSummary.deletedCount)
        assertEquals(10_000L, delSummary.freedBytes)
        assertEquals(0, delSummary.permissionDeniedCount)

        val items = repository.activeRootItems.first()
        assertEquals(true, items.first { it.fileName == "normal.mp4" }.sourceMissing)
        assertEquals(false, items.first { it.fileName == "oversized.mp4" }.sourceMissing)

        // Calling again should find 0 remaining deletable files
        val secondSummary = repository.deleteUploadedSourceFiles(activeFolderOnly = true)
        assertEquals(0, secondSummary.deletedCount)
    }

    @Test
    fun switchActiveFolderAndPerFolderTargetChannelPreserveHistoryAndChannelOverride() = runTest {
        settingsStorage.updateSettings {
            it.copy(selectedChannelId = -100123L, selectedChannelTitle = "Default Chan")
        }

        repository.scanFolder("content://tree/folderA")
        repository.setFolderTargetChannel(
            "content://tree/folderA",
            TargetChannel(-100555L, "Custom A", "custom_a", true, true),
        )
        repository.scanFolder("content://tree/folderB")

        val rootsAfterB = repository.scanRoots.first()
        assertEquals("content://tree/folderB", rootsAfterB.first { it.isActive }.treeUri)

        // 1-tap switch back to Folder A and verify custom channel survived re-scan
        repository.switchActiveFolder("content://tree/folderA")
        val activeA = repository.scanRoots.first().first { it.isActive }
        assertEquals("content://tree/folderA", activeA.treeUri)
        assertEquals(-100555L, activeA.targetChannelId)
        assertEquals("@custom_a (Custom A)", activeA.targetChannelLabel)
    }
}

private class StubSafReader : SafTreeReader {
    val deletedUris = mutableListOf<String>()
    override fun takeReadPermission(treeUri: android.net.Uri) = Unit
    override fun hasPersistedReadPermission(treeUri: android.net.Uri): Boolean = true
    override fun getTreeDisplayName(treeUri: android.net.Uri): String = "1DMP Videos"
    override fun deleteDocument(documentUri: android.net.Uri): SafDeleteOutcome {
        deletedUris += documentUri.toString()
        return SafDeleteOutcome.DELETED
    }
    override fun scanVideosRecursively(treeUri: android.net.Uri, supportedExtensions: Set<String>): List<DiscoveredSafVideo> =
        if (treeUri.toString().endsWith("folderB")) {
            listOf(
                DiscoveredSafVideo(
                    treeUri = treeUri.toString(),
                    documentUri = "content://doc/b1",
                    relativePath = "b_clip.mp4",
                    fileName = "b_clip.mp4",
                    mimeType = "video/mp4",
                    sizeBytes = 12_000L,
                    lastModifiedMs = 300L,
                )
            )
        } else {
            listOf(
                DiscoveredSafVideo(
                    treeUri = treeUri.toString(),
                    documentUri = "content://doc/1",
                    relativePath = "sub/normal.mp4",
                    fileName = "normal.mp4",
                    mimeType = "video/mp4",
                    sizeBytes = 10_000L,
                    lastModifiedMs = 100L,
                ),
                DiscoveredSafVideo(
                    treeUri = treeUri.toString(),
                    documentUri = "content://doc/2",
                    relativePath = "sub/oversized.mp4",
                    fileName = "oversized.mp4",
                    mimeType = "video/mp4",
                    sizeBytes = 3_000_000_000L, // > 2000 MiB standard limit
                    lastModifiedMs = 200L,
                ),
            )
        }
}

private class StubMediaStage : MediaStageGateway {
    override suspend fun stageVideoCopy(item: UploadItem, onCopyProgress: (Long, Long) -> Unit): StagedMediaResult =
        StagedMediaResult("/tmp/job_${item.id}/${item.fileName}", item.sizeBytes, "sha256:${item.id}", 5, 1280, 720, false)
    override suspend fun isStagedCopyIntact(stagedFilePath: String?, expectedSizeBytes: Long): Boolean = true
    override suspend fun computeContentHash(stagedFilePath: String): String = "sha256:test"
    override suspend fun readVideoMetadata(stagedFilePath: String): VideoDimensions = VideoDimensions(5, 1280, 720)
    override suspend fun deleteStagedFileAndJobDir(stagedFilePath: String?, jobId: Long): Boolean = true
    override suspend fun deleteOrphanPath(path: String): Boolean = true
    override suspend fun enforceStagingCapAndSweepOrphans(protectedJobIds: Set<Long>, maxStagingCapBytes: Long) = Unit
}

private class StubTelegramGateway : TelegramGateway {
    private val acct = TelegramAccount(1L, "Repo User", "repouser", "***0000", false)
    override val authState: StateFlow<TelegramAuthState> = MutableStateFlow(TelegramAuthState.Ready(acct))
    override suspend fun initializeIfConfigured() = Unit
    override suspend fun saveCredentialsAndInit(credentials: TelegramCredentials) = Unit
    override suspend fun submitPhoneNumber(phone: String) = Unit
    override suspend fun submitOtpCode(code: String) = Unit
    override suspend fun submit2FaPassword(password: String) = Unit
    override suspend fun logout() = Unit
    override suspend fun getCurrentAccount(refresh: Boolean): TelegramAccount = acct
    override suspend fun listWritableChannels(): List<TargetChannel> = emptyList()
    override suspend fun resolveChannel(query: String): TargetChannel = TargetChannel(-100123L, "Repo Channel", "repo", true, true)
    override suspend fun checkChannelPermission(chatId: Long): ChannelPermissionStatus = ChannelPermissionStatus(true, true, true, "OK")
    override suspend fun findMessageByMarker(chatId: Long, marker: String, limit: Int): ChannelHistoryMatch? = null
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
    ): TelegramSendResult = TelegramSendResult(333L, caption)
}
