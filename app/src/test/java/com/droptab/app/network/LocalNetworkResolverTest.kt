package com.droptab.app.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LocalNetworkResolverTest {
    @Test
    fun filtersLoopbackLinkLocalClosedAndPublicAddresses() {
        val interfaces = listOf(
            LocalInterfaceSnapshot(
                name = "closed-test-interface",
                isUp = false,
                isLoopback = false,
                addresses = listOf("192.168.4.2"),
                priority = LocalInterfacePriority.WIFI,
            ),
            LocalInterfaceSnapshot(
                name = "loopback-test-interface",
                isUp = true,
                isLoopback = true,
                addresses = listOf("127.0.0.1", "192.168.4.3"),
                priority = LocalInterfacePriority.WIFI,
            ),
            LocalInterfaceSnapshot(
                name = "active-test-interface",
                isUp = true,
                isLoopback = false,
                addresses = listOf("169.254.1.4", "8.8.8.8", "192.168.4.5"),
            ),
        )

        assertEquals(listOf("192.168.4.5"), selectPreferredLocalAddresses(interfaces))
    }

    @Test
    fun prefersWifiThenLocalNetworkAndReturnsPrivateIpv4Ranges() {
        val interfaces = listOf(
            LocalInterfaceSnapshot(
                name = "other-active-interface",
                isUp = true,
                isLoopback = false,
                addresses = listOf("10.2.3.4", "172.16.0.1", "172.31.255.254", "172.32.0.1"),
                priority = LocalInterfacePriority.OTHER,
            ),
            LocalInterfaceSnapshot(
                name = "ethernet-test-interface",
                isUp = true,
                isLoopback = false,
                addresses = listOf("192.168.1.20", "192.167.1.20"),
                priority = LocalInterfacePriority.LOCAL_NETWORK,
            ),
            LocalInterfaceSnapshot(
                name = "wifi-test-interface",
                isUp = true,
                isLoopback = false,
                addresses = listOf("192.168.1.10", "10.0.0.2"),
                priority = LocalInterfacePriority.WIFI,
            ),
        )

        assertEquals(
            listOf("192.168.1.10", "10.0.0.2", "192.168.1.20", "10.2.3.4", "172.16.0.1", "172.31.255.254"),
            selectPreferredLocalAddresses(interfaces),
        )
    }

    @Test
    fun deduplicatesAndRejectsMalformedIpv4Values() {
        val interfaces = listOf(
            LocalInterfaceSnapshot("wifi", true, false, listOf("10.0.0.7", "10.0.0.7", "192.168.1", "172.40.1.1"), LocalInterfacePriority.WIFI),
            LocalInterfaceSnapshot("ethernet", true, false, listOf("10.0.0.7", "192.168.0.256"), LocalInterfacePriority.LOCAL_NETWORK),
        )

        assertEquals(listOf("10.0.0.7"), selectPreferredLocalAddresses(interfaces))
    }
}
