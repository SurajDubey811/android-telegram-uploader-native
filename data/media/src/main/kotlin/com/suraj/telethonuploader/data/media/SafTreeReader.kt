package com.suraj.telethonuploader.data.media

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.domain.model.MediaFilter
import com.suraj.telethonuploader.domain.upload.DiscoveredSafVideo
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.ArrayDeque
import javax.inject.Inject
import javax.inject.Singleton

enum class SafDeleteOutcome {
    DELETED,
    ALREADY_MISSING,
    PERMISSION_DENIED,
    FAILED,
}

interface SafTreeReader {
    fun takeReadPermission(treeUri: Uri)
    fun hasPersistedReadPermission(treeUri: Uri): Boolean
    fun getTreeDisplayName(treeUri: Uri): String
    fun scanVideosRecursively(
        treeUri: Uri,
        supportedExtensions: Set<String> = MediaFilter.DEFAULT_SUPPORTED_EXTENSIONS,
    ): List<DiscoveredSafVideo>
    fun deleteDocument(documentUri: Uri): SafDeleteOutcome = SafDeleteOutcome.FAILED
}

@Singleton
class AndroidSafTreeReader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: RedactingLogger,
) : SafTreeReader {
    override fun takeReadPermission(treeUri: Uri) {
        val readWriteFlags =
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val persistedBoth = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, readWriteFlags)
        }.isSuccess
        if (!persistedBoth) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.onFailure { err ->
                logger.warn(TAG, "Unable to persist SAF permission for ${treeUri.authority}", err)
            }
        }
    }

    override fun deleteDocument(documentUri: Uri): SafDeleteOutcome {
        return try {
            val deleted = DocumentsContract.deleteDocument(context.contentResolver, documentUri)
            if (deleted) {
                SafDeleteOutcome.DELETED
            } else {
                val doc = runCatching { DocumentFile.fromSingleUri(context, documentUri) }.getOrNull()
                if (doc != null && !doc.exists()) {
                    SafDeleteOutcome.ALREADY_MISSING
                } else {
                    SafDeleteOutcome.FAILED
                }
            }
        } catch (_: SecurityException) {
            SafDeleteOutcome.PERMISSION_DENIED
        } catch (_: java.io.FileNotFoundException) {
            SafDeleteOutcome.ALREADY_MISSING
        } catch (_: IllegalArgumentException) {
            val doc = runCatching { DocumentFile.fromSingleUri(context, documentUri) }.getOrNull()
            if (doc != null && !doc.exists()) SafDeleteOutcome.ALREADY_MISSING else SafDeleteOutcome.FAILED
        } catch (t: Throwable) {
            logger.warn(TAG, "Failed deleting SAF document", t)
            SafDeleteOutcome.FAILED
        }
    }

    override fun hasPersistedReadPermission(treeUri: Uri): Boolean {
        val permissions = context.contentResolver.persistedUriPermissions
        return permissions.any { it.uri == treeUri && it.isReadPermission }
    }

    override fun getTreeDisplayName(treeUri: Uri): String {
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        return doc?.name?.takeIf { it.isNotBlank() }
            ?: treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
            ?: "Selected Folder"
    }

    override fun scanVideosRecursively(
        treeUri: Uri,
        supportedExtensions: Set<String>,
    ): List<DiscoveredSafVideo> {
        val discovered = mutableListOf<DiscoveredSafVideo>()
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!rootDocId.isNullOrBlank()) {
            val fastScanned = runCatching {
                scanViaDocumentsContract(treeUri, rootDocId, supportedExtensions)
            }.getOrNull()
            if (fastScanned != null) {
                return fastScanned.sortedBy { it.relativePath.lowercase() }
            }
        }

        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: return emptyList()
        scanViaDocumentFile(
            treeUriString = treeUri.toString(),
            root = rootDoc,
            supportedExtensions = supportedExtensions,
            output = discovered,
        )
        return discovered.sortedBy { it.relativePath.lowercase() }
    }

    private fun scanViaDocumentsContract(
        treeUri: Uri,
        rootDocumentId: String,
        supportedExtensions: Set<String>,
    ): List<DiscoveredSafVideo> {
        val resolver = context.contentResolver
        val treeString = treeUri.toString()
        val stack = ArrayDeque<Pair<String, String>>() // (documentId, prefixRelativePath)
        val visitedDirs = HashSet<String>()
        val results = mutableListOf<DiscoveredSafVideo>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        stack.addLast(rootDocumentId to "")
        visitedDirs += rootDocumentId

        while (stack.isNotEmpty()) {
            val (parentDocId, prefix) = stack.removeLast()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modifiedIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    if (name.isBlank() || name.startsWith(".")) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                    val relPath = if (prefix.isEmpty()) name else "$prefix/$name"

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (visitedDirs.add(childId)) {
                            stack.addLast(childId to relPath)
                        }
                        continue
                    }

                    if (!MediaFilter.isSupportedVideo(name, supportedExtensions)) continue
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val modified = if (modifiedIdx >= 0 && !cursor.isNull(modifiedIdx)) cursor.getLong(modifiedIdx) else 0L
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId).toString()

                    results += DiscoveredSafVideo(
                        treeUri = treeString,
                        documentUri = docUri,
                        relativePath = relPath,
                        fileName = name,
                        mimeType = mime.ifBlank { inferVideoMimeType(name) },
                        sizeBytes = size.coerceAtLeast(0L),
                        lastModifiedMs = modified.coerceAtLeast(0L),
                    )
                }
            } ?: return emptyList()
        }
        return results
    }

    private fun scanViaDocumentFile(
        treeUriString: String,
        root: DocumentFile,
        supportedExtensions: Set<String>,
        output: MutableList<DiscoveredSafVideo>,
    ) {
        val stack = ArrayDeque<Pair<DocumentFile, String>>()
        val visitedUris = HashSet<String>()
        stack.addLast(root to "")
        visitedUris += root.uri.toString()

        while (stack.isNotEmpty()) {
            val (dir, prefix) = stack.removeLast()
            val children = dir.listFiles()
            for (child in children) {
                val name = child.name.orEmpty()
                if (name.isBlank() || name.startsWith(".")) continue
                val relPath = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    val key = child.uri.toString()
                    if (visitedUris.add(key)) {
                        stack.addLast(child to relPath)
                    }
                } else if (child.isFile && MediaFilter.isSupportedVideo(name, supportedExtensions)) {
                    output += DiscoveredSafVideo(
                        treeUri = treeUriString,
                        documentUri = child.uri.toString(),
                        relativePath = relPath,
                        fileName = name,
                        mimeType = child.type.orEmpty().ifBlank { inferVideoMimeType(name) },
                        sizeBytes = child.length().coerceAtLeast(0L),
                        lastModifiedMs = child.lastModified().coerceAtLeast(0L),
                    )
                }
            }
        }
    }

    private fun inferVideoMimeType(fileName: String): String = when (MediaFilter.extractExtension(fileName)) {
        ".mp4", ".m4v" -> "video/mp4"
        ".mkv" -> "video/x-matroska"
        ".mov" -> "video/quicktime"
        ".webm" -> "video/webm"
        ".avi" -> "video/x-msvideo"
        ".3gp" -> "video/3gpp"
        ".ts", ".mts", ".m2ts" -> "video/mp2t"
        else -> "video/*"
    }

    companion object {
        private const val TAG = "SafTreeReader"
    }
}
