package com.suraj.telethonuploader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.data.repository.AuthRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class TelethonUploaderApp : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var uploadRepository: UploadRepository

    @Inject
    lateinit var authRepository: AuthRepository

    @Inject
    lateinit var dispatchers: AppDispatchers

    @Inject
    lateinit var logger: RedactingLogger

    private val appScope by lazy { CoroutineScope(SupervisorJob() + dispatchers.io) }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        appScope.launch {
            runCatching { uploadRepository.runStartupRecovery() }
                .onFailure { logger.warn("AppStartup", "Startup recovery check failed", it) }
            runCatching { authRepository.initializeIfConfigured() }
                .onFailure { logger.warn("AppStartup", "TDLib startup init check failed", it) }
        }
    }

    companion object {
        const val CHANNEL_PROGRESS = "upload_progress"
        const val CHANNEL_STATUS = "upload_status"

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS,
                context.getString(R.string.notif_channel_progress_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notif_channel_progress_desc)
                setShowBadge(false)
            }
            val statusChannel = NotificationChannel(
                CHANNEL_STATUS,
                context.getString(R.string.notif_channel_status_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.notif_channel_status_desc)
            }
            nm.createNotificationChannel(progressChannel)
            nm.createNotificationChannel(statusChannel)
        }
    }
}
