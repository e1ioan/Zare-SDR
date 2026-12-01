package dev.carpathian.sdr.library

import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RecordingFolderTest {
    class Provider : DocumentsProvider() {
        override fun onCreate() = true

        private val base
            get() = File(context!!.filesDir, "picker-test").also { it.mkdirs() }

        private fun file(id: String) = if (id == ".") base else File(base, id)

        private fun rows(p: Array<out String>?, files: List<File>): Cursor {
            val keys =
                p
                    ?: arrayOf(
                        Document.COLUMN_DOCUMENT_ID,
                        Document.COLUMN_DISPLAY_NAME,
                        Document.COLUMN_MIME_TYPE,
                    )
            return MatrixCursor(keys).apply {
                for (f in files) addRow(
                    keys.map {
                        when (it) {
                            Document.COLUMN_DOCUMENT_ID -> f.relativeTo(base).path.ifEmpty { "." }
                            Document.COLUMN_DISPLAY_NAME -> f.name
                            Document.COLUMN_MIME_TYPE ->
                                if (f.isDirectory) Document.MIME_TYPE_DIR
                                else "application/octet-stream"
                            else -> null
                        }
                    }
                )
            }
        }

        override fun queryRoots(projection: Array<out String>?) =
            MatrixCursor(projection ?: emptyArray())

        override fun queryDocument(documentId: String, projection: Array<out String>?) =
            rows(projection, listOf(file(documentId)))

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?,
        ) = rows(projection, file(parentDocumentId).listFiles().orEmpty().toList())

        override fun isChildDocument(parentDocumentId: String, documentId: String) =
            file(documentId)
                .canonicalFile
                .toPath()
                .startsWith(file(parentDocumentId).canonicalFile.toPath())

        override fun createDocument(
            parentDocumentId: String,
            mimeType: String,
            displayName: String,
        ): String {
            val f = File(file(parentDocumentId), displayName)
            check(if (mimeType == Document.MIME_TYPE_DIR) f.mkdir() else f.createNewFile())
            return f.relativeTo(base).path
        }

        override fun deleteDocument(documentId: String) {
            check(file(documentId).deleteRecursively())
        }

        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?) =
            ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
    }

    @Test
    fun exportsAndReopensAUserSelectedTree() {
        val app = RuntimeEnvironment.getApplication()
        val authority = "dev.carpathian.test.recordings"
        val info =
            ProviderInfo().apply {
                this.authority = authority
                name = Provider::class.java.name
                packageName = app.packageName
                applicationInfo = app.applicationInfo
                exported = true
                grantUriPermissions = true
                readPermission = "android.permission.MANAGE_DOCUMENTS"
                writePermission = readPermission
            }
        val controller = Robolectric.buildContentProvider(Provider::class.java).create(info)
        try {
            val root =
                DocumentRecordingFolder(
                    app.contentResolver,
                    DocumentsContract.buildTreeDocumentUri(authority, "."),
                )
            val (name, folder) = root.newExport("Zare-recordings-test")
            assertEquals("Zare-recordings-test", name)
            assertEquals(
                "1.wav",
                folder.write("1.wav", "audio/wav") { it.write(byteArrayOf(1, 2, 3)) },
            )
            folder.write("zare-recordings.json", "application/json") {
                it.write("{}".encodeToByteArray())
            }
            val fresh =
                DocumentRecordingFolder(
                    app.contentResolver,
                    DocumentsContract.buildTreeDocumentUri(authority, name),
                )
            assertArrayEquals(byteArrayOf(1, 2, 3), fresh.read("1.wav").use { it.readBytes() })
            assertEquals(
                "{}",
                fresh.read("zare-recordings.json").bufferedReader().use { it.readText() },
            )
            assertTrue(runCatching { root.read("1.wav") }.isFailure)
            folder.discardNewExport()
        } finally {
            controller.shutdown()
        }
    }
}
