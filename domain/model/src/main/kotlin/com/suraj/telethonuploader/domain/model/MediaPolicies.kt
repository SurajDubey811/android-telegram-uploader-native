package com.suraj.telethonuploader.domain.model

object TelegramLimits {
    const val STANDARD_MAX_UPLOAD_BYTES: Long = 2000L * 1024L * 1024L // 2,097,152,000 bytes
    const val PREMIUM_MAX_UPLOAD_BYTES: Long = 4000L * 1024L * 1024L // 4,194,304,000 bytes
    const val TELEGRAM_CAPTION_MAX_LEN: Int = 1024
    const val HISTORY_SCAN_LIMIT: Int = 100
    const val UPLOAD_MARKER_HEX_LENGTH: Int = 16

    fun maxUploadBytes(isPremium: Boolean): Long =
        if (isPremium) PREMIUM_MAX_UPLOAD_BYTES else STANDARD_MAX_UPLOAD_BYTES
}

object MediaFilter {
    val DEFAULT_SUPPORTED_EXTENSIONS: Set<String> = setOf(
        ".mp4",
        ".mkv",
        ".mov",
        ".avi",
        ".webm",
        ".flv",
        ".wmv",
        ".m4v",
        ".3gp",
        ".ts",
        ".mts",
        ".m2ts",
        ".mpg",
        ".mpeg",
        ".ogv",
        ".vob",
    )

    fun extractExtension(fileName: String): String {
        val lastDot = fileName.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == fileName.lastIndex) return ""
        return fileName.substring(lastDot).lowercase()
    }

    fun isSupportedVideo(
        fileName: String,
        supportedExtensions: Set<String> = DEFAULT_SUPPORTED_EXTENSIONS,
    ): Boolean {
        if (fileName.isBlank() || fileName.startsWith(".")) return false
        val ext = extractExtension(fileName)
        return ext.isNotEmpty() && ext in supportedExtensions
    }
}
