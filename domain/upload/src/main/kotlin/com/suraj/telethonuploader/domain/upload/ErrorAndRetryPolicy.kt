package com.suraj.telethonuploader.domain.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

sealed interface ClassifiedError {
    val code: String
    val message: String

    data class FloodWait(
        val waitSeconds: Long,
        override val code: String = "FLOOD_WAIT",
        override val message: String,
    ) : ClassifiedError

    data class Permanent(
        override val code: String,
        override val message: String,
    ) : ClassifiedError

    data class AmbiguousSend(
        override val code: String,
        override val message: String,
    ) : ClassifiedError

    data class Transient(
        override val code: String,
        override val message: String,
    ) : ClassifiedError
}

class AmbiguousUploadException(message: String, cause: Throwable? = null) : IOException(message, cause)
class PermanentUploadException(val code: String, message: String, cause: Throwable? = null) : IOException(message, cause)

@Singleton
class ErrorClassifier @Inject constructor() {
    fun classifyUploadSendError(throwable: Throwable): ClassifiedError {
        if (throwable is CancellationException) {
            return ClassifiedError.AmbiguousSend(
                code = "CANCELLED_MID_UPLOAD",
                message = "Upload cancelled while sending; message may already exist on Telegram.",
            )
        }
        extractFloodWaitSeconds(throwable)?.let { waitSeconds ->
            return ClassifiedError.FloodWait(
                waitSeconds = waitSeconds,
                message = "Rate limited by Telegram; wait ${waitSeconds}s before retrying.",
            )
        }
        if (isPermanentError(throwable)) {
            val code = (throwable as? PermanentUploadException)?.code ?: "PERMANENT_ERROR"
            return ClassifiedError.Permanent(
                code = code,
                message = throwable.message ?: "Permanent Telegram upload error",
            )
        }
        if (isAmbiguousError(throwable)) {
            return ClassifiedError.AmbiguousSend(
                code = "AMBIGUOUS_SEND",
                message = throwable.message ?: "Upload response interrupted; verify channel before retrying.",
            )
        }
        return ClassifiedError.AmbiguousSend(
            code = "AMBIGUOUS_UNKNOWN",
            message = throwable.message ?: "Uncertain upload failure; channel check required.",
        )
    }

    fun classifyStagingError(throwable: Throwable): ClassifiedError {
        if (throwable is PermanentUploadException) {
            return ClassifiedError.Permanent(throwable.code, throwable.message ?: "Permanent media error")
        }
        val msg = throwable.message.orEmpty()
        if (throwable is SecurityException || msg.contains("Permission Denial", ignoreCase = true)) {
            return ClassifiedError.Permanent(
                code = "SAF_PERMISSION_REVOKED",
                message = "SAF read permission lost or denied: $msg",
            )
        }
        return ClassifiedError.Transient(
            code = "STAGING_IO_ERROR",
            message = msg.ifBlank { throwable.javaClass.simpleName },
        )
    }

    fun extractFloodWaitSeconds(throwable: Throwable): Long? {
        var current: Throwable? = throwable
        while (current != null) {
            val clsName = current.javaClass.simpleName
            if (clsName.contains("FloodWait", ignoreCase = true)) {
                val fieldWait = runCatching {
                    current.javaClass.getMethod("getWaitSeconds").invoke(current) as? Long
                }.getOrNull()
                if (fieldWait != null && fieldWait > 0L) return fieldWait
            }
            val msg = current.message.orEmpty()
            for (pattern in FLOOD_REGEXES) {
                val m = pattern.find(msg)
                if (m != null) {
                    return m.groupValues[1].toLongOrNull()?.coerceAtLeast(1L)
                }
            }
            current = current.cause
        }
        return null
    }

    fun isPermanentError(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            if (current is PermanentUploadException || current is SecurityException || current is IllegalArgumentException) {
                return true
            }
            val upper = current.message.orEmpty().uppercase()
            if (PERMANENT_MARKERS.any { upper.contains(it) }) {
                return true
            }
            current = current.cause
        }
        return false
    }

    fun isAmbiguousError(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            when (current) {
                is AmbiguousUploadException,
                is TimeoutCancellationException,
                is SocketTimeoutException,
                is ConnectException,
                is UnknownHostException,
                is EOFException,
                is CancellationException -> return true
            }
            val cls = current.javaClass.simpleName.lowercase()
            if (cls.contains("stall") || cls.contains("timeout")) return true
            if (current is IOException) {
                val upper = current.message.orEmpty().uppercase()
                if (!PERMANENT_MARKERS.any { upper.contains(it) } && extractFloodWaitSeconds(current) == null) {
                    return true
                }
            }
            current = current.cause
        }
        return false
    }

    companion object {
        private val FLOOD_REGEXES = listOf(
            Regex("""(?i)FLOOD_WAIT_(\d+)"""),
            Regex("""(?i)retry\s+after\s+(\d+)"""),
            Regex("""(?i)wait\s+of\s+(\d+)\s+seconds"""),
        )
        private val PERMANENT_MARKERS = listOf(
            "CHAT_WRITE_FORBIDDEN",
            "CHAT_SEND_VIDEOS_FORBIDDEN",
            "CHAT_SEND_MEDIA_FORBIDDEN",
            "CHANNEL_INVALID",
            "CHANNEL_PRIVATE",
            "PEER_ID_INVALID",
            "USER_BANNED_IN_CHANNEL",
            "FILE_TOO_LARGE",
            "FILE_PARTS_INVALID",
            "AUTH_KEY_UNREGISTERED",
            "UNAUTHORIZED",
            "401",
            "403",
        )
    }
}

class BackoffRetryPolicy(
    val maxRetries: Int = 5,
    val baseDelayMs: Long = 2_000L,
    val maxDelayMs: Long = 120_000L,
    val jitterRatio: Double = 0.20,
    val maxFloodWaits: Int = 8,
    val maxFloodWaitSeconds: Long = 3_600L,
    private val random: Random = Random.Default,
) {
    fun computeDelayMs(attemptZeroIndexed: Int): Long {
        val raw = (baseDelayMs * 2.0.pow(attemptZeroIndexed.coerceAtLeast(0))).toLong()
        val capped = min(maxDelayMs, raw)
        if (jitterRatio <= 0.0 || capped <= 0L) return capped.coerceAtLeast(0L)
        val delta = (capped * jitterRatio).toLong()
        val minVal = (capped - delta).coerceAtLeast(100L)
        val maxVal = (capped + delta).coerceAtLeast(minVal)
        return random.nextLong(minVal, maxVal + 1)
    }

    fun floodWaitSleepMs(waitSeconds: Long): Long = (waitSeconds.coerceAtLeast(1L) + 1L) * 1000L
}
