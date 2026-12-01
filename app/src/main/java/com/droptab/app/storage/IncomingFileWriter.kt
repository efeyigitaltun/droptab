package com.droptab.app.storage

import io.ktor.utils.io.ByteReadChannel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

data class IncomingTransferResult(
    val fileId: String,
    val fileName: String,
    val bytesTransferred: Long,
    val sha256: String,
)

/** Coordinates pending-row persistence, streaming, validation, publication, and rollback. */
class IncomingFileWriter(
    private val storage: TransferStorage,
    private val pendingStore: PendingTransferStore,
    private val filenameSanitizer: FilenameSanitizer = FilenameSanitizer(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    suspend fun write(
        source: ByteReadChannel,
        requestedName: String?,
        expectedLength: Long,
        expectedSha256: String? = null,
        relativePath: String? = null,
        onProgress: (Long) -> Unit = {},
    ): IncomingTransferResult {
        if (expectedLength <= 0) throw InvalidTransferException("Content-Length must be greater than zero")
        if (expectedSha256 != null && !StreamingTransfer.SHA256_PATTERN.matches(expectedSha256)) {
            throw InvalidTransferException("X-File-Sha256 must contain 64 hexadecimal characters")
        }

        val safeName = filenameSanitizer.sanitize(requestedName)
        val safeRelativePath = RelativePathSanitizer.sanitizeDirectoryPath(relativePath)
            ?: throw InvalidTransferException("Relative folder path is invalid")
        val pendingFile = (storage as? RelativePathTransferStorage)
            ?.createPendingFile(safeName, safeRelativePath)
            ?: storage.createPendingFile(safeName)
        val pendingRecord = PendingTransferRecord(pendingFile.uri, nowMillis())
        var published = false
        try {
            pendingStore.save(pendingRecord)
            val copyResult = StreamingTransfer.receive(
                source = source,
                destination = storage.openOutputStream(pendingFile.fileId),
                expectedLength = expectedLength,
                expectedSha256 = expectedSha256,
                onProgress = onProgress,
            )
            storage.publishPendingFile(pendingFile.fileId)
            published = true
            // A stale DataStore row is safe: startup reconciliation checks IS_PENDING first.
            runCatching { pendingStore.remove(pendingRecord.uri) }
            return IncomingTransferResult(
                fileId = pendingFile.fileId,
                fileName = pendingFile.displayName.ifBlank { safeName },
                bytesTransferred = copyResult.bytesTransferred,
                sha256 = copyResult.sha256,
            )
        } catch (failure: Throwable) {
            if (!published) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { storage.deletePendingFile(pendingFile.fileId) }
                    runCatching { pendingStore.remove(pendingRecord.uri) }
                }
            }
            throw failure
        }
    }
}
