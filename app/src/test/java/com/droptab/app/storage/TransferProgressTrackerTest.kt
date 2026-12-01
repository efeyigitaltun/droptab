package com.droptab.app.storage

import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TransferProgressTrackerTest {
    @Test
    fun failureStoresShortErrorReasonOnTransfer() {
        val tracker = TransferProgressTracker()
        tracker.begin("download-1", TransferDirection.DOWNLOAD, "photo.jpg", 2_048L, Job())

        tracker.fail("download-1", "İstemci bağlantıyı kapattı")

        val transfer = tracker.progress.value.single()
        assertEquals(TransferStatus.FAILED, transfer.status)
        assertEquals("İstemci bağlantıyı kapattı", transfer.errorReason)
    }

    @Test
    fun successfulTransferHasNoErrorReason() {
        val tracker = TransferProgressTracker()
        tracker.begin("download-2", TransferDirection.DOWNLOAD, "photo.jpg", 2_048L, Job())

        tracker.complete("download-2")

        val transfer = tracker.progress.value.single()
        assertEquals(TransferStatus.COMPLETED, transfer.status)
        assertNull(transfer.errorReason)
    }
}
