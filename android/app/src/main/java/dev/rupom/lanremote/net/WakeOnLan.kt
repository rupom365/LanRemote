package dev.rupom.lanremote.net

import android.content.Context
import dev.rupom.lanremote.data.Computer
import dev.rupom.lanremote.data.MacAddress
import dev.rupom.lanremote.data.WakeTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** Wake-on-LAN: sends the standard magic packet (6 x 0xFF + 16 x MAC) over UDP port 9. */
object WakeOnLan {

    const val WAIT_SECONDS = 45

    private const val PORT = 9
    private const val REPEAT = 3
    private const val REPEAT_GAP_MS = 120L
    private const val RESEND_INTERVAL_MS = 6000L
    private const val RESEND_UNTIL_MS = 20000L
    private const val PROBE_INTERVAL_MS = 2000L
    private const val PROBE_TIMEOUT_MS = 1500

    /**
     * Sends magic packets for every entry of [targets] to its saved broadcast address, to the
     * limited broadcast address and to the broadcast address of each active local network.
     *
     * @return true if at least one datagram was handed to the network stack.
     */
    suspend fun send(context: Context, targets: List<WakeTarget>): Boolean =
        withContext(Dispatchers.IO) {
            var sent = false
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val limited = InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))
                    val localBroadcasts = LanNetworks.broadcastAddresses(context)
                    repeat(REPEAT) { round ->
                        if (round > 0) delay(REPEAT_GAP_MS)
                        for (target in targets) {
                            val mac = MacAddress.toBytes(target.mac) ?: continue
                            val packet = magicPacket(mac)
                            val destinations = LinkedHashSet<InetAddress>()
                            target.broadcast
                                ?.takeIf(LanNetworks::isIpv4Literal)
                                ?.let { destinations += InetAddress.getByName(it) }
                            destinations += limited
                            destinations += localBroadcasts
                            for (destination in destinations) {
                                try {
                                    socket.send(
                                        DatagramPacket(packet, packet.size, destination, PORT),
                                    )
                                    sent = true
                                } catch (_: IOException) {
                                    // No route for this destination; the others may work.
                                } catch (_: SecurityException) {
                                    // Network access restricted for this app.
                                }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Could not open a socket: reported through the return value.
            } catch (_: SecurityException) {
                // Network access restricted for this app.
            }
            sent
        }

    internal fun magicPacket(mac: ByteArray): ByteArray {
        require(mac.size == 6)
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (i in 0 until 16) System.arraycopy(mac, 0, packet, 6 + i * 6, 6)
        return packet
    }

    /**
     * Wakes [computer] and waits until it answers `/api/hello`.
     *
     * @param onProgress called on the caller's context about once per second with the
     *   elapsed and total seconds.
     * @return true once the host answers, false if [timeoutSeconds] passed without a reply.
     */
    suspend fun wakeAndWait(
        context: Context,
        computer: Computer,
        timeoutSeconds: Int = WAIT_SECONDS,
        onProgress: (elapsed: Int, total: Int) -> Unit,
    ): Boolean {
        val appContext = context.applicationContext
        val endpoint = computer.endpoint
        val start = System.nanoTime()
        var lastPacketAt = -1L
        var lastProbeAt = -1L
        while (true) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val elapsed = (elapsedMs / 1000).toInt()
            if (elapsed >= timeoutSeconds) return false
            onProgress(elapsed, timeoutSeconds)

            // Repeat the magic packet a few times: sleeping NICs occasionally miss one.
            val resendDue = elapsedMs - lastPacketAt >= RESEND_INTERVAL_MS &&
                elapsedMs < RESEND_UNTIL_MS
            if (lastPacketAt < 0 || resendDue) {
                send(appContext, computer.wakeTargets)
                lastPacketAt = elapsedMs
            }
            if (lastProbeAt < 0 || elapsedMs - lastProbeAt >= PROBE_INTERVAL_MS) {
                lastProbeAt = elapsedMs
                if (HostApi.hello(endpoint, PROBE_TIMEOUT_MS) is HelloResult.Ok) return true
            }
            val intoSecond = ((System.nanoTime() - start) / 1_000_000) % 1000
            delay(1000 - intoSecond)
        }
    }
}
