package com.droptab.app.storage

import java.util.concurrent.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@kotlinx.serialization.Serializable
enum class TransferDirection { UPLOAD, DOWNLOAD }

@kotlinx.serialization.Serializable
enum class TransferStatus { IN_PROGRESS, COMPLETED, FAILED, CANCELLED }

@kotlinx.serialization.Serializable
data class TransferProgress(
    val transferId: String,
    val direction: TransferDirection,
    val fileName: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val status: TransferStatus,
    val errorReason: String? = null,
) {
    val percentComplete: Long
        get() = if (totalBytes <= 0L) 0L else
            ((bytesTransferred.coerceAtLeast(0L).coerceAtMost(totalBytes).toDouble() * 100.0) /
                totalBytes.toDouble()).toLong().coerceIn(0L, 100L)
}

/** Thread-safe in-memory progress feed and per-transfer coroutine cancellation. */
class TransferProgressTracker {
    private val lock = Any()
    private val transfers = LinkedHashMap<String, TransferProgress>()
    private val jobs = mutableMapOf<String, Job>()
    private val mutableProgress = MutableStateFlow<List<TransferProgress>>(emptyList())
    val progress: StateFlow<List<TransferProgress>> = mutableProgress.asStateFlow()

    fun begin(
        transferId: String,
        direction: TransferDirection,
        fileName: String,
        totalBytes: Long,
        job: Job,
    ) {
        require(totalBytes >= 0L)
        synchronized(lock) {
            check(transferId !in transfers) { "Transfer ID already exists" }
            transfers[transferId] = TransferProgress(
                transferId = transferId,
                direction = direction,
                fileName = fileName,
                bytesTransferred = 0L,
                totalBytes = totalBytes,
                status = TransferStatus.IN_PROGRESS,
            )
            jobs[transferId] = job
            publishLocked()
        }
    }

    fun update(transferId: String, bytesTransferred: Long) = updateStatus(
        transferId = transferId,
        bytesTransferred = bytesTransferred,
        status = null,
    )

    fun complete(transferId: String) = updateStatus(transferId, null, TransferStatus.COMPLETED)
    fun fail(transferId: String, errorReason: String? = null) =
        updateStatus(transferId, null, TransferStatus.FAILED, errorReason)
    fun cancel(transferId: String) = updateStatus(transferId, null, TransferStatus.CANCELLED)

    fun cancelTransfer(transferId: String): Boolean {
        val job: Job
        synchronized(lock) {
            val transfer = transfers[transferId] ?: return false
            if (transfer.status != TransferStatus.IN_PROGRESS) return false
            job = jobs[transferId] ?: return false
            transfers[transferId] = transfer.copy(status = TransferStatus.CANCELLED)
            jobs.remove(transferId)
            publishLocked()
        }
        job.cancel(CancellationException("Transfer $transferId was cancelled"))
        return true
    }

    fun cancelAllTransfers() {
        val activeJobs = synchronized(lock) {
            val activeIds = transfers.values
                .filter { it.status == TransferStatus.IN_PROGRESS }
                .map { it.transferId }
                .toSet()
            val toCancel = activeIds.mapNotNull(jobs::remove)
            activeIds.forEach { transferId ->
                transfers[transferId]?.let { transfers[transferId] = it.copy(status = TransferStatus.CANCELLED) }
            }
            publishLocked()
            toCancel
        }
        activeJobs.forEach { job -> job.cancel(CancellationException("The transfer service is stopping")) }
    }

    private fun updateStatus(
        transferId: String,
        bytesTransferred: Long?,
        status: TransferStatus?,
        errorReason: String? = null,
    ) {
        synchronized(lock) {
            val current = transfers[transferId] ?: return
            if (current.status != TransferStatus.IN_PROGRESS) return
            transfers[transferId] = current.copy(
                bytesTransferred = bytesTransferred?.coerceAtLeast(current.bytesTransferred) ?: current.bytesTransferred,
                status = status ?: current.status,
                errorReason = errorReason ?: current.errorReason,
            )
            if (status != null) jobs.remove(transferId)
            publishLocked()
        }
    }

    private fun publishLocked() {
        mutableProgress.value = transfers.values.toList()
    }
}
