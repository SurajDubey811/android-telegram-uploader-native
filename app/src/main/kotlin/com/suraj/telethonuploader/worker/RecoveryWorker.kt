package com.suraj.telethonuploader.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.suraj.telethonuploader.R
import com.suraj.telethonuploader.TelethonUploaderApp
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first

@HiltWorker
class RecoveryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val uploadRepository: UploadRepository,
    private val settingsRepository: SettingsRepository,
    private val logger: RedactingLogger,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            TelethonUploaderApp.ensureNotificationChannels(applicationContext)
            uploadRepository.runStartupRecovery()
            uploadRepository.cleanupSafeTempArtifacts()

            val settings = settingsRepository.currentSettings()
            if (!settings.autoResumeOnNetworkRecovery) {
                return Result.success()
            }
            if (uploadRepository.isUploadRunning) {
                return Result.success()
            }

            val summary = uploadRepository.queueSummary.first()
            if (summary.pendingCount <= 0) {
                return Result.success()
            }

            // Safely promote worker to DataSync foreground execution instead of violating Android 12+ background FGS restrictions
            runCatching {
                setForeground(createWorkerForegroundInfo())
            }.onFailure { err ->
                logger.warn(TAG, "Worker foreground promotion unavailable; running constrained check", err)
            }

            val runSummary = uploadRepository.runUploadPipeline(includeFailed = false)
            if (runSummary.failureReason != null && !runSummary.pausedByUser) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (t: Throwable) {
            logger.error(TAG, "RecoveryWorker failed", t)
            Result.retry()
        }
    }

    private fun createWorkerForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(
            applicationContext,
            TelethonUploaderApp.CHANNEL_PROGRESS,
        )
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle("Resuming Video Uploads")
            .setContentText("Checking queue & uploading pending videos safely")
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(WORKER_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(WORKER_NOTIF_ID, notification)
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "telethon_uploader_recovery_work"
        private const val TAG = "RecoveryWorker"
        private const val WORKER_NOTIF_ID = 1003
    }
}
