package com.droptab.app.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.ProductDetails
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Owns the Play Billing connection and keeps its last verified Pro result available offline. */
class BillingManager(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val entitlementController = ProEntitlementController(DataStoreProEntitlementPersistence(appContext))
    private val cacheLoaded = CompletableDeferred<Unit>()
    private val mutableMessage = MutableStateFlow<String?>(null)
    private val mutableProductPrice = MutableStateFlow<String?>(null)
    private val queuedActions = mutableListOf<() -> Unit>()
    private var connecting = false

    val entitlementState: StateFlow<ProEntitlementState> = entitlementController.state
    val message: StateFlow<String?> = mutableMessage.asStateFlow()
    val productPrice: StateFlow<String?> = mutableProductPrice.asStateFlow()

    private val purchasesUpdatedListener = PurchasesUpdatedListener { result, purchases ->
        when {
            result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null -> {
                handlePurchaseUpdates(purchases)
            }
            result.responseCode == BillingClient.BillingResponseCode.USER_CANCELED -> {
                mutableMessage.value = "Satın alma iptal edildi."
            }
            else -> {
                mutableMessage.value = "Google Play'e bağlanılamadı. Son doğrulanmış Pro durumu korundu."
                entitlementController.retainOnBillingFailure()
            }
        }
    }

    private val billingClient = BillingClient.newBuilder(appContext)
        .setListener(purchasesUpdatedListener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build(),
        )
        .enableAutoServiceReconnection()
        .build()

    init {
        scope.launch {
            runCatching { entitlementController.loadCachedEntitlement() }
            cacheLoaded.complete(Unit)
            runWhenConnected(::queryPurchases)
        }
    }

    /** Called on Activity resume and by the restore button. */
    fun refreshPurchases() {
        mutableMessage.value = "Google Play satın alımları doğrulanıyor…"
        scope.launch {
            cacheLoaded.await()
            runWhenConnected(::queryPurchases)
        }
    }

    fun restorePurchases() = refreshPurchases()

    /** Loads current localized one-time product details immediately before launching Play UI. */
    fun launchProPurchase(activity: Activity) {
        mutableMessage.value = "Pro ürünü Google Play'den yükleniyor…"
        scope.launch {
            cacheLoaded.await()
            runWhenConnected {
                queryProductDetails { details ->
                    if (activity.isFinishing || activity.isDestroyed) return@queryProductDetails
                    if (details == null) {
                        mutableMessage.value = "Pro ürünü şu anda Google Play'de bulunamadı."
                        return@queryProductDetails
                    }
                    val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(details)
                        .apply {
                            details.oneTimePurchaseOfferDetailsList
                                ?.firstOrNull()
                                ?.offerToken
                                ?.takeIf(String::isNotBlank)
                                ?.let(::setOfferToken)
                        }
                        .build()
                    val result = billingClient.launchBillingFlow(
                        activity,
                        BillingFlowParams.newBuilder()
                            .setProductDetailsParamsList(listOf(productParams))
                            .build(),
                    )
                    if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                        mutableMessage.value = "Google Play satın alma ekranı açılamadı. Son doğrulanmış Pro durumu korundu."
                        entitlementController.retainOnBillingFailure()
                    } else {
                        mutableMessage.value = null
                    }
                }
            }
        }
    }

    private fun queryProductDetails(onResult: (ProductDetails?) -> Unit) {
        val product = QueryProductDetailsParams.Product.newBuilder()
            .setProductId(PRO_PRODUCT_ID)
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(listOf(product))
            .build()
        billingClient.queryProductDetailsAsync(params) { result, queryResult ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                mutableMessage.value = "Google Play ürün bilgisi alınamadı. Son doğrulanmış Pro durumu korundu."
                entitlementController.retainOnBillingFailure()
                onResult(null)
                return@queryProductDetailsAsync
            }
            val details = queryResult.productDetailsList.firstOrNull { it.productId == PRO_PRODUCT_ID }
            mutableProductPrice.value = details
                ?.oneTimePurchaseOfferDetailsList
                ?.firstOrNull()
                ?.formattedPrice
            onResult(details)
        }
    }

    private fun queryPurchases() {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        billingClient.queryPurchasesAsync(params) { result, purchases ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                mutableMessage.value = "Satın almalar doğrulanamadı. Son doğrulanmış Pro durumu korundu."
                entitlementController.retainOnBillingFailure()
                return@queryPurchasesAsync
            }
            val proPurchases = purchases.filter { purchase -> PRO_PRODUCT_ID in purchase.products }
            val purchased = proPurchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
            val pending = proPurchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }
            scope.launch {
                entitlementController.applySuccessfulPurchaseQuery(
                    hasPurchasedPro = purchased.isNotEmpty(),
                    hasPendingPro = pending,
                )
                purchased.forEach(::acknowledgeIfNeeded)
                mutableMessage.value = when {
                    purchased.isNotEmpty() -> null
                    pending -> "Ödeme beklemede. Ödeme tamamlanınca Pro açılacak."
                    else -> "Pro satın alımı bulunamadı."
                }
            }
        }
    }

    private fun handlePurchaseUpdates(purchases: List<Purchase>) {
        val proPurchases = purchases.filter { PRO_PRODUCT_ID in it.products }
        val purchased = proPurchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
        val pending = proPurchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }
        when {
            purchased.isNotEmpty() -> scope.launch {
                entitlementController.applyVerifiedPurchase()
                purchased.forEach(::acknowledgeIfNeeded)
                mutableMessage.value = "DropTab Pro satın alımı doğrulandı."
                queryPurchases()
            }
            pending -> {
                entitlementController.markPurchasePending()
                mutableMessage.value = "Ödeme beklemede. Ödeme tamamlanınca Pro açılacak."
            }
            else -> queryPurchases()
        }
    }

    private fun acknowledgeIfNeeded(purchase: Purchase) {
        if (purchase.isAcknowledged) return
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        billingClient.acknowledgePurchase(params) { result ->
            mutableMessage.value = if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                null
            } else {
                "Pro etkin. Satın alma onayı yeniden denenecek."
            }
        }
    }

    private fun runWhenConnected(action: () -> Unit) {
        if (billingClient.isReady) {
            action()
            return
        }
        val shouldConnect = synchronized(queuedActions) {
            queuedActions += action
            if (connecting) false else {
                connecting = true
                true
            }
        }
        if (!shouldConnect) return
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: com.android.billingclient.api.BillingResult) {
                val actions = synchronized(queuedActions) {
                    connecting = false
                    queuedActions.toList().also { queuedActions.clear() }
                }
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    actions.forEach { it() }
                } else {
                    mutableMessage.value = "Google Play Billing kullanılamıyor. Son doğrulanmış Pro durumu korundu."
                    entitlementController.retainOnBillingFailure()
                }
            }

            override fun onBillingServiceDisconnected() {
                synchronized(queuedActions) { connecting = false }
                entitlementController.retainOnBillingFailure()
            }
        })
    }

    fun close() {
        billingClient.endConnection()
        scope.cancel()
    }

    companion object {
        const val PRO_PRODUCT_ID = "droptab_pro_lifetime"
    }
}
