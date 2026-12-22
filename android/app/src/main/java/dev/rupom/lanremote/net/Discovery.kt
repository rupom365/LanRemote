package dev.rupom.lanremote.net

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import dev.rupom.lanremote.data.Computer
import dev.rupom.lanremote.data.optStringOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/** A LanRemote host that answered a discovery probe. */
data class DiscoveredHost(
    val name: String,
    val host: String,
    val port: Int,
    val version: String?,
    val deviceType: String?,
    val passwordRequired: Boolean,
    val https: Boolean = false,
) {
    val endpoint: Endpoint get() = Endpoint(host, port, https)
    val displayName: String get() = name.ifBlank { host }
    val isLaptop: Boolean get() = deviceType.equals("laptop", ignoreCase = true)
}

/**
 * LAN discovery: broadcasts `LANREMOTE_DISCOVER 1` to UDP port 47575 and collects the JSON
 * replies. The host's address is the source address of its reply datagram.
 */
object Discovery {

    private const val TAG = "Discovery"
    private const val PORT = 47575
    private const val PROBE = "LANREMOTE_DISCOVER 1"
    private const val PROBE_COUNT = 3
    private const val PROBE_INTERVAL_MS = 300L
    private const val LISTEN_MS = 2000L
    private const val RECEIVE_SLICE_MS = 100

    /**
     * Emits each distinct host (by ip:port) as soon as it answers. The flow completes about
     * two seconds after the first probe; collecting it never blocks the caller's thread.
     */
    fun discover(context: Context): Flow<DiscoveredHost> = flow {
        val appContext = context.applicationContext
        val multicastLock = try {
            appContext.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("lanremote-discovery")
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Multicast lock unavailable", e)
            null
        }

        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = RECEIVE_SLICE_MS

                val targets = LinkedHashSet<InetAddress>()
                targets += InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))
                targets += LanNetworks.broadcastAddresses(appContext)

                val probe = PROBE.toByteArray(Charsets.US_ASCII)
                val buffer = ByteArray(2048)
                val seen = HashSet<String>()
                val start = System.nanoTime()
                var probesSent = 0

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val elapsedMs = (System.nanoTime() - start) / 1_000_000
                    if (elapsedMs >= LISTEN_MS) break

                    if (probesSent < PROBE_COUNT && elapsedMs >= probesSent * PROBE_INTERVAL_MS) {
                        for (target in targets) {
                            try {
                                socket.send(DatagramPacket(probe, probe.size, target, PORT))
                            } catch (_: IOException) {
                                // e.g. no route for the limited broadcast; other targets may work.
                            } catch (_: SecurityException) {
                                // Network access restricted for this app.
                            }
                        }
                        probesSent++
                    }

                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val host = parseReply(packet) ?: continue
                    if (seen.add("${host.host}:${host.port}")) emit(host)
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Discovery failed", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "Discovery not permitted", e)
        } finally {
            try {
                if (multicastLock?.isHeld == true) multicastLock.release()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not release multicast lock", e)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun parseReply(packet: DatagramPacket): DiscoveredHost? {
        val address = packet.address?.hostAddress?.substringBefore('%') ?: return null
        return try {
            val json = JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8))
            if (json.optString("service") != "lanremote") return null
            // This phone answers too when it is a host itself.
            if (java.net.NetworkInterface.getByInetAddress(packet.address) != null) return null
            val port = json.optInt("port", Computer.DEFAULT_PORT)
            if (port !in 1..65535) return null
            DiscoveredHost(
                name = json.optString("name").trim(),
                host = address,
                port = port,
                version = json.optStringOrNull("version"),
                deviceType = json.optStringOrNull("deviceType"),
                https = json.optBoolean("https"),
                passwordRequired = json.optBoolean("passwordRequired", false),
            )
        } catch (_: JSONException) {
            null
        } catch (_: IOException) {
            null
        }
    }
}
