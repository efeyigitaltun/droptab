package com.droptab.app

import android.app.Application
import android.util.Log
import com.droptab.app.billing.BillingManager
import com.droptab.app.storage.DataStorePendingTransferStore
import com.droptab.app.storage.DataStoreTextHistoryStore
import com.droptab.app.storage.MediaStoreTransferStorage
import com.droptab.app.storage.PendingTransferReconciler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DropTabApp : Application() {
    lateinit var billingManager: BillingManager
        private set

    val textHistoryStore: DataStoreTextHistoryStore by lazy { DataStoreTextHistoryStore(this) }

    override fun onCreate() {
        super.onCreate()
        billingManager = BillingManager(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                val storage = MediaStoreTransferStorage(this@DropTabApp)
                PendingTransferReconciler(
                    mediaStore = storage,
                    pendingTransfers = DataStorePendingTransferStore(this@DropTabApp),
                ).reconcile()
            }.onFailure { failure ->
                Log.e("DropTabApp", "Pending transfer reconciliation failed", failure)
            }
        }
    }
}
