package com.droptab.app.storage

/** Operations over application-owned MediaStore rows used during startup recovery. */
interface PendingMediaStore {
    suspend fun pendingFileIds(): Set<String>
    /** Returns null when the URI no longer exists. */
    suspend fun isPending(uri: String): Boolean?
    /** Deletes only when the current row still has IS_PENDING=1. */
    suspend fun deleteIfPending(uri: String): Boolean
}

class PendingTransferReconciler(
    private val mediaStore: PendingMediaStore,
    private val pendingTransfers: PendingTransferStore,
) {
    suspend fun reconcile() {
        val recorded = pendingTransfers.records()
        val recordedUris = recorded.mapTo(mutableSetOf()) { it.uri }

        recorded.forEach { record ->
            when (mediaStore.isPending(record.uri)) {
                true -> {
                    if (mediaStore.deleteIfPending(record.uri)) pendingTransfers.remove(record.uri)
                }
                false, null -> pendingTransfers.remove(record.uri)
            }
        }

        for (uri in mediaStore.pendingFileIds().filterNot(recordedUris::contains)) {
            mediaStore.deleteIfPending(uri)
        }
    }
}
