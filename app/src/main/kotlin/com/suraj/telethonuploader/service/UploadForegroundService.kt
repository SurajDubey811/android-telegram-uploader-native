package com.suraj.telethonuploader.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.suraj.telethonuploader.MainActivity
import com.suraj.telethonuploader.R
import com.suraj.telethonuploader.TelethonUploaderApp
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.EnginePhase
import com.suraj.telethonuploader.domain.model.UploadProgressSnapshot
import com.suraj.telethonuploader.domain.usecase.UploadServiceController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class UploadForegroundService : Service() {
    @Inject
    lateinit var uploadRepository: UploadRepository

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var serviceController: UploadServiceController

    @Inject
    lateinit var dispatchers: AppDispatchers

    @Inject
    lateinit var logger: RedactingLogger

    private val serviceScope by lazy { CoroutineScope(SupervisorJob() + dispatchers.io) }
    private var uploadJob: Job? = null
    private var progressObserverJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TelethonUploaderApp.ensureNotificationChannels(this)
        when (intent?.action) {
            ACTION_PAUSE_AFTER_CURRENT -> {
                uploadRepository.pauseAfterCurrent()
                return START_NOT_STICKY
            }
            ACTION_STOP_NOW -> {
                uploadRepository.stopNow()
                return START_NOT_STICKY
            }
            ACTION_START_UPLOAD, null -> {
                val includeFailed = intent?.getBooleanExtra(EXTRA_INCLUDE_FAILED, false) ?: false
                startForegroundWithType(
                    buildProgressNotification(uploadRepository.progress.value)
                )
                if (uploadJob?.isActive != true) {
                    launchUploadRunner(includeFailed)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID_PROGRESS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID_PROGRESS, notification)
        }
    }

    private fun launchUploadRunner(includeFailed: Boolean) {
        progressObserverJob?.cancel()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var lastNotifiedAtMs = 0L
        progressObserverJob = serviceScope.launch {
            uploadRepository.progress.collectLatest { snap ->
                val now = System.currentTimeMillis()
                if (now - lastNotifiedAtMs >= 450L || !snap.isRunning) {
                    lastNotifiedAtMs = now
                    nm.notify(NOTIFICATION_ID_PROGRESS, buildProgressNotification(snap))
                }
            }
        }

        uploadJob = serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TelethonUploader::UploadWakeLock",
            ).apply { setReferenceCounted(false) }

            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val wifiLock = runCatching {
                wifiManager?.createWifiLock(wifiMode, "TelethonUploader::WifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }.getOrNull()

            try {
                runCatching { wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS) }
                runCatching { wifiLock?.acquire() }

                val summary = uploadRepository.runUploadPipeline(includeFailed = includeFailed)
                val settings = runCatching { settingsRepository.currentSettings() }.getOrNull()
                if (settings?.autoResumeOnNetworkRecovery == true) {
                    val remainingPending = runCatching { uploadRepository.queueSummary.first().pendingCount }.getOrDefault(0)
                    val interruptedByNetworkOrError = summary.pausedForNetwork ||
                        (summary.failureReason != null && !summary.pausedByUser && !summary.stoppedByUser)
                    if (remainingPending > 0 && interruptedByNetworkOrError) {
                        serviceController.scheduleRecoveryCheck()
                    } else if (remainingPending == 0 || summary.pausedByUser || summary.stoppedByUser) {
                        serviceController.cancelScheduledRecovery()
                    }
                }
                val summaryMsg = when {
                    summary.failureReason != null -> summary.failureReason!!
                    summary.pausedForNetwork -> "Paused for network after ${summary.uploadedCount} upload(s)"
                    summary.pausedByUser -> "Paused after ${summary.uploadedCount} upload(s)"
                    summary.stoppedByUser -> "Stopped (${summary.uploadedCount} uploaded, ${summary.ambiguousCount} ambiguous)"
                    else -> "Done: ${summary.uploadedCount} uploaded, ${summary.dedupSkippedCount} deduped, ${summary.failedCount} failed, ${summary.ambiguousCount} ambiguous"
                }
                nm.notify(NOTIFICATION_ID_SUMMARY, buildSummaryNotification(summaryMsg))
            } catch (t: Throwable) {
                logger.error(TAG, "Foreground service run failed unexpectedly", t)
                nm.notify(NOTIFICATION_ID_SUMMARY, buildSummaryNotification("Upload stopped: ${t.message}"))
            } finally {
                runCatching { if (wakeLock.isHeld) wakeLock.release() }
                runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
                progressObserverJob?.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        uploadRepository.stopNow()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, foregroundServiceType: Int) {
        logger.warn(TAG, "Data-transfer foreground service reached Android's execution limit")
        uploadRepository.stopNow()
        nmNotifyTimeout()
        progressObserverJob?.cancel()
        uploadJob?.cancel(CancellationException("Android data-transfer time limit reached"))
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun nmNotifyTimeout() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            NOTIFICATION_ID_SUMMARY,
            buildSummaryNotification("Android paused this long transfer. Open the app to resume; check Recovery if the current video was interrupted."),
        )
    }

    private fun buildProgressNotification(snap: UploadProgressSnapshot): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, UploadForegroundService::class.java).apply { action = ACTION_PAUSE_AFTER_CURRENT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, UploadForegroundService::class.java).apply { action = ACTION_STOP_NOW },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = snap.currentFileName?.let { fileName ->
            val phaseLabel = when (snap.phase) {
                EnginePhase.STAGING -> "Preparing video"
                EnginePhase.UPLOADING -> "Uploading video"
                EnginePhase.WAITING_RETRY_OR_FLOOD -> "Waiting for Telegram"
                EnginePhase.PAUSING_AFTER_CURRENT -> "Finishing current video"
                EnginePhase.PAUSED -> "Uploads paused"
                EnginePhase.CHECKING_PREREQUISITES -> "Checking upload settings"
                else -> "Preparing upload"
            }
            "$phaseLabel · $fileName"
        } ?: "Telegram Video Uploader"

        val progressText = when {
            snap.phase == EnginePhase.STAGING ->
                "Copying to private staging storage · ${Formatting.formatBytes(snap.currentBytesTransferred)} / ${Formatting.formatBytes(snap.currentTotalBytes)}"
            snap.phase == EnginePhase.WAITING_RETRY_OR_FLOOD && snap.floodWaitRemainingSeconds > 0L ->
                "Telegram asked the app to wait · retry in ${Formatting.formatDurationSeconds(snap.floodWaitRemainingSeconds)}"
            snap.phase == EnginePhase.WAITING_RETRY_OR_FLOOD ->
                "A temporary transfer issue occurred · waiting before retry"
            snap.phase == EnginePhase.PAUSING_AFTER_CURRENT ->
                "The current video will finish before the queue pauses"
            snap.currentTotalBytes > 0L -> {
            val pct = (snap.currentFraction * 100f).toInt().coerceIn(0, 100)
            val speed = Formatting.formatSpeed(snap.currentSpeedBytesPerSec)
            val eta = Formatting.formatDurationSeconds(snap.etaSeconds)
            val nextPart = snap.nextStagingFileName?.let { nextName ->
                val nextPct = (snap.nextStagingFraction * 100f).toInt().coerceIn(0, 100)
                " • Staging next: $nextName ($nextPct%)"
            }.orEmpty()
                val runProgress = if (snap.totalInRun > 1) " · ${snap.processedInRun}/${snap.totalInRun} videos" else ""
                "$pct% · ${Formatting.formatBytes(snap.currentBytesTransferred)} / ${Formatting.formatBytes(snap.currentTotalBytes)} · $speed · ETA $eta$runProgress$nextPart"
            }
            else -> snap.statusMessage
        }

        val builder = NotificationCompat.Builder(this, TelethonUploaderApp.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle(title)
            .setContentText(progressText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "Pause", pauseIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)

        if (snap.currentTotalBytes > 0L) {
            builder.setProgress(100, (snap.currentFraction * 100f).toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun buildSummaryNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, TelethonUploaderApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_upload_done)
            .setContentTitle("Telegram Video Uploader")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
    }

    companion object {
        private const val TAG = "UploadForegroundSvc"
        private const val NOTIFICATION_ID_PROGRESS = 1001
        private const val NOTIFICATION_ID_SUMMARY = 1002
        private const val WAKE_LOCK_TIMEOUT_MS = 5L * 60L * 60L * 1000L + 50L * 60L * 1000L

        const val ACTION_START_UPLOAD = "com.suraj.telethonuploader.action.START"
        const val ACTION_PAUSE_AFTER_CURRENT = "com.suraj.telethonuploader.action.PAUSE"
        const val ACTION_STOP_NOW = "com.suraj.telethonuploader.action.STOP"
        const val EXTRA_INCLUDE_FAILED = "include_failed"

        fun startIntent(context: Context, includeFailed: Boolean): Intent =
            Intent(context, UploadForegroundService::class.java).apply {
                action = ACTION_START_UPLOAD
                putExtra(EXTRA_INCLUDE_FAILED, includeFailed)
            }
    }
}
