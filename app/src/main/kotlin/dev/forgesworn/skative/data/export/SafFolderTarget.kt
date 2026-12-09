package dev.forgesworn.skative.data.export

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The one [BackupTarget] this session ships: a folder the rider picked once
 * with `ACTION_OPEN_DOCUMENT_TREE`, so Drive, Nextcloud or a plain SD card
 * all work the same way (decisions-v0.2 §35 session 4, decision 1).
 *
 * Built on [DocumentsContract] directly rather than the `documentfile`
 * artifact, matching how [ScrapbookBackupViewModel.describeDestination]
 * already reads a picked document back -- no new dependency for what is a
 * handful of provider calls.
 *
 * A lost permission -- the rider revoked it, the provider app was
 * uninstalled, the folder itself was deleted on the other end -- surfaces as
 * whatever the provider throws (typically a [SecurityException] or a null
 * from [createDocument]/[openOutputStream]); [AutoBackupRunner] is what turns
 * that into "failing" rather than a crash.
 */
class SafFolderTarget(
    private val context: Context,
    private val folderUri: Uri,
) : BackupTarget {

    private val resolver get() = context.contentResolver
    private val treeDocumentId: String by lazy { DocumentsContract.getTreeDocumentId(folderUri) }
    private val treeDocumentUri: Uri by lazy { DocumentsContract.buildDocumentUriUsingTree(folderUri, treeDocumentId) }
    private val childrenUri: Uri by lazy {
        DocumentsContract.buildChildDocumentsUriUsingTree(folderUri, treeDocumentId)
    }

    override val id: String get() = folderUri.toString()

    override val label: String
        get() = runCatching {
            resolver.query(
                treeDocumentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull() ?: folderUri.lastPathSegment ?: folderUri.toString()

    override suspend fun write(fileName: String, body: suspend (OutputStream) -> Unit): String =
        withContext(Dispatchers.IO) {
            // A same-named leftover from an interrupted previous write would
            // otherwise make createDocument mint "name (1).zip" instead of
            // replacing it, silently doubling up on disk.
            findChild(fileName)?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            val created = DocumentsContract.createDocument(resolver, treeDocumentUri, MIME_ZIP, fileName)
                ?: error("Could not create $fileName in $label")
            // The provider is free to mint its own name for what it was
            // asked to create -- notably appending the extension its
            // declared mime type implies onto a name that did not already
            // end in it. Whatever it actually holds this under is what every
            // later call must use, not the name we asked for.
            val actualName = displayNameOf(created) ?: fileName
            var wroteFully = false
            try {
                val stream = resolver.openOutputStream(created) ?: error("Could not open $fileName for writing")
                stream.use { body(it) }
                wroteFully = true
            } finally {
                // A zip that stopped part way is not a backup, and leaving it
                // under the name a real one would use is worse than nothing --
                // BackupCoordinator's own reasoning for the manual export.
                if (!wroteFully) runCatching { DocumentsContract.deleteDocument(resolver, created) }
            }
            actualName
        }

    override suspend fun read(fileName: String): InputStream? = withContext(Dispatchers.IO) {
        findChild(fileName)?.let { uri -> resolver.openInputStream(uri) }
    }

    override suspend fun rename(fromName: String, toName: String): String = withContext(Dispatchers.IO) {
        val uri = findChild(fromName) ?: error("Could not find $fromName in $label to rename")
        val renamed = DocumentsContract.renameDocument(resolver, uri, toName)
            ?: error("Could not rename $fromName to $toName in $label")
        displayNameOf(renamed) ?: toName
    }

    override suspend fun list(): List<BackupTargetFile> = withContext(Dispatchers.IO) {
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
            null,
            null,
            null,
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0) ?: continue
                    add(BackupTargetFile(name, cursor.getLong(1)))
                }
            }
        }.orEmpty()
    }

    override suspend fun delete(fileName: String) = withContext(Dispatchers.IO) {
        findChild(fileName)?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
        Unit
    }

    /** The display name a document uri (freshly created or just renamed) actually holds, straight from the provider. */
    private fun displayNameOf(documentUri: Uri): String? =
        resolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    private fun findChild(fileName: String): Uri? =
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null,
            null,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) == fileName) {
                    return@use DocumentsContract.buildDocumentUriUsingTree(folderUri, cursor.getString(1))
                }
            }
            null
        }

    companion object {
        const val MIME_ZIP = "application/zip"

        /** The label to persist at the moment the rider picks the folder, before this class exists yet. */
        fun labelFor(context: Context, folderUri: Uri): String = SafFolderTarget(context, folderUri).label
    }
}
