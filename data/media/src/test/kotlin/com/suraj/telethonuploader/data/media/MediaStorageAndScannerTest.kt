package com.suraj.telethonuploader.data.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.storage.AppDirectoryProvider
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStorageAndScannerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var logger: RedactingLogger
    private lateinit var fingerprintGenerator: FingerprintGenerator
    private lateinit var contentHasher: ContentHasher
    private lateinit var stagingManager: StagingStorageManager

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        logger = RedactingLogger(object : Clock {
            override fun nowMs(): Long = 10_000L
        })
        fingerprintGenerator = FingerprintGenerator()
        contentHasher = ContentHasher()
        stagingManager = StagingStorageManager(
            context = context,
            directoryProvider = AppDirectoryProvider(context),
            contentHasher = contentHasher,
            videoMetadataReader = VideoMetadataReader(logger),
            safTreeReader = AndroidSafTreeReader(context, logger),
            sharedMediaImporter = SharedMediaImporter(context),
            dispatchers = AppDispatchers(io = Dispatchers.IO, default = Dispatchers.Default, main = Dispatchers.Main),
            logger = logger,
        )
    }

    @Test
    fun fingerprintNormalizesPathsAndDetectsChanges() {
        val fp1 = fingerprintGenerator.computeMetadataFingerprint("primary", "/Movies//Clip 1.mp4", 1024L, 5000L)
        val fp2 = fingerprintGenerator.computeMetadataFingerprint("primary", "Movies/Clip 1.mp4", 1024L, 5000L)
        val fpChangedSize = fingerprintGenerator.computeMetadataFingerprint("primary", "Movies/Clip 1.mp4", 1025L, 5000L)
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, fpChangedSize)
    }

    @Test
    fun contentHasherComputesFullAndSampledHashes() {
        val small = tempFolder.newFile("small.mp4").apply {
            writeBytes(ByteArray(2048) { (it % 251).toByte() })
        }
        val smallHash1 = contentHasher.computeFastContentHash(small)
        assertTrue(smallHash1.startsWith("sha256:"))

        // Large file > 1 MiB
        val bigBytes = ByteArray(1_500_000) { 0x11 }
        val bigFile = tempFolder.newFile("large.mp4").apply { writeBytes(bigBytes) }
        val bigHash1 = contentHasher.computeFastContentHash(bigFile)
        assertTrue(bigHash1.startsWith("fast:"))

        // Changing middle byte alters sampled hash
        bigBytes[750_000] = 0x7E
        bigFile.writeBytes(bigBytes)
        val bigHashModified = contentHasher.computeFastContentHash(bigFile)
        assertNotEquals(bigHash1, bigHashModified)
    }

    private fun installProvider(authority: String) {
        val info = ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
        }
        Robolectric.buildContentProvider(FakeDocumentsProvider::class.java).create(info)
    }

    @Test
    fun scansNestedDocumentsProviderRecursivelyWithSpacesAndIgnoresHiddenFiles() {
        val authority = "com.example.fake.docs"
        installProvider(authority)

        val srcDir = tempFolder.newFolder("source_videos")
        val nestedDir = File(srcDir, "Season 01").apply { mkdirs() }
        val video1 = File(srcDir, "Intro [1080p].mp4").apply { writeBytes(ByteArray(32) { 1 }) }
        val video2 = File(nestedDir, "Ep 01 & Special!.mkv").apply { writeBytes(ByteArray(64) { 2 }) }
        File(nestedDir, ".hidden_clip.mp4").writeBytes(ByteArray(16) { 3 })
        File(nestedDir, "cover.jpg").writeBytes(ByteArray(16) { 4 })

        FakeDocumentsProvider.configureRoot(
            rootId = "root_videos",
            entriesByParent = mapOf(
                "root_videos" to listOf(
                    FakeDocEntry("doc_dir_1", "Season 01", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 100L, null),
                    FakeDocEntry("doc_v1", video1.name, "video/mp4", video1.length(), 200L, video1),
                ),
                "doc_dir_1" to listOf(
                    FakeDocEntry("doc_v2", video2.name, "video/x-matroska", video2.length(), 300L, video2),
                    FakeDocEntry("doc_hidden", ".hidden_clip.mp4", "video/mp4", 16L, 300L, null),
                    FakeDocEntry("doc_img", "cover.jpg", "image/jpeg", 16L, 300L, null),
                ),
            ),
        )

        val reader = AndroidSafTreeReader(context, logger)
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root_videos")
        val results = reader.scanVideosRecursively(treeUri)

        assertEquals(2, results.size)
        assertEquals("Intro [1080p].mp4", results[0].relativePath)
        assertEquals("Season 01/Ep 01 & Special!.mkv", results[1].relativePath)
        assertEquals(64L, results[1].sizeBytes)
    }

    @Test
    fun stagesCopiesSafelyVerifiesSizeReusesIntactAndCleansProtectedOnlyCorrectly() = runTest {
        val authority = "com.example.fake.stage"
        installProvider(authority)

        val payload = ByteArray(4096) { (it % 199).toByte() }
        val sourceFile = tempFolder.newFile("Stage Clip [Test].mp4").apply { writeBytes(payload) }
        FakeDocumentsProvider.configureRoot(
            rootId = "root_stage",
            entriesByParent = mapOf(
                "root_stage" to listOf(
                    FakeDocEntry("doc_stage_1", sourceFile.name, "video/mp4", sourceFile.length(), 500L, sourceFile)
                )
            ),
        )

        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root_stage")
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "doc_stage_1")
        val item = UploadItem(
            id = 42L,
            treeUri = treeUri.toString(),
            documentUri = docUri.toString(),
            relativePath = "Nested/Stage Clip [Test].mp4",
            fileName = "Stage Clip [Test].mp4",
            mimeType = "video/mp4",
            sizeBytes = payload.size.toLong(),
            lastModifiedMs = 500L,
            metadataFingerprint = "fp42",
            uploadMarker = "[vid:fp42]",
            status = UploadStatus.DOWNLOADING,
        )

        val staged = stagingManager.stageVideoCopy(item)
        assertFalse(staged.reusedExisting)
        assertEquals(payload.size.toLong(), staged.sizeBytes)
        val stagedFile = File(staged.stagedFilePath)
        assertTrue(stagedFile.exists())
        assertTrue(staged.stagedFilePath.contains("job_42"))
        // Source untouched
        assertTrue(sourceFile.exists())
        assertEquals(payload.size.toLong(), sourceFile.length())

        // Reuse existing intact staged file without recopy
        val reused = stagingManager.stageVideoCopy(item.copy(stagedFilePath = staged.stagedFilePath, contentHash = staged.contentHash))
        assertTrue(reused.reusedExisting)
        assertEquals(staged.stagedFilePath, reused.stagedFilePath)

        // Sweep protects job_42 while deleting unprotected orphan dir job_99
        val orphanDir = AppDirectoryProvider(context).jobStagingDir(99L)
        val orphanFile = File(orphanDir, "orphan.mp4").apply { writeBytes(ByteArray(128)) }
        stagingManager.enforceStagingCapAndSweepOrphans(protectedJobIds = setOf(42L), maxStagingCapBytes = 10_000L)
        assertTrue(stagedFile.exists())
        assertFalse(orphanFile.exists())

        // Cleanup after commit deletes staged file and job directory
        assertTrue(stagingManager.deleteStagedFileAndJobDir(staged.stagedFilePath, 42L))
        assertFalse(stagedFile.exists())
        // Source file remains intact forever
        assertTrue(sourceFile.exists())
    }

    @Test
    fun throwsAndCleansPartFileOnSizeMismatch() = runTest {
        val authority = "com.example.fake.mismatch"
        installProvider(authority)

        val shortFile = tempFolder.newFile("short.mp4").apply { writeBytes(ByteArray(100)) }
        FakeDocumentsProvider.configureRoot(
            rootId = "root_m",
            entriesByParent = mapOf(
                "root_m" to listOf(
                    FakeDocEntry("doc_short", "short.mp4", "video/mp4", 100L, 10L, shortFile)
                )
            ),
        )
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root_m")
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "doc_short")

        val badItem = UploadItem(
            id = 77L,
            treeUri = treeUri.toString(),
            documentUri = docUri.toString(),
            relativePath = "short.mp4",
            fileName = "short.mp4",
            mimeType = "video/mp4",
            sizeBytes = 500L, // Deliberate mismatch!
            lastModifiedMs = 10L,
            metadataFingerprint = "fp77",
            uploadMarker = "[vid:fp77]",
            status = UploadStatus.DOWNLOADING,
        )

        var threw = false
        try {
            stagingManager.stageVideoCopy(badItem)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue(threw)
        val jobDir = AppDirectoryProvider(context).jobStagingDir(77L)
        assertFalse(File(jobDir, "short.mp4").exists())
        assertFalse(File(jobDir, "short.mp4.part").exists())
    }
}

data class FakeDocEntry(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val lastModified: Long,
    val backingFile: File?,
)

class FakeDocumentsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cols = projection ?: DEFAULT_DOC_PROJECTION
        val cursor = MatrixCursor(cols)
        val segments = uri.pathSegments
        val docIdx = segments.indexOf("document")
        val targetDocId = if (docIdx >= 0 && docIdx + 1 < segments.size) segments[docIdx + 1] else "root"
        if (segments.lastOrNull() == "children") {
            val children = entriesByParent[targetDocId].orEmpty()
            for (entry in children) {
                cursor.addRow(rowFor(cols, entry.id, entry.name, entry.mimeType, entry.size, entry.lastModified))
            }
        } else {
            val match = findEntry(targetDocId)
            cursor.addRow(
                rowFor(
                    cols,
                    targetDocId,
                    match?.name ?: targetDocId,
                    match?.mimeType ?: DocumentsContract.Document.MIME_TYPE_DIR,
                    match?.size ?: 0L,
                    match?.lastModified ?: 0L,
                )
            )
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(!mode.contains("w")) { "Read-only provider!" }
        val segments = uri.pathSegments
        val docIdx = segments.indexOf("document")
        val targetDocId = if (docIdx >= 0 && docIdx + 1 < segments.size) segments[docIdx + 1] else ""
        val file = findEntry(targetDocId)?.backingFile ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun findEntry(id: String): FakeDocEntry? =
        entriesByParent.values.flatten().firstOrNull { it.id == id }

    private fun rowFor(
        cols: Array<out String>,
        id: String,
        name: String,
        mime: String,
        size: Long,
        modified: Long,
    ): Array<Any?> = cols.map { col ->
        when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
            DocumentsContract.Document.COLUMN_MIME_TYPE -> mime
            DocumentsContract.Document.COLUMN_SIZE -> size
            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> modified
            else -> null
        }
    }.toTypedArray()

    companion object {
        private val DEFAULT_DOC_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        @Volatile
        private var entriesByParent: Map<String, List<FakeDocEntry>> = emptyMap()

        fun configureRoot(rootId: String, entriesByParent: Map<String, List<FakeDocEntry>>) {
            this.entriesByParent = entriesByParent + ("__root__" to listOf(
                FakeDocEntry(rootId, rootId, DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L, null)
            ))
        }
    }
}
