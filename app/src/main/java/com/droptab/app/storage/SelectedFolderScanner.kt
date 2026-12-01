package com.droptab.app.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

import java.io.IOException
import java.util.ArrayDeque

/** A user-selected file reference and its path relative to the selected SAF tree. */
data class SelectedFolderFile(
    val uri: String,
    val relativePath: String,
)

/** Recursively traverses only a SAF tree explicitly selected by the user. */
object SelectedFolderScanner {
    private data class Folder(val documentId: String, val relativeDirectory: String)

    fun scan(context: Context, treeUri: Uri, maxFiles: Int = DEFAULT_MAX_FILES): List<SelectedFolderFile> {
        require(maxFiles > 0)
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val folders = ArrayDeque<Folder>()
        val results = mutableListOf<SelectedFolderFile>()
        val visited = mutableSetOf<String>()
        folders.addLast(Folder(rootId, ""))

        while (folders.isNotEmpty()) {
            val folder = folders.removeFirst()
            if (!visited.add(folder.documentId)) continue
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, folder.documentId)
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val documentId = cursor.getString(idColumn) ?: continue
                    val rawName = cursor.getString(nameColumn)?.takeIf(String::isNotBlank) ?: continue
                    if (rawName.any(Char::isISOControl) || rawName == "." || rawName == "..") continue
                    val name = FilenameSanitizer().sanitize(rawName)
                    val relative = listOf(folder.relativeDirectory, name)
                        .filter(String::isNotBlank)
                        .joinToString("/")
                    if (cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        folders.addLast(Folder(documentId, relative))
                    } else {
                        if (results.size >= maxFiles) {
                            throw IOException("The selected folder contains more than $maxFiles files")
                        }
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                        val parent = RelativePathSanitizer.sanitizeDirectoryPath(folder.relativeDirectory)
                            ?: throw IOException("The selected folder has an invalid relative path")
                        results += SelectedFolderFile(fileUri.toString(), parent)
                    }
                }
            } ?: throw IOException("The selected folder could not be read")
        }
        return results.distinctBy(SelectedFolderFile::uri)
    }

    const val DEFAULT_MAX_FILES = 5_000
}
