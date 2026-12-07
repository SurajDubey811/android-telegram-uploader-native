package com.suraj.telethonuploader.data.telegram

import java.io.IOException

open class TelegramGatewayException(
    val code: Int,
    override val message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

class TelegramFloodWaitException(
    val waitSeconds: Long,
    code: Int = 429,
    message: String = "FLOOD_WAIT_$waitSeconds",
) : TelegramGatewayException(code, message)

class TelegramUploadStallException(
    message: String,
) : TelegramGatewayException(408, message)

class ChannelNotFoundException(
    message: String,
) : TelegramGatewayException(404, message)

class ChannelAmbiguousException(
    message: String,
) : TelegramGatewayException(409, message)

object FloodWaitParser {
    private val FLOOD_PATTERNS = listOf(
        Regex("""(?i)FLOOD_WAIT_(\d+)"""),
        Regex("""(?i)retry\s+after\s+(\d+)"""),
        Regex("""(?i)a\s+wait\s+of\s+(\d+)\s+seconds"""),
    )

    fun extractWaitSeconds(code: Int, message: String?): Long? {
        val text = message.orEmpty()
        for (pattern in FLOOD_PATTERNS) {
            val match = pattern.find(text)
            if (match != null) {
                return match.groupValues[1].toLongOrNull()?.coerceAtLeast(1L)
            }
        }
        if (code == 429) {
            Regex("""(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let {
                return it.coerceAtLeast(1L)
            }
        }
        return null
    }
}
