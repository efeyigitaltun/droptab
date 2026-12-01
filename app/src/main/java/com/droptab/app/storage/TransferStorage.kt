package com.droptab.app.storage

import java.io.InputStream
import java.io.OutputStream

/** Metadata for a file addressable by the active storage implementation. */
data class StoredTransferFile(
    val fileId: String,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String = "application/octet-stream",
    val sha256: String? = null,
)

data class PendingTransferFile(
    val fileId: String,
    val uri: String,
    val displayName: String,
)

/** Storage boundary used by the transfer engine and JVM tests. */
interface TransferStorage {
    suspend fun createPendingFile(displayName: String): PendingTransferFile
    suspend fun openOutputStream(fileId: String): OutputStream
    suspend fun publishPendingFile(fileId: String)
    suspend fun deletePendingFile(fileId: String)
    suspend fun describeFile(fileId: String): StoredTransferFile?
    suspend fun openInputStream(fileId: String): InputStream?
}

/** Optional capability for placing incoming files in a safely chosen relative directory. */
interface RelativePathTransferStorage {
    suspend fun createPendingFile(displayName: String, relativePath: String?): PendingTransferFile
}
