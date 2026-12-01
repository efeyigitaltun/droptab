package com.droptab.app.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Android 10+ implementation restricted to DropTab's Download collection path. */
class MediaStoreTransferStorage(
    context: Context,
    private val filenameSanitizer: FilenameSanitizer = FilenameSanitizer(),
    private val onUriReadPermissionFailure: (String) -> Unit = {},
) : TransferStorage, RelativePathTransferStorage, PendingMediaStore {
    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val ownerPackage = context.applicationContext.packageName
    private val insertMutex = Mutex()

    override suspend fun createPendingFile(displayName: String): PendingTransferFile =
        createPendingFile(displayName, null)

    override suspend fun createPendingFile(
        displayName: String,
        relativePath: String?,
    ): PendingTransferFile = insertMutex.withLock {
        withContext(Dispatchers.IO) {
            val safeRelativePath = RelativePathSanitizer.sanitizeDirectoryPath(relativePath)
                ?: throw IOException("The incoming folder path is invalid")
            val destinationPath = if (safeRelativePath.isBlank()) {
                RELATIVE_PATH
            } else {
                "$RELATIVE_PATH/$safeRelativePath"
            }
            val safeName = filenameSanitizer.uniqueName(displayName) { name ->
                nameExists(name, destinationPath)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeFor(safeName))
                put(MediaStore.MediaColumns.RELATIVE_PATH, destinationPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(COLLECTION_URI, values)
                ?: throw IOException("MediaStore could not create an incoming file")
            PendingTransferFile(uri.toString(), uri.toString(), safeName)
        }
    }

    override suspend fun openOutputStream(fileId: String): OutputStream = withContext(Dispatchers.IO) {
        resolver.openOutputStream(Uri.parse(fileId), "w")
            ?: throw IOException("MediaStore did not provide an output stream")
    }

    override suspend fun publishPendingFile(fileId: String) = withContext(Dispatchers.IO) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        val updated = resolver.update(Uri.parse(fileId), values, null, null)
        if (updated != 1) throw IOException("MediaStore could not publish the incoming file")
    }

    override suspend fun deletePendingFile(fileId: String) {
        withContext(Dispatchers.IO) {
            if (isPending(fileId) == true) resolver.delete(Uri.parse(fileId), null, null)
        }
    }

    override suspend fun describeFile(fileId: String): StoredTransferFile? = withContext(Dispatchers.IO) {
        val uri = Uri.parse(fileId)
        try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@withContext null
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameColumn >= 0 && !cursor.isNull(nameColumn)) {
                    cursor.getString(nameColumn)
                } else {
                    uri.lastPathSegment ?: "shared_file"
                }
                val size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else 0L
                val mime = resolver.getType(uri) ?: "application/octet-stream"
                StoredTransferFile(fileId, filenameSanitizer.sanitize(name), size, mime)
            }
        } catch (failure: SecurityException) {
            onUriReadPermissionFailure(fileId)
            throw failure
        }
    }

    override suspend fun openInputStream(fileId: String): InputStream? = withContext(Dispatchers.IO) {
        try {
            resolver.openInputStream(Uri.parse(fileId))
        } catch (failure: SecurityException) {
            onUriReadPermissionFailure(fileId)
            throw failure
        }
    }

    override suspend fun pendingFileIds(): Set<String> = withContext(Dispatchers.IO) {
        val pending = linkedSetOf<String>()
        resolver.query(
            COLLECTION_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.IS_PENDING} = ? AND " +
                "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?) AND " +
                "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
            arrayOf("1", RELATIVE_PATH, "$RELATIVE_PATH/%", ownerPackage),
            null,
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            while (cursor.moveToNext()) {
                pending += ContentUris.withAppendedId(COLLECTION_URI, cursor.getLong(idColumn)).toString()
            }
        }
        pending
    }

    override suspend fun isPending(uri: String): Boolean? = withContext(Dispatchers.IO) {
        val parsedUri = Uri.parse(uri)
        if (parsedUri.authority != COLLECTION_URI.authority) return@withContext null
        resolver.query(
            parsedUri,
            arrayOf(
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val ownerColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val storedPath = cursor.getString(pathColumn).orEmpty().trimEnd('/')
                        if (cursor.getString(ownerColumn) != ownerPackage ||
                            (storedPath != RELATIVE_PATH && !storedPath.startsWith("$RELATIVE_PATH/"))
                        ) {
                null
            } else {
                cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)) == 1
            }
        }
    }

    override suspend fun deleteIfPending(uri: String): Boolean = withContext(Dispatchers.IO) {
        if (isPending(uri) != true) return@withContext false
        resolver.delete(Uri.parse(uri), null, null) > 0
    }

    private fun nameExists(name: String, relativePath: String): Boolean = resolver.query(
        COLLECTION_URI,
        arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
        arrayOf(name, relativePath),
        null,
    )?.use { it.moveToFirst() } ?: false

    private fun mimeTypeFor(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    companion object {
        const val RELATIVE_PATH = "Download/DropTab"
        val COLLECTION_URI: Uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    }
}
