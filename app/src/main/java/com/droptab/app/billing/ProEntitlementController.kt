package com.droptab.app.billing

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Pro access is granted only by a completed, Play-reported purchase. */
enum class ProEntitlementState {
    Free,
    Pending,
    Pro,
}

interface ProEntitlementPersistence {
    suspend fun readVerifiedPro(): Boolean
    suspend fun writeVerifiedPro(isPro: Boolean)
}

private val Context.proEntitlementDataStore by preferencesDataStore(name = "pro_entitlement")

/** Stores only the last entitlement confirmed by a successful Play Billing response. */
class DataStoreProEntitlementPersistence(context: Context) : ProEntitlementPersistence {
    private val dataStore = context.applicationContext.proEntitlementDataStore
    private val verifiedProKey = booleanPreferencesKey("verified_pro")

    override suspend fun readVerifiedPro(): Boolean =
        dataStore.data.first()[verifiedProKey] ?: false

    override suspend fun writeVerifiedPro(isPro: Boolean) {
        dataStore.edit { preferences -> preferences[verifiedProKey] = isPro }
    }
}

/** Billing-independent state machine; failed/offline requests deliberately make no changes. */
class ProEntitlementController(
    private val persistence: ProEntitlementPersistence,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(ProEntitlementState.Free)
    val state: StateFlow<ProEntitlementState> = mutableState.asStateFlow()

    suspend fun loadCachedEntitlement() = mutex.withLock {
        mutableState.value = if (persistence.readVerifiedPro()) {
            ProEntitlementState.Pro
        } else {
            ProEntitlementState.Free
        }
    }

    /** Call only after queryPurchasesAsync returned BillingResponseCode.OK. */
    suspend fun applySuccessfulPurchaseQuery(hasPurchasedPro: Boolean, hasPendingPro: Boolean) = mutex.withLock {
        mutableState.value = when {
            hasPurchasedPro -> ProEntitlementState.Pro
            hasPendingPro -> ProEntitlementState.Pending
            else -> ProEntitlementState.Free
        }
        runCatching { persistence.writeVerifiedPro(hasPurchasedPro) }
    }

    /** A PURCHASED result delivered by Play is a verified purchase notification. */
    suspend fun applyVerifiedPurchase() = mutex.withLock {
        mutableState.value = ProEntitlementState.Pro
        runCatching { persistence.writeVerifiedPro(true) }
    }

    /** Pending purchases never grant Pro and do not revoke a previously verified purchase. */
    fun markPurchasePending() {
        if (mutableState.value != ProEntitlementState.Pro) {
            mutableState.value = ProEntitlementState.Pending
        }
    }

    /** Network/service failures are intentionally a no-op; the cached entitlement survives. */
    fun retainOnBillingFailure() = Unit
}
