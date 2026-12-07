package com.suraj.telethonuploader.service

import android.content.Context
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.usecase.UploadServiceController
import com.suraj.telethonuploader.worker.RecoveryWorker
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidUploadServiceController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val uploadRepository: UploadRepository,
    private val settingsRepository: SettingsRepository,
    private val dispatchers: AppDispatchers,
    private val logger: RedactingLogger,
) : UploadServiceController {

    private val scope by lazy { CoroutineScope(SupervisorJob() + dispatchers.io) }

    override fun startUpload(includeFailed: Boolean) {
        if (uploadRepository.isUploadRunning) {
            logger.info(TAG, "Upload pipeline already running; ignoring duplicate start")
            return
        }
        cancelScheduledRecovery()
        val intent = UploadForegroundService.startIntent(context, includeFailed)
        ContextCompat.startForegroundService(context, intent)
    }

    override fun pauseAfterCurrent() {
        uploadRepository.pauseAfterCurrent()
        cancelScheduledRecovery()
    }

    override fun stopNow() {
        uploadRepository.stopNow()
        cancelScheduledRecovery()
    }

    override fun scheduleRecoveryCheck() {
        scope.launch {
            val settings = settingsRepository.currentSettings()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .setRequiresCharging(settings.requireCharging)
                .build()

            val request = OneTimeWorkRequestBuilder<RecoveryWorker>()
                .setInitialDelay(15L, TimeUnit.SECONDS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                RecoveryWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }

    override fun cancelScheduledRecovery() {
        // Never cancel an already running upload; only cancel queued/blocked auto-resume work
        if (!uploadRepository.isUploadRunning) {
            WorkManager.getInstance(context).cancelUniqueWork(RecoveryWorker.UNIQUE_WORK_NAME)
        }
    }

    companion object {
        private const val TAG = "ServiceController"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AppServiceModule {
    @Binds
    @Singleton
    abstract fun bindUploadServiceController(impl: AndroidUploadServiceController): UploadServiceController
}
