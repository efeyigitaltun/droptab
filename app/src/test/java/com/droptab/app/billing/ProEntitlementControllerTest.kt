package com.droptab.app.billing

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProEntitlementControllerTest {
    @Test
    fun billingFailureKeepsLastVerifiedProEntitlement() = runTest {
        val persistence = FakeProEntitlementPersistence()
        val controller = ProEntitlementController(persistence)
        controller.loadCachedEntitlement()
        controller.applySuccessfulPurchaseQuery(hasPurchasedPro = true, hasPendingPro = false)

        controller.retainOnBillingFailure()

        assertEquals(ProEntitlementState.Pro, controller.state.value)
        assertTrue(persistence.verifiedPro)
    }

    @Test
    fun successfulQueryWithoutPurchaseProcessesRefundOrRevocation() = runTest {
        val persistence = FakeProEntitlementPersistence(verifiedPro = true)
        val controller = ProEntitlementController(persistence)
        controller.loadCachedEntitlement()
        assertEquals(ProEntitlementState.Pro, controller.state.value)

        controller.applySuccessfulPurchaseQuery(hasPurchasedPro = false, hasPendingPro = false)

        assertEquals(ProEntitlementState.Free, controller.state.value)
        assertFalse(persistence.verifiedPro)
    }

    @Test
    fun pendingPurchaseNeverGrantsProOrChangesVerifiedCache() = runTest {
        val persistence = FakeProEntitlementPersistence()
        val controller = ProEntitlementController(persistence)
        controller.loadCachedEntitlement()

        controller.markPurchasePending()

        assertEquals(ProEntitlementState.Pending, controller.state.value)
        assertFalse(persistence.verifiedPro)
    }

    private class FakeProEntitlementPersistence(
        var verifiedPro: Boolean = false,
    ) : ProEntitlementPersistence {
        override suspend fun readVerifiedPro(): Boolean = verifiedPro
        override suspend fun writeVerifiedPro(isPro: Boolean) {
            verifiedPro = isPro
        }
    }
}
