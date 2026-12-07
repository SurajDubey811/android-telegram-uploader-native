package com.suraj.telethonuploader.data.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.suraj.telethonuploader.domain.model.MediaFilter
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class ImportedSharedVideo(
    val importId: String,
    val fileUri: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

data class SharedMediaImportResult(
    val imported: List<ImportedSharedVideo>,
    val rejectedCount: Int,
    val errors: List<String>,
)

@Singleton
class SharedMediaImporter @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    suspend fun import(uriStrings: List<String>): SharedMediaImportResult = withContext(Dispatchers.IO) {
        val imported = mutableListOf<ImportedSharedVideo>()
        val errors = mutableListOf<String>()
        var rejectedCount = 0
        for (uriString in uriStrings.distinct()) {
            val uri = runCatching { Uri.parse(uriString) }.getOrNull()
            if (uri == null) {
                rejectedCount++
                errors += "A shared item had an invalid file reference."
                continue
            }
            val sourceName = queryDisplayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/')
            val fileName = sanitizeFileName(sourceName.orEmpty())
            if (!MediaFilter.isSupportedVideo(fileName)) {
                rejectedCount++
                errors += "${fileName.ifBlank { "An item" }} was skipped because it is not a supported video."
                continue
            }

            val importId = UUID.randomUUID().toString()
            val importDir = File(importsDirectory(), importId)
            val finalFile = File(importDir, fileName)
            val partFile = File(importDir, "$fileName.part")
            try {
                if (!importDir.mkdirs() && !importDir.isDirectory) {
                    throw IOException("Unable to create private import storage")
                }
                val reportedSize = querySize(uri)
                if (reportedSize > 0L && reportedSize > availableBytes()) {
                    throw IOException("Not enough phone storage to import $fileName")
                }
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("The shared video is no longer available")
                var copied = 0L
                input.use { source ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = source.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            output.write(buffer, 0, count)
                            copied += count
                        }
                        output.flush()
                        runCatching { output.fd.sync() }
                    }
                }
                if (copied == 0L) throw IOException("The shared video was empty")
                if (reportedSize > 0L && copied != reportedSize) {
                    throw IOException("The shared video changed while it was being imported")
                }
                if (!partFile.renameTo(finalFile)) throw IOException("Could not finish importing $fileName")
                imported += ImportedSharedVideo(
                    importId = importId,
                    fileUri = Uri.fromFile(finalFile).toString(),
                    fileName = fileName,
                    mimeType = context.contentResolver.getType(uri)
                        ?.takeIf { it.startsWith("video/") }
                        ?: inferMimeType(fileName),
                    sizeBytes = copied,
                    lastModifiedMs = System.currentTimeMillis(),
                )
            } catch (cancel: CancellationException) {
                importDir.deleteRecursively()
                throw cancel
            } catch (t: Exception) {
                importDir.deleteRecursively()
                errors += "${fileName}: ${t.message ?: "could not be imported"}"
                rejectedCount++
            }
        }
        SharedMediaImportResult(imported, rejectedCount, errors)
    }

    fun deleteManagedImport(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        if (uri.scheme != "file") return true
        val file = runCatching { File(uri.path.orEmpty()).canonicalFile }.getOrNull() ?: return false
        val root = runCatching { importsDirectory().canonicalFile }.getOrNull() ?: return false
        val parent = file.parentFile ?: return false
        if (!parent.toPath().startsWith(root.toPath()) || parent.parentFile != root) return false
        return parent.deleteRecursively() && !parent.exists()
    }

    fun isManagedImport(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        if (uri.scheme != "file") return false
        val file = runCatching { File(uri.path.orEmpty()).canonicalFile }.getOrNull() ?: return false
        val root = runCatching { importsDirectory().canonicalFile }.getOrNull() ?: return false
        return file.parentFile?.toPath()?.startsWith(root.toPath()) == true && file.parentFile?.parentFile == root
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun querySize(uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).coerceAtLeast(0L) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    private fun availableBytes(): Long = android.os.StatFs(context.filesDir.absolutePath).availableBytes

    private fun importsDirectory(): File = File(context.filesDir, IMPORT_DIRECTORY)

    private fun sanitizeFileName(value: String): String {
        val safe = value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "_")
            .trim()
            .trim('.')
        return safe.takeIf { it.isNotBlank() } ?: "Shared Video.mp4"
    }

    private fun inferMimeType(fileName: String): String = when (MediaFilter.extractExtension(fileName)) {
        ".mp4", ".m4v" -> "video/mp4"
        ".mkv" -> "video/x-matroska"
        ".mov" -> "video/quicktime"
        ".webm" -> "video/webm"
        ".avi" -> "video/x-msvideo"
        ".3gp" -> "video/3gpp"
        else -> "video/*"
    }

    companion object {
        const val SHARED_INBOX_TREE_URI = "shared://inbox"
        const val SHARED_INBOX_NAME = "Shared videos"
        private const val IMPORT_DIRECTORY = "shared-imports"
        private const val COPY_BUFFER_BYTES = 1024 * 1024
    }
}
