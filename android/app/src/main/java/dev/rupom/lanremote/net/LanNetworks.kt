package dev.rupom.lanremote.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/**
 * Local-network helpers.
 *
 * Local mode works without Cloudflare One. When the phone's Wi-Fi has no
 * internet access, Android keeps mobile data as the default network and LAN addresses become
 * unreachable for ordinary sockets and for the WebView. [start] watches for that situation
 * and binds this process to the Wi-Fi / Ethernet network while it lasts.
 */
object LanNetworks {

    private const val TAG = "LanNetworks"

    private var connectivity: ConnectivityManager? = null

    // Require an active VPN, a unique Mesh source and a route for the target.
    // The device key and desktop grant remain mandatory on top of this check.
    fun meshNetwork(endpoint: Endpoint): Network? {
        if (!endpoint.isMesh()) return null
        val manager = connectivity ?: return null
        val network = manager.activeNetwork ?: return null
        if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
        val links = manager.getLinkProperties(network) ?: return null
        if (links.linkAddresses.none { Endpoint(it.address.hostAddress.orEmpty(), endpoint.port).isMesh() }) return null
        val target = InetAddress.getByAddress(endpoint.host.split('.').map { it.toInt().toByte() }.toByteArray())
        val best = links.routes.filter { it.matches(target) }.maxByOrNull { it.destination.prefixLength } ?: return null
        if (android.os.Build.VERSION.SDK_INT >= 33 && best.type != android.net.RouteInfo.RTN_UNICAST) return null
        return network
    }

    private var started = false
    private var boundNetwork: Network? = null

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return
        connectivity = manager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = evaluate(manager)
            override fun onLost(network: Network) = evaluate(manager)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                evaluate(manager)
        }
        try {
            val lanRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            manager.registerNetworkCallback(lanRequest, callback)
            manager.registerDefaultNetworkCallback(callback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not watch network changes", e)
        }
        evaluate(manager)
    }

    /** Runs [create] while this process is not bound to a network, for sockets that serve all of them. */
    @Synchronized
    fun <T> unbound(context: Context, create: () -> T): T {
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val bound = manager?.boundNetworkForProcess ?: return create()
        manager.bindProcessToNetwork(null)
        try { return create() } finally { manager.bindProcessToNetwork(bound) }
    }

    @Synchronized
    private fun evaluate(manager: ConnectivityManager) {
        try {
            val activeCaps = manager.getNetworkCapabilities(manager.activeNetwork)
            val defaultReachesLan = activeCaps != null && (
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                )
            val target = if (defaultReachesLan) null else lanNetworks(manager).firstOrNull()
            if (target != boundNetwork) {
                manager.bindProcessToNetwork(target)
                boundNetwork = target
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update network binding", e)
        }
    }

    @Suppress("DEPRECATION") // allNetworks: a snapshot is all that is needed here.
    internal fun lanNetworks(manager: ConnectivityManager): List<Network> =
        manager.allNetworks.filter { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@filter false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && (
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                )
        }

    /**
     * Directed broadcast addresses (e.g. 192.168.1.255) of every active Wi-Fi / Ethernet
     * network, plus those of any other broadcast-capable interface (covers the case where
     * this device is itself the hotspot the PC is connected to).
     */
    fun broadcastAddresses(context: Context): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()

        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        if (manager != null) {
            try {
                for (network in lanNetworks(manager)) {
                    val link = manager.getLinkProperties(network) ?: continue
                    for (address in link.linkAddresses) {
                        val ipv4 = address.address as? Inet4Address ?: continue
                        directedBroadcast(ipv4, address.prefixLength)?.let(result::add)
                    }
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not read link properties", e)
            }
        }

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isPointToPoint) continue
                if (nif.name.startsWith("rmnet") || nif.name.startsWith("dummy")) continue
                for (address in nif.interfaceAddresses) {
                    val broadcast = address.broadcast as? Inet4Address ?: continue
                    if (!broadcast.isAnyLocalAddress) result.add(broadcast)
                }
            }
        } catch (e: SocketException) {
            Log.w(TAG, "Could not enumerate network interfaces", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not enumerate network interfaces", e)
        }
        return result.toList()
    }

    /** True if [literal] is a dotted-quad IPv4 address (no DNS lookup is performed). */
    fun isIpv4Literal(literal: String): Boolean {
        val parts = literal.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) && part.toInt() <= 255
        }
    }

    private fun directedBroadcast(address: Inet4Address, prefixLength: Int): InetAddress? {
        if (prefixLength !in 1..30) return null
        val bytes = address.address
        val ip = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val hostMask = (-1 shl (32 - prefixLength)).inv()
        val broadcast = ip or hostMask
        return InetAddress.getByAddress(
            byteArrayOf(
                (broadcast ushr 24).toByte(),
                (broadcast ushr 16).toByte(),
                (broadcast ushr 8).toByte(),
                broadcast.toByte(),
            ),
        )
    }
}
