package com.suraj.telethonuploader.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactingLoggerTest {
    private var now = 1_000L
    private val fakeClock = object : Clock {
        override fun nowMs(): Long = now
    }

    @Test
    fun redactsRegisteredSecretsAndExceptionTraces() {
        val captured = mutableListOf<LogEntry>()
        val logger = RedactingLogger(
            clock = fakeClock,
            initialSinks = listOf(object : LogSink {
                override fun write(entry: LogEntry) {
                    captured += entry
                }
            }),
        )
        logger.registerSecret("0123456789abcdef0123456789abcdef")
        logger.registerSecret("+15551234567")
        logger.registerSecret("MySecret2FA!")

        val err = IllegalStateException(
            "Auth failed for phone=+15551234567 api_hash=0123456789abcdef0123456789abcdef password=MySecret2FA!"
        )
        logger.error("Auth", "otp=54321 failed with api_hash=abcd1234ef567890abcd1234ef567890", err)

        assertEquals(1, captured.size)
        val msg = captured.single().message
        assertFalse(msg.contains("0123456789abcdef"))
        assertFalse(msg.contains("5551234567"))
        assertFalse(msg.contains("MySecret2FA!"))
        assertFalse(msg.contains("54321"))
        assertTrue(msg.contains(RedactingLogger.REDACTED))
    }

    @Test
    fun formattingHelpersProduceCleanReadableStrings() {
        assertEquals("0 B", Formatting.formatBytes(0))
        assertEquals("1.50 MB", Formatting.formatBytes(1_572_864))
        assertEquals("2.00 MB/s", Formatting.formatSpeed(2_097_152.0))
        assertEquals("1h 01m 05s", Formatting.formatDurationSeconds(3665))
        assertEquals("********4567", Formatting.maskPhone("+15551234567"))
    }
}
