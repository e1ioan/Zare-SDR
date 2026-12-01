package dev.carpathian.sdr.library

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream
import java.io.OutputStream

internal interface RecordingFolder {
    fun read(name: String): InputStream

    fun write(name: String, mime: String, writer: (OutputStream) -> Unit): String
}

/** Only immediate children of the directory chosen in the Android system picker. */
internal class DocumentRecordingFolder
private constructor(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val directory: Uri,
) : RecordingFolder {
    constructor(
        resolver: ContentResolver,
        tree: Uri,
    ) : this(
        resolver,
        tree,
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
    )

    private fun create(name: String, type: String) =
        DocumentsContract.createDocument(resolver, directory, type, name)
            ?: error("Cannot create $name")

    private fun name(uri: Uri) =
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: error("Cannot read the exported file name")

    fun newExport(name: String): Pair<String, DocumentRecordingFolder> {
        val uri = create(name, Document.MIME_TYPE_DIR)
        return this.name(uri) to DocumentRecordingFolder(resolver, tree, uri)
    }

    fun discardNewExport() {
        DocumentsContract.deleteDocument(resolver, directory)
    }

    private val children by lazy {
        val query =
            DocumentsContract.buildChildDocumentsUriUsingTree(
                tree,
                DocumentsContract.getDocumentId(directory),
            )
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID)
        buildMap<String, MutableList<String>> {
            checkNotNull(resolver.query(query, columns, null, null)) {
                    "Cannot list the selected folder"
                }
                .use { c ->
                    while (c.moveToNext()) getOrPut(c.getString(0)) { mutableListOf() }
                        .add(c.getString(1))
                }
        }
    }

    override fun read(name: String): InputStream {
        val id =
            children[name]?.singleOrNull()
                ?: error(
                    "Missing or ambiguous $name. Select the folder containing zare-recordings.json."
                )
        return resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id))
            ?: error("Cannot open $name")
    }

    override fun write(name: String, mime: String, writer: (OutputStream) -> Unit): String {
        val uri = create(name, mime)
        (resolver.openOutputStream(uri, "wt") ?: error("Cannot write $name")).use(writer)
        return this.name(uri)
    }
}
