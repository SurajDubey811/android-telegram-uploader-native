package com.suraj.telethonuploader.core.common

import java.util.Locale
import kotlin.math.roundToLong

object Formatting {
    fun parentFolderPath(relativePath: String, fileName: String): String? {
        val normalizedPath = relativePath.replace('\\', '/').trim('/')
        if (normalizedPath.isBlank()) return null

        val normalizedFileName = fileName.replace('\\', '/').substringAfterLast('/').trim()
        val lastPathSegment = normalizedPath.substringAfterLast('/')
        if (lastPathSegment != normalizedFileName) return normalizedPath

        return normalizedPath.substringBeforeLast('/', missingDelimiterValue = "")
            .takeIf { it.isNotBlank() }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024.0 && index < units.lastIndex) {
            value /= 1024.0
            index++
        }
        return if (index == 0) {
            "$bytes B"
        } else {
            String.format(Locale.US, "%.2f %s", value, units[index])
        }
    }

    fun formatSpeed(bytesPerSecond: Double): String {
        if (bytesPerSecond <= 0.0) return "0 B/s"
        return "${formatBytes(bytesPerSecond.roundToLong())}/s"
    }

    fun formatDurationSeconds(seconds: Long?): String {
        if (seconds == null || seconds < 0L) return "--"
        val hrs = seconds / 3600L
        val mins = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        return when {
            hrs > 0 -> String.format(Locale.US, "%dh %02dm %02ds", hrs, mins, secs)
            mins > 0 -> String.format(Locale.US, "%dm %02ds", mins, secs)
            else -> "${secs}s"
        }
    }

    fun maskPhone(phone: String?): String {
        val clean = phone?.trim().orEmpty()
        if (clean.isEmpty()) return "Not linked"
        if (clean.length <= 4) return "****"
        return "*".repeat((clean.length - 4).coerceAtLeast(3)) + clean.takeLast(4)
    }
}
