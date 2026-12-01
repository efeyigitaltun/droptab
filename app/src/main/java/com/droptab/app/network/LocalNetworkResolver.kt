package com.droptab.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface

/** Candidate interface data kept free of Android types for deterministic selection tests. */
data class LocalInterfaceSnapshot(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val addresses: List<String>,
    val priority: LocalInterfacePriority = LocalInterfacePriority.OTHER,
)

enum class LocalInterfacePriority {
    WIFI,
    LOCAL_NETWORK,
    OTHER,
}

sealed interface LocalNetworkStatus {
    data class Available(val addresses: List<String>) : LocalNetworkStatus {
        val primaryAddress: String get() = addresses.first()
    }

    data object PermissionDenied : LocalNetworkStatus
    data object Unavailable : LocalNetworkStatus
}

/** Discovers private IPv4 addresses on currently connected, non-VPN network interfaces. */
class LocalNetworkResolver(context: Context) {
    private val appContext = context.applicationContext

    fun resolve(): LocalNetworkStatus {
        if (Build.VERSION.SDK_INT >= ACCESS_LOCAL_NETWORK_API) {
            val permission = runCatching {
                appContext.checkSelfPermission(ACCESS_LOCAL_NETWORK_PERMISSION)
            }.getOrElse { return if (it is SecurityException) LocalNetworkStatus.PermissionDenied else LocalNetworkStatus.Unavailable }
            if (permission != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return LocalNetworkStatus.PermissionDenied
            }
        }

        return try {
            val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return LocalNetworkStatus.Unavailable
            val activePriorities = activeInterfacePriorities(connectivity)
            if (activePriorities.isEmpty()) return LocalNetworkStatus.Unavailable

            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val snapshots = interfaces.mapNotNull { networkInterface ->
                val priority = activePriorities[networkInterface.name] ?: return@mapNotNull null
                val isUp = runCatching { networkInterface.isUp }.getOrDefault(false)
                val isLoopback = runCatching { networkInterface.isLoopback }.getOrDefault(true)
                LocalInterfaceSnapshot(
                    name = networkInterface.name,
                    isUp = isUp,
                    isLoopback = isLoopback,
                    addresses = networkInterface.inetAddresses.toList().mapNotNull { address ->
                        (address as? Inet4Address)?.hostAddress
                    },
                    priority = priority,
                )
            }
            val addresses = selectPreferredLocalAddresses(snapshots)
            if (addresses.isEmpty()) LocalNetworkStatus.Unavailable else LocalNetworkStatus.Available(addresses)
        } catch (_: SecurityException) {
            LocalNetworkStatus.PermissionDenied
        } catch (_: Exception) {
            LocalNetworkStatus.Unavailable
        }
    }

    @Suppress("DEPRECATION")
    private fun activeInterfacePriorities(connectivity: ConnectivityManager): Map<String, LocalInterfacePriority> {
        val networks = (connectivity.allNetworks.asList() + listOfNotNull(connectivity.activeNetwork)).distinct()
        val priorities = mutableMapOf<String, LocalInterfacePriority>()
        networks.forEach { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@forEach
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@forEach
            val interfaceName = connectivity.getLinkProperties(network)?.interfaceName ?: return@forEach
            val priority = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LocalInterfacePriority.WIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LocalInterfacePriority.LOCAL_NETWORK
                else -> LocalInterfacePriority.OTHER
            }
            val previous = priorities[interfaceName]
            if (previous == null || priority.ordinal < previous.ordinal) priorities[interfaceName] = priority
        }
        return priorities
    }

    private companion object {
        const val ACCESS_LOCAL_NETWORK_API = 37
        const val ACCESS_LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}

/** Returns usable RFC1918 IPv4 addresses, preferring Wi-Fi then other local links. */
fun selectPreferredLocalAddresses(interfaces: List<LocalInterfaceSnapshot>): List<String> {
    return interfaces.asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { snapshot ->
            snapshot.addresses.asSequence()
                .filter(::isPrivateIpv4)
                .map { address -> snapshot.priority to address }
        }
        .sortedBy { it.first.ordinal }
        .map { it.second }
        .distinct()
        .toList()
}

private fun isPrivateIpv4(address: String): Boolean {
    val octets = address.split('.')
    if (octets.size != 4) return false
    val parts = octets.map { part ->
        if (part.isEmpty() || part.any { !it.isDigit() }) return false
        part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false
    }
    if (parts[0] == 169 && parts[1] == 254) return false
    return parts[0] == 10 ||
        (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168)
}
