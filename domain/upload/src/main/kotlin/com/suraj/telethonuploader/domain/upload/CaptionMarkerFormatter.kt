package com.suraj.telethonuploader.domain.upload

import com.suraj.telethonuploader.domain.model.MediaFilter
import com.suraj.telethonuploader.domain.model.TelegramLimits

object CaptionMarkerFormatter {
    fun buildMarker(metadataFingerprint: String): String {
        val hexPrefix = metadataFingerprint.trim().take(TelegramLimits.UPLOAD_MARKER_HEX_LENGTH)
        return "[vid:$hexPrefix]"
    }

    /**
     * Produces caption preserving both full file extension and upload marker `[vid:...]`
     * within Telegram's 1024-character limit (direct port of Python `build_video_caption`).
     */
    fun buildCaption(
        fileName: String,
        uploadMarker: String,
        maxLen: Int = TelegramLimits.TELEGRAM_CAPTION_MAX_LEN,
    ): String {
        val cleanName = fileName.trim().ifEmpty { "video" }
        val cleanMarker = uploadMarker.trim()
        if (cleanMarker.isEmpty()) {
            return cleanName.take(maxLen)
        }
        val suffix = "\n$cleanMarker"
        if (cleanName.length + suffix.length <= maxLen) {
            return "$cleanName$suffix"
        }
        val availableForName = (maxLen - suffix.length).coerceAtLeast(0)
        if (availableForName == 0) {
            return cleanMarker.take(maxLen)
        }
        val ext = MediaFilter.extractExtension(cleanName)
        val stem = if (ext.isNotEmpty() && cleanName.length > ext.length) {
            cleanName.dropLast(ext.length)
        } else {
            cleanName
        }
        val truncatedName = if (ext.isNotEmpty() && availableForName > ext.length + 1) {
            val maxStemLen = (availableForName - ext.length - 1).coerceAtLeast(1)
            "${stem.take(maxStemLen)}…$ext"
        } else {
            cleanName.take(availableForName)
        }
        return "$truncatedName$suffix".take(maxLen)
    }
}
