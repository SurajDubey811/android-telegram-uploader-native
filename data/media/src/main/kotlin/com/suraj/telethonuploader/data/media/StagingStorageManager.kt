package com.suraj.telethonuploader.data.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.storage.AppDirectoryProvider
import com.suraj.telethonuploader.domain.model.MediaFilter
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.upload.MediaStageGateway
import com.suraj.telethonuploader.domain.upload.StagedMediaResult
import com.suraj.telethonuploader.domain.upload.VideoDimensions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class StagingStorageManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val directoryProvider: AppDirectoryProvider,
    private val contentHasher: ContentHasher,
    private val videoMetadataReader: VideoMetadataReader,
    private val safTreeReader: SafTreeReader,
    private val sharedMediaImporter: SharedMediaImporter,
    private val dispatchers: AppDispatchers,
    private val logger: RedactingLogger,
) : MediaStageGateway {

    override suspend fun stageVideoCopy(
        item: UploadItem,
        onCopyProgress: (bytesCopied: Long, totalBytes: Long) -> Unit,
    ): StagedMediaResult = withContext(dispatchers.io) {
        val jobDir = directoryProvider.jobStagingDir(item.id)
        val safeName = sanitizeFilename(item.fileName)
        val targetFile = File(jobDir, safeName)
        val existingCandidate = item.stagedFilePath?.let(::File)?.takeIf {
            isInsideStagingRoot(it) && it.exists() && it.isFile && it.length() == item.sizeBytes
        } ?: targetFile.takeIf { it.exists() && it.isFile && it.length() == item.sizeBytes }

        if (existingCandidate != null) {
            onCopyProgress(item.sizeBytes, item.sizeBytes)
            val hash = item.contentHash?.takeIf { it.isNotBlank() }
                ?: contentHasher.computeFastContentHash(existingCandidate)
            val dims = videoMetadataReader.read(
                filePath = existingCandidate.absolutePath,
                thumbnailOutFile = File(jobDir, "thumb.jpg"),
            )
            logger.info(TAG, "Reusing verified staged file for item=${item.id} (${item.sizeBytes} bytes)")
            return@withContext StagedMediaResult(
                stagedFilePath = existingCandidate.absolutePath,
                sizeBytes = existingCandidate.length(),
                contentHash = hash,
                durationSeconds = dims.durationSeconds,
                width = dims.width,
                height = dims.height,
                reusedExisting = true,
                thumbnailPath = dims.thumbnailPath,
                thumbnailWidth = dims.thumbnailWidth,
                thumbnailHeight = dims.thumbnailHeight,
            )
        }

        // Remove stale files in this job's isolated directory before staging fresh
        jobDir.listFiles()?.forEach { old -> old.deleteRecursively() }
        val partFile = File(jobDir, "$safeName.part")
        val uri = Uri.parse(item.documentUri)

        var copiedBytes = 0L
        var promoted = false
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to open read-only SAF stream for ${item.fileName}")
            input.use { stream ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var lastProgressReportAt = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copiedBytes += read
                        val now = System.currentTimeMillis()
                        if (now - lastProgressReportAt >= PROGRESS_THROTTLE_MS || copiedBytes == item.sizeBytes) {
                            lastProgressReportAt = now
                            onCopyProgress(copiedBytes, item.sizeBytes)
                        }
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }

            if (item.sizeBytes > 0L && copiedBytes != item.sizeBytes) {
                throw IOException(
                    "Staged size mismatch for ${item.fileName}: expected ${item.sizeBytes} bytes, copied $copiedBytes bytes"
                )
            }
            if (partFile.length() != copiedBytes) {
                throw IOException("Staged file size verification failed on disk for ${item.fileName}")
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!partFile.renameTo(targetFile)) {
                throw IOException("Failed promoting partial staged file to ${targetFile.name}")
            }
            promoted = true
            onCopyProgress(copiedBytes, copiedBytes)
        } finally {
            if (!promoted) {
                runCatching { partFile.delete() }
            }
        }

        val hash = contentHasher.computeFastContentHash(targetFile)
        val dims = videoMetadataReader.read(
            filePath = targetFile.absolutePath,
            thumbnailOutFile = File(jobDir, "thumb.jpg"),
        )
        StagedMediaResult(
            stagedFilePath = targetFile.absolutePath,
            sizeBytes = targetFile.length(),
            contentHash = hash,
            durationSeconds = dims.durationSeconds,
            width = dims.width,
            height = dims.height,
            reusedExisting = false,
            thumbnailPath = dims.thumbnailPath,
            thumbnailWidth = dims.thumbnailWidth,
            thumbnailHeight = dims.thumbnailHeight,
        )
    }

    override suspend fun isStagedCopyIntact(stagedFilePath: String?, expectedSizeBytes: Long): Boolean =
        withContext(dispatchers.io) {
            if (stagedFilePath.isNullOrBlank()) return@withContext false
            val file = File(stagedFilePath)
            isInsideStagingRoot(file) && file.exists() && file.isFile && file.length() == expectedSizeBytes
        }

    override suspend fun computeContentHash(stagedFilePath: String): String =
        withContext(dispatchers.io) {
            contentHasher.computeFastContentHash(File(stagedFilePath))
        }

    override suspend fun readVideoMetadata(stagedFilePath: String): VideoDimensions =
        withContext(dispatchers.io) {
            videoMetadataReader.read(stagedFilePath)
        }

    override suspend fun deleteStagedFileAndJobDir(stagedFilePath: String?, jobId: Long): Boolean =
        withContext(dispatchers.io) {
            var allClean = true
            if (!stagedFilePath.isNullOrBlank()) {
                val target = File(stagedFilePath)
                if (target.exists()) {
                    if (!isInsideStagingRoot(target)) {
                        logger.warn(TAG, "Refused deletion outside staging root: $stagedFilePath")
                        return@withContext false
                    }
                    if (!target.delete() || target.exists()) {
                        allClean = false
                    }
                }
            }
            val jobDir = File(directoryProvider.stagingRootDir(), "job_$jobId")
            if (jobDir.exists()) {
                if (!jobDir.deleteRecursively() || jobDir.exists()) {
                    allClean = false
                }
            }
            allClean
        }

    override suspend fun deleteOrphanPath(path: String): Boolean = withContext(dispatchers.io) {
        val file = File(path)
        if (!file.exists()) return@withContext true
        if (!isInsideStagingRoot(file)) return@withContext false
        file.deleteRecursively() && !file.exists()
    }

    override suspend fun deleteSourceDocument(documentUri: String): Boolean = withContext(dispatchers.io) {
        if (sharedMediaImporter.isManagedImport(documentUri)) {
            return@withContext sharedMediaImporter.deleteManagedImport(documentUri)
        }
        when (safTreeReader.deleteDocument(Uri.parse(documentUri))) {
            SafDeleteOutcome.DELETED,
            SafDeleteOutcome.ALREADY_MISSING -> true
            SafDeleteOutcome.PERMISSION_DENIED,
            SafDeleteOutcome.FAILED -> false
        }
    }

    override suspend fun cleanupImportedSourceCopy(documentUri: String): Boolean = withContext(dispatchers.io) {
        sharedMediaImporter.deleteManagedImport(documentUri)
    }

    override fun isImportedSourceCopy(documentUri: String): Boolean =
        sharedMediaImporter.isManagedImport(documentUri)

    override suspend fun enforceStagingCapAndSweepOrphans(
        protectedJobIds: Set<Long>,
        maxStagingCapBytes: Long,
    ): Unit = withContext(dispatchers.io) {
        val root = directoryProvider.stagingRootDir()
        val jobDirs = root.listFiles()?.filter { it.isDirectory && it.name.startsWith("job_") }.orEmpty()

        // 1. Delete unprotected directories completely
        for (dir in jobDirs) {
            val jobId = dir.name.removePrefix("job_").toLongOrNull()
            if (jobId == null || jobId !in protectedJobIds) {
                dir.deleteRecursively()
            } else {
                // Clean lingering .part files inside inactive protected dirs unless needed
                dir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { part ->
                    part.delete()
                }
            }
        }

        // 2. Check cap only across unprotected left-over files
        val remaining = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        var totalSize = remaining.sumOf { directorySize(it) }
        if (totalSize > maxStagingCapBytes) {
            val evictable = remaining
                .filter { dir ->
                    val id = dir.name.removePrefix("job_").toLongOrNull()
                    id == null || id !in protectedJobIds
                }
                .sortedBy { it.lastModified() }
            for (dir in evictable) {
                if (totalSize <= maxStagingCapBytes) break
                val size = directorySize(dir)
                if (dir.deleteRecursively()) {
                    totalSize -= size
                }
            }
        }
    }

    private fun directorySize(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun isInsideStagingRoot(file: File): Boolean {
        val rootCanonical = directoryProvider.stagingRootDir().canonicalPath
        val fileCanonical = file.canonicalPath
        return fileCanonical == rootCanonical || fileCanonical.startsWith("$rootCanonical${File.separator}")
    }

    companion object {
        private const val TAG = "StagingStorage"
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_THROTTLE_MS = 120L

        fun sanitizeFilename(rawName: String): String {
            val cleaned = rawName
                .replace('/', '_')
                .replace('\\', '_')
                .replace("\u0000", "")
                .replace(Regex("[\\r\\n\\t:*?\"<>|]"), "_")
                .trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
                return "video.mp4"
            }
            if (cleaned.length <= 120) return cleaned
            val ext = MediaFilter.extractExtension(cleaned)
            val stemMax = (120 - ext.length).coerceAtLeast(16)
            val stem = cleaned.dropLast(ext.length).take(stemMax)
            return "$stem$ext"
        }
    }
}

@Singleton
class VideoMetadataReader @Inject constructor(
    private val logger: RedactingLogger,
) {
    fun read(filePath: String, thumbnailOutFile: File? = null): VideoDimensions {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(filePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val (effectiveWidth, effectiveHeight) = if (rotation == 90 || rotation == 270) {
                height to width
            } else {
                width to height
            }

            var thumbPath: String? = null
            var thumbW = 0
            var thumbH = 0
            if (thumbnailOutFile != null) {
                val frameResult = extractScaledThumbnail(retriever, durationMs, thumbnailOutFile)
                if (frameResult != null) {
                    thumbPath = frameResult.first
                    thumbW = frameResult.second
                    thumbH = frameResult.third
                }
            }

            VideoDimensions(
                durationSeconds = (durationMs / 1000L).toInt().coerceAtLeast(0),
                width = effectiveWidth.coerceAtLeast(0),
                height = effectiveHeight.coerceAtLeast(0),
                thumbnailPath = thumbPath,
                thumbnailWidth = thumbW,
                thumbnailHeight = thumbH,
            )
        } catch (t: Throwable) {
            logger.warn("VideoMetadataReader", "Could not extract video dimensions; defaulting to 0", t)
            VideoDimensions()
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractScaledThumbnail(
        retriever: MediaMetadataRetriever,
        durationMs: Long,
        outFile: File,
    ): Triple<String, Int, Int>? = runCatching {
        val sampleTimeUs = if (durationMs > 2_000L) 1_000_000L else 0L
        val bitmap: Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                sampleTimeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                MAX_THUMBNAIL_DIM_PX,
                MAX_THUMBNAIL_DIM_PX,
            )
        } else {
            retriever.getFrameAtTime(sampleTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } ?: return null

        try {
            val scaled = scaleDownIfNeeded(bitmap, MAX_THUMBNAIL_DIM_PX)
            try {
                outFile.parentFile?.mkdirs()
                FileOutputStream(outFile).use { fos ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                }
                if (outFile.exists() && outFile.length() > 0L) {
                    Triple(outFile.absolutePath, scaled.width, scaled.height)
                } else {
                    null
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()

    private fun scaleDownIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = if (w >= h) maxDim.toFloat() / w else maxDim.toFloat() / h
        val targetW = (w * ratio).toInt().coerceAtLeast(1)
        val targetH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, targetW, targetH, true)
    }

    companion object {
        private const val MAX_THUMBNAIL_DIM_PX = 320
    }
}
