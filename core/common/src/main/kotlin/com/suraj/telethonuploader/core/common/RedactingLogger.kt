package com.suraj.telethonuploader.core.common

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import javax.inject.Singleton

enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

data class LogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
)

interface LogSink {
    fun write(entry: LogEntry)
}

object NoOpLogSink : LogSink {
    override fun write(entry: LogEntry) = Unit
}

@Singleton
class RedactingLogger(
    private val clock: Clock,
    initialSinks: List<LogSink> = emptyList(),
) {
    @Inject
    constructor(clock: Clock) : this(clock, emptyList())

    private val registeredSecrets = CopyOnWriteArraySet<String>()
    private val sinks = java.util.concurrent.CopyOnWriteArrayList<LogSink>(initialSinks)
    private val _recentLogs = MutableStateFlow<List<LogEntry>>(emptyList())
    val recentLogs: StateFlow<List<LogEntry>> = _recentLogs.asStateFlow()

    private val lock = Any()

    fun registerSink(sink: LogSink) {
        if (sink !in sinks) {
            sinks += sink
        }
    }

    fun registerSecret(secret: String?) {
        val trimmed = secret?.trim().orEmpty()
        if (trimmed.length >= 4) {
            registeredSecrets += trimmed
        }
    }

    fun clearRegisteredSecrets() {
        registeredSecrets.clear()
    }

    fun redact(input: String): String {
        var result = input
        for (secret in registeredSecrets.sortedByDescending { it.length }) {
            if (result.contains(secret)) {
                result = result.replace(secret, REDACTED)
            }
        }
        result = API_HASH_REGEX.replace(result) { match -> "${match.groupValues[1]}$REDACTED" }
        result = CREDENTIAL_KV_REGEX.replace(result) { match -> "${match.groupValues[1]}$REDACTED" }
        result = PHONE_KV_REGEX.replace(result) { match -> "${match.groupValues[1]}$REDACTED" }
        result = CODE_KV_REGEX.replace(result) { match -> "${match.groupValues[1]}$REDACTED" }
        return result
    }

    fun debug(tag: String, message: String) = log(LogLevel.DEBUG, tag, message, null)
    fun info(tag: String, message: String) = log(LogLevel.INFO, tag, message, null)
    fun warn(tag: String, message: String, throwable: Throwable? = null) = log(LogLevel.WARN, tag, message, throwable)
    fun error(tag: String, message: String, throwable: Throwable? = null) = log(LogLevel.ERROR, tag, message, throwable)

    fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null) {
        val redactedMsg = redact(message)
        val combined = if (throwable == null) {
            redactedMsg
        } else {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            "$redactedMsg\n${redact(sw.toString())}"
        }
        val entry = LogEntry(
            timestampMs = clock.nowMs(),
            level = level,
            tag = tag,
            message = combined,
        )
        synchronized(lock) {
            val updated = (_recentLogs.value + entry).takeLast(MAX_RING_BUFFER)
            _recentLogs.value = updated
        }
        sinks.forEach { sink ->
            runCatching { sink.write(entry) }
        }
    }

    companion object {
        const val REDACTED = "[REDACTED]"
        private const val MAX_RING_BUFFER = 300

        private val API_HASH_REGEX = Regex(
            """(?i)((?:api_?hash|hash)\s*[=:]\s*["']?)[0-9a-f]{16,64}["']?"""
        )
        private val CREDENTIAL_KV_REGEX = Regex(
            """(?i)((?:password|2fa|passcode|token|secret|session_?key|bot_?token|api_?id)\s*[=:]\s*["']?)[^\s,"';\])}]+"""
        )
        private val PHONE_KV_REGEX = Regex(
            """(?i)((?:phone|phone_?number)\s*[=:]\s*["']?)\+?[0-9\-\s()]{6,20}"""
        )
        private val CODE_KV_REGEX = Regex(
            """(?i)((?:otp|auth_?code|verification_?code|login_?code)\s*[=:]\s*["']?)[0-9]{4,8}"""
        )
    }
}
