package com.suraj.telethonuploader.data.media

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FingerprintGenerator @Inject constructor() {
    fun normalizeRelativePath(relativePath: String): String {
        val segments = relativePath
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." }
        return segments.joinToString("/")
    }

    fun computeMetadataFingerprint(
        treeAuthorityKey: String,
        relativePath: String,
        sizeBytes: Long,
        lastModifiedMs: Long,
    ): String {
        val normalizedPath = normalizeRelativePath(relativePath)
        val payload = "${treeAuthorityKey.trim()}|$normalizedPath|$sizeBytes|$lastModifiedMs"
        return sha256Hex(payload.toByteArray(StandardCharsets.UTF_8))
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.toHexStringLower()
    }
}

@Singleton
class ContentHasher @Inject constructor() {
    /**
     * Exact parity with Python `compute_fast_content_hash`:
     * - Files <= 1 MiB: full SHA-256 (`sha256:<hex>`)
     * - Files > 1 MiB: `fast:<hex>` combining file size + first/middle/last 256 KiB windows.
     */
    fun computeFastContentHash(file: File): String {
        require(file.exists() && file.isFile) { "Cannot hash missing file: ${file.absolutePath}" }
        val fileSize = file.length()
        val digest = MessageDigest.getInstance("SHA-256")
        if (fileSize <= FULL_HASH_THRESHOLD_BYTES) {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return "sha256:${digest.digest().toHexStringLower()}"
        }

        digest.update("$fileSize|".toByteArray(StandardCharsets.UTF_8))
        val chunkSize = SAMPLE_CHUNK_BYTES.toInt()
        val buffer = ByteArray(chunkSize)
        val offsets = listOf(
            0L,
            ((fileSize / 2L) - (SAMPLE_CHUNK_BYTES / 2L)).coerceAtLeast(0L),
            (fileSize - SAMPLE_CHUNK_BYTES).coerceAtLeast(0L),
        )
        RandomAccessFile(file, "r").use { raf ->
            for (offset in offsets) {
                raf.seek(offset)
                val read = readUpTo(raf, buffer, chunkSize)
                if (read > 0) {
                    digest.update(buffer, 0, read)
                }
            }
        }
        return "fast:${digest.digest().toHexStringLower()}"
    }

    private fun readUpTo(raf: RandomAccessFile, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = raf.read(buffer, total, length - total)
            if (read <= 0) break
            total += read
        }
        return total
    }

    companion object {
        const val FULL_HASH_THRESHOLD_BYTES: Long = 1024L * 1024L // 1 MiB
        const val SAMPLE_CHUNK_BYTES: Long = 256L * 1024L // 256 KiB
    }
}

private fun ByteArray.toHexStringLower(): String {
    val hexChars = CharArray(size * 2)
    val digits = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        hexChars[i * 2] = digits[v ushr 4]
        hexChars[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(hexChars)
}
