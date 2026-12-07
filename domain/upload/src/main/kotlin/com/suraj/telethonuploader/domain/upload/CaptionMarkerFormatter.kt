package com.suraj.telethonuploader.domain.upload

import com.suraj.telethonuploader.domain.model.CaptionStyle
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
        relativePath: String = "",
        captionStyle: CaptionStyle = CaptionStyle.FILENAME_AND_MARKER,
    ): String {
        val cleanMarker = uploadMarker.trim()
        if (captionStyle == CaptionStyle.MARKER_ONLY) {
            return if (cleanMarker.isNotEmpty()) cleanMarker.take(maxLen) else fileName.trim().ifEmpty { "video" }.take(maxLen)
        }
        val cleanName = fileName.trim().ifEmpty { "video" }
        val tagsLine = if (captionStyle == CaptionStyle.FILENAME_SUBFOLDER_TAGS) {
            buildSubfolderTags(relativePath)
        } else {
            ""
        }
        val suffix = buildString {
            if (tagsLine.isNotEmpty()) {
                append('\n')
                append(tagsLine)
            }
            if (cleanMarker.isNotEmpty()) {
                append('\n')
                append(cleanMarker)
            }
        }
        if (suffix.isEmpty()) {
            return cleanName.take(maxLen)
        }
        if (cleanName.length + suffix.length <= maxLen) {
            return "$cleanName$suffix"
        }
        val markerOnlySuffix = if (cleanMarker.isNotEmpty()) "\n$cleanMarker" else ""
        val effectiveSuffix = if (cleanName.length + markerOnlySuffix.length <= maxLen || suffix.length >= maxLen) {
            markerOnlySuffix
        } else {
            suffix
        }
        val availableForName = (maxLen - effectiveSuffix.length).coerceAtLeast(0)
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
        return "$truncatedName$effectiveSuffix".take(maxLen)
    }

    internal fun buildSubfolderTags(relativePath: String): String {
        val normalized = relativePath.replace('\\', '/').trim('/')
        val segments = normalized.split('/').dropLast(1) // exclude filename
        if (segments.isEmpty()) return ""
        return segments
            .mapNotNull { seg ->
                val sanitized = seg.trim()
                    .replace(Regex("[^A-Za-z0-9_]+"), "_")
                    .trim('_')
                if (sanitized.isEmpty()) null else "#$sanitized"
            }
            .distinct()
            .take(5)
            .joinToString(" ")
    }
}
