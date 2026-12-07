package com.suraj.telethonuploader.domain.model

data class UploadErrorGuidance(
    val title: String,
    val explanation: String,
    val nextStep: String,
)

object UploadErrorGuidanceFactory {
    fun create(status: UploadStatus, code: String?, message: String?): UploadErrorGuidance {
        if (status == UploadStatus.AMBIGUOUS) {
            return UploadErrorGuidance(
                title = "Telegram may have received this video",
                explanation = "The connection ended before the app could confirm the result.",
                nextStep = "Check the Telegram channel before retrying to avoid a duplicate.",
            )
        }
        val key = "${code.orEmpty()} ${message.orEmpty()}".uppercase()
        return when {
            "CHAT_WRITE_FORBIDDEN" in key || "SEND_VIDEOS_FORBIDDEN" in key ||
                "SEND_MEDIA_FORBIDDEN" in key || "USER_BANNED_IN_CHANNEL" in key -> UploadErrorGuidance(
                "This account cannot post to the channel",
                "Telegram rejected the upload because the account does not have permission to post there.",
                "Choose a channel where this account can post, or ask an admin to grant posting permission.",
            )
            "FILE_TOO_LARGE" in key || "FILE PARTS INVALID" in key -> UploadErrorGuidance(
                "This video is too large for the account",
                "Telegram refused the file because it exceeds the upload limit.",
                "Check the account’s current file limit or choose a smaller video.",
            )
            "FLOOD_WAIT" in key || "TOO MANY REQUESTS" in key || "RETRY AFTER" in key -> UploadErrorGuidance(
                "Telegram asked the app to wait",
                "The upload service is rate-limiting requests for this account.",
                "Wait for the retry delay to finish, then try again.",
            )
            "HISTORY_CHECK_FAILED" in key || "CHANNEL HISTORY" in key -> UploadErrorGuidance(
                "Could not verify the Telegram channel",
                "The app could not check whether this video is already present.",
                "Restore the connection and run the channel check before retrying.",
            )
            "SOURCE_MISSING" in key || "FILE NOT FOUND" in key || "PERMISSION_DENIED" in key || "PERMISSION DENIED" in key -> UploadErrorGuidance(
                "The app can no longer read this video",
                "The file may have moved, or Android folder access may have expired.",
                "Re-select the source folder and scan it again.",
            )
            "OFFLINE" in key || "NETWORK" in key || "TIMEOUT" in key || "CONNECTION" in key -> UploadErrorGuidance(
                "The connection interrupted the upload",
                "The app could not finish the transfer over the current network.",
                "Check the connection. If the result is marked ambiguous, verify the channel before retrying.",
            )
            else -> UploadErrorGuidance(
                "This upload could not finish",
                "${message?.takeIf { it.isNotBlank() } ?: "The app encountered an unexpected upload problem."}",
                "Check the video and channel settings, then retry when the cause is resolved.",
            )
        }
    }
}
