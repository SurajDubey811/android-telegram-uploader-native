package com.suraj.telethonuploader.core.storage

import android.content.Context
import android.os.StatFs
import com.suraj.telethonuploader.core.common.LogEntry
import com.suraj.telethonuploader.core.common.LogSink
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppDirectoryProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun stagingRootDir(): File = File(context.filesDir, "staging").apply { mkdirs() }

    fun jobStagingDir(jobId: Long): File = File(stagingRootDir(), "job_$jobId").apply { mkdirs() }

    fun tdlibRootDir(): File = File(context.filesDir, "tdlib").apply { mkdirs() }

    fun logsDir(): File = File(context.filesDir, "logs").apply { mkdirs() }
}

data class DeviceStorageStats(
    val totalDeviceBytes: Long = 0L,
    val availableDeviceBytes: Long = 0L,
    val stagingUsedBytes: Long = 0L,
    val tdlibCacheBytes: Long = 0L,
)

@Singleton
class DeviceStorageReader @Inject constructor(
    private val directoryProvider: AppDirectoryProvider,
) {
    fun readStats(): DeviceStorageStats {
        val stagingDir = directoryProvider.stagingRootDir()
        val tdlibDir = directoryProvider.tdlibRootDir()
        val (totalBytes, availableBytes) = runCatching {
            val statFs = StatFs(stagingDir.absolutePath)
            statFs.totalBytes to statFs.availableBytes
        }.getOrElse {
            stagingDir.totalSpace to stagingDir.usableSpace
        }
        return DeviceStorageStats(
            totalDeviceBytes = totalBytes.coerceAtLeast(0L),
            availableDeviceBytes = availableBytes.coerceAtLeast(0L),
            stagingUsedBytes = directorySize(stagingDir),
            tdlibCacheBytes = directorySize(tdlibDir),
        )
    }

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}

@Singleton
class FileDiagnosticLogSink @Inject constructor(
    private val directoryProvider: AppDirectoryProvider,
) : LogSink {
    private val lock = Any()
    private val dateFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private val currentLogFile: File
        get() = File(directoryProvider.logsDir(), "uploader.log")

    private val rotatedLogFile: File
        get() = File(directoryProvider.logsDir(), "uploader.log.1")

    override fun write(entry: LogEntry) {
        synchronized(lock) {
            val file = currentLogFile
            if (file.exists() && file.length() >= MAX_LOG_BYTES) {
                rotatedLogFile.delete()
                file.renameTo(rotatedLogFile)
            }
            val timestamp = dateFormatter.format(Date(entry.timestampMs))
            file.appendText("$timestamp [${entry.level.name}] [${entry.tag}] ${entry.message}\n")
        }
    }

    fun readRecentLines(maxLines: Int = 200): List<String> {
        synchronized(lock) {
            val file = currentLogFile
            if (!file.exists()) return emptyList()
            val lines = file.readLines()
            return if (lines.size <= maxLines) lines else lines.takeLast(maxLines)
        }
    }

    fun clearLogs() {
        synchronized(lock) {
            currentLogFile.delete()
            rotatedLogFile.delete()
        }
    }

    companion object {
        private const val MAX_LOG_BYTES = 2L * 1024L * 1024L
    }
}
