package com.suraj.telethonuploader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.suraj.telethonuploader.service.UploadForegroundService
import com.suraj.telethonuploader.worker.RecoveryWorker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.QueueSummary
import com.suraj.telethonuploader.domain.model.UploadSettings
import com.suraj.telethonuploader.domain.upload.EngineRunSummary
import com.suraj.telethonuploader.domain.upload.StartupRecoverySummary

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServiceAndRecoveryWorkerTest {
    @Test
    fun buildStartIntentSetsActionAndIncludeFailedExtra() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val normalIntent = UploadForegroundService.startIntent(context, includeFailed = false)
        assertEquals(UploadForegroundService.ACTION_START_UPLOAD, normalIntent.action)
        assertFalse(normalIntent.getBooleanExtra(UploadForegroundService.EXTRA_INCLUDE_FAILED, true))

        val retryIntent = UploadForegroundService.startIntent(context, includeFailed = true)
        assertTrue(retryIntent.getBooleanExtra(UploadForegroundService.EXTRA_INCLUDE_FAILED, false))
    }

    @Test
    fun recoveryWorkerRunsStartupResetAndSkipsRunWhenAutoResumeDisabled() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uploadRepo = mockk<UploadRepository>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>()
        val logger = RedactingLogger(object : Clock { override fun nowMs(): Long = 1_000L })

        coEvery { uploadRepo.runStartupRecovery() } returns StartupRecoverySummary(emptyList(), emptyList(), emptyList())
        coEvery { settingsRepo.currentSettings() } returns UploadSettings(autoResumeOnNetworkRecovery = false)

        val worker = TestListenableWorkerBuilder<RecoveryWorker>(context)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters,
                ): ListenableWorker = RecoveryWorker(
                    appContext = appContext,
                    workerParams = workerParameters,
                    uploadRepository = uploadRepo,
                    settingsRepository = settingsRepo,
                    logger = logger,
                )
            })
            .build()

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { uploadRepo.runStartupRecovery() }
        coVerify(exactly = 1) { uploadRepo.cleanupSafeTempArtifacts() }
        coVerify(exactly = 0) { uploadRepo.runUploadPipeline(any()) }
    }

    @Test
    fun recoveryWorkerResumesPendingQueueWhenAutoResumeEnabledAndNotRunning() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uploadRepo = mockk<UploadRepository>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>()
        val logger = RedactingLogger(object : Clock { override fun nowMs(): Long = 1_000L })

        coEvery { uploadRepo.runStartupRecovery() } returns StartupRecoverySummary(emptyList(), emptyList(), emptyList())
        every { uploadRepo.isUploadRunning } returns false
        every { uploadRepo.queueSummary } returns flowOf(QueueSummary(totalDiscovered = 3, pendingCount = 2))
        coEvery { settingsRepo.currentSettings() } returns UploadSettings(autoResumeOnNetworkRecovery = true)
        coEvery { uploadRepo.runUploadPipeline(false) } returns EngineRunSummary(totalConsidered = 2, uploadedCount = 2)

        val worker = TestListenableWorkerBuilder<RecoveryWorker>(context)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters,
                ): ListenableWorker = RecoveryWorker(
                    appContext = appContext,
                    workerParams = workerParameters,
                    uploadRepository = uploadRepo,
                    settingsRepository = settingsRepo,
                    logger = logger,
                )
            })
            .build()

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { uploadRepo.runUploadPipeline(false) }
    }
}
