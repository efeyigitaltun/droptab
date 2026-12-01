package com.droptab.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/** Advertises the HTTP server with DNS-SD and answers droptab.local mDNS A queries. */
class MdnsServiceAdvertiser(
    context: Context,
    private val port: Int,
    private val localIpv4: String,
) {
    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val closed = AtomicBoolean(false)
    private var multicastSocket: MulticastSocket? = null
    private var receiveThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var registrationPending = false
    private var serviceRegistered = false

    /** Returns true only when the droptab.local address responder is listening. */
    fun startAddressResponder(): Boolean {
        if (closed.get()) return false
        return startAddressResponderSocket()
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return

        val registrationToRemove = synchronized(stateLock) {
            val listener = registrationListener
            val shouldUnregister = serviceRegistered
            registrationListener = null
            registrationPending = false
            serviceRegistered = false
            if (shouldUnregister) listener else null
        }
        registrationToRemove?.let { listener ->
            runCatching { nsdManager()?.unregisterService(listener) }
        }

        val resources = synchronized(stateLock) {
            val socket = multicastSocket
            val thread = receiveThread
            val lock = multicastLock
            multicastSocket = null
            receiveThread = null
            multicastLock = null
            Triple(socket, thread, lock)
        }
        runCatching { resources.first?.close() }
        resources.second?.interrupt()
        resources.third?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    fun registerDnsSdService() {
        if (closed.get()) return
        val manager = nsdManager() ?: return
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                synchronized(stateLock) {
                    if (registrationListener === this) {
                        registrationPending = false
                        serviceRegistered = false
                    }
                }
            }

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                val unregisterLateRegistration = synchronized(stateLock) {
                    if (closed.get()) {
                        true
                    } else {
                        registrationPending = false
                        serviceRegistered = true
                        false
                    }
                }
                if (unregisterLateRegistration) {
                    runCatching { manager.unregisterService(this) }
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                synchronized(stateLock) {
                    if (registrationListener === this) serviceRegistered = false
                }
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }

        synchronized(stateLock) {
            if (closed.get()) return
            registrationListener = listener
            registrationPending = true
        }
        try {
            manager.registerService(
                NsdServiceInfo().apply {
                    serviceName = SERVICE_NAME
                    serviceType = SERVICE_TYPE
                    this.port = this@MdnsServiceAdvertiser.port
                },
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
        } catch (_: Exception) {
            synchronized(stateLock) {
                if (registrationListener === listener) {
                    registrationListener = null
                    registrationPending = false
                    serviceRegistered = false
                }
            }
        }
    }

    private fun startAddressResponderSocket(): Boolean {
        val address = runCatching { InetAddress.getByName(localIpv4) as? Inet4Address }.getOrNull() ?: return false
        val networkInterface = runCatching { activeWifiInterface(address) }.getOrNull() ?: return false
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        val acquiredLock = runCatching {
            wifiManager.createMulticastLock("DropTab-mDNS").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull() ?: return false

        var socket: MulticastSocket? = null
        return try {
            socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(MDNS_PORT))
                setNetworkInterface(networkInterface)
                setTimeToLive(MDNS_TTL)
                joinGroup(InetSocketAddress(MDNS_GROUP_ADDRESS, MDNS_PORT), networkInterface)
            }
            val listener = Thread(
                { receiveQueries(requireNotNull(socket), address) },
                "DropTab-mDNS",
            ).apply { isDaemon = true }

            synchronized(stateLock) {
                if (closed.get()) return@synchronized false
                multicastSocket = socket
                multicastLock = acquiredLock
                receiveThread = listener
                listener.start()
                true
            }.also { started ->
                if (!started) {
                    runCatching { socket.close() }
                    runCatching { if (acquiredLock.isHeld) acquiredLock.release() }
                }
            }
        } catch (_: Exception) {
            runCatching { socket?.close() }
            runCatching { if (acquiredLock.isHeld) acquiredLock.release() }
            false
        }
    }

    private fun receiveQueries(socket: MulticastSocket, address: Inet4Address) {
        val buffer = ByteArray(MAX_MDNS_PACKET_SIZE)
        while (!closed.get() && !socket.isClosed) {
            val datagram = java.net.DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(datagram)
            } catch (_: SocketException) {
                if (socket.isClosed || closed.get()) return
                continue
            } catch (_: IOException) {
                if (socket.isClosed || closed.get()) return
                continue
            }

            val query = datagram.data.copyOfRange(datagram.offset, datagram.offset + datagram.length)
            val response = MdnsPacketCodec.createResponse(query, address) ?: continue
            if (closed.get() || socket.isClosed) return
            try {
                socket.send(java.net.DatagramPacket(response, response.size, MDNS_GROUP_ADDRESS, MDNS_PORT))
            } catch (_: IOException) {
                if (socket.isClosed || closed.get()) return
            }
        }
    }

    private fun activeWifiInterface(address: Inet4Address): NetworkInterface? {
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        @Suppress("DEPRECATION")
        val networks = (connectivity.allNetworks.asList() + listOfNotNull(connectivity.activeNetwork)).distinct()
        return networks.firstNotNullOfOrNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@firstNotNullOfOrNull null
            val name = connectivity.getLinkProperties(network)?.interfaceName
                ?: return@firstNotNullOfOrNull null
            val networkInterface = NetworkInterface.getByName(name)
                ?: return@firstNotNullOfOrNull null
            val hasAddress = networkInterface.inetAddresses.toList().any { it == address }
            if (networkInterface.isUp && networkInterface.supportsMulticast() && hasAddress) networkInterface else null
        }
    }

    private fun nsdManager(): NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    companion object {
        private const val SERVICE_NAME = "DropTab"
        private const val SERVICE_TYPE = "_http._tcp."
        private const val MDNS_PORT = 5353
        private const val MDNS_TTL = 255
        private const val MAX_MDNS_PACKET_SIZE = 9_000
        private val MDNS_GROUP_ADDRESS: InetAddress = InetAddress.getByName("224.0.0.251")
    }
}
