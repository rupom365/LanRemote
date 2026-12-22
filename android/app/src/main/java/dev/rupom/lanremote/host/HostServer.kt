package dev.rupom.lanremote.host

import dev.rupom.lanremote.net.Endpoint
import dev.rupom.lanremote.net.isLocal
import dev.rupom.lanremote.net.isMesh
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

internal object Signal {
    private val fingerprint = Regex("a=fingerprint:sha-256 (?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}")

    /** Accepts a video, an optional sound and a data section with a single identity, and drops every address in it. */
    fun clean(sdp: String): String {
        val lines = sdp.lineSequence().filter { it.isNotEmpty() }.toList()
        require(lines.firstOrNull() == "v=0" && lines.size <= 500)
        require(lines.filter { it.startsWith("m=") }.map { it.substringBefore(' ') } in listOf(listOf("m=video", "m=application"), listOf("m=video", "m=audio", "m=application")))
        val keys = lines.filter { it.startsWith("a=fingerprint:") }
        require(keys.isNotEmpty() && keys.all(fingerprint::matches) && keys.map { it.uppercase() }.distinct().size == 1)
        // Let the browser initiate ICE to the phone. Never dial addresses supplied in an offer.
        return lines.filterNot {
            it.startsWith("a=candidate:") || it.startsWith("a=end-of-candidates") || it.startsWith("a=remote-candidates:")
        }.joinToString("\r\n", postfix = "\r\n")
    }

    fun sameSubnet(local: ByteArray, peer: ByteArray, prefix: Int): Boolean {
        if (prefix !in 1..32 || local.size != 4 || peer.size != 4) return false
        return (0 until prefix).all { bit ->
            val mask = 128 shr (bit % 8)
            (local[bit / 8].toInt() xor peer[bit / 8].toInt()) and mask == 0
        }
    }
}

/** How this phone reaches one local address: Android's network handle (0 for its own hotspot) and prefix length. */
internal class Route(val network: Long, val prefix: Int, val mesh: Boolean = false) {
    /** Local addresses answer their own subnet. A Mesh address answers other Mesh addresses. */
    fun admits(local: Inet4Address, peer: InetAddress) = peer is Inet4Address &&
        if (mesh) isMesh(peer) else Signal.sameSubnet(local.address, peer.address, prefix)
    companion object {
        fun isMesh(address: InetAddress) = Endpoint(address.hostAddress.orEmpty(), 7575).isMesh()
        /**
         * Whether the owner's switches let this phone serve a local address at all, before Android is asked which
         * network owns it. Mesh addresses follow [mesh]. Private ones, including the hotspot and tethering, follow [lan].
         */
        fun allowed(local: InetAddress, lan: Boolean, mesh: Boolean) =
            if (isMesh(local)) mesh else lan && Endpoint(local.hostAddress.orEmpty(), 7575).isLocal()
    }
}
internal class Offer(val peer: String, val local: String, val route: Route, val secure: Boolean, val sdp: String, val device: String?,
    /** Identifies the password or key that was proven. */
    val stored: String)
internal class PageFile(val type: String, val body: ByteArray)

/**
 * Serves the viewer page and the sign-in. It listens only at the addresses it is given, one socket each, so a
 * route that is switched off has no open port. It still answers only devices in the same local subnet.
 */
internal class HostServer(
    val port: Int, private val files: Map<String, PageFile>, private val host: Host, private val patience: Int = 5000,
    /** Tells without reading it whether a connection starts with TLS. */
    private val greeting: (Socket, Int) -> Boolean = { _, _ -> false },
    /** Runs the making of listening sockets, so they can be kept free of the network the app is bound to. */
    private val unbound: (() -> Unit) -> Unit = { it() }
) : Closeable {
    interface Host {
        fun route(local: Inet4Address): Route?
        /** A device on the network is asking for something. Called before anything else, so a sleeping phone stays up to answer. */
        fun visited()
        /** Whether this address speaks HTTPS, and only HTTPS. */
        fun secured(local: Inet4Address): Boolean
        fun tls(local: Inet4Address): SSLContext
        /** The public certificate for computers that do not trust this phone yet. */
        fun certificate(): ByteArray
        fun hello(secure: Boolean): JSONObject
        /** [secure] when the viewer uses HTTPS. A key that was handed out over HTTP does not count there. */
        fun verifier(device: String?, secure: Boolean): HostAuth.Verifier?
        /** Name of the current viewer, or null when the phone is free. */
        fun viewer(): String?
        /** Starts a session and returns the SDP answer. Blocks. */
        fun connect(offer: Offer): String?
    }
    private class Refusal(val status: String, val code: String, message: String) : Exception(message)

    private val listeners = HashMap<InetAddress, ServerSocket>()
    private var closed = false
    /** Shared by every listener, so more addresses do not mean more connections. */
    private val slots = Semaphore(16)
    private val watchdog = ScheduledThreadPoolExecutor(1) { Thread(it, "phone-watchdog").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    private val peers = ConcurrentHashMap<InetAddress, Int>()
    private val gate = HostAuth.Gate { System.nanoTime() / 1_000_000 }
    /** Random id of the browser tab that has the phone. It may replace its own session, for example after a dropout. */
    @Volatile private var owner = ""

    /**
     * Listens at exactly these addresses: it opens the port where it is missing and closes it where the address is gone.
     * Connections that were already accepted stay. Returns the addresses where the port could not be opened.
     */
    @Synchronized fun listen(addresses: Collection<InetAddress>): List<InetAddress> {
        if (closed) return emptyList()
        val wanted = addresses.toSet()
        for (gone in listeners.keys.filter { it !in wanted }) listeners.remove(gone)?.let { runCatching { it.close() } }
        val missing = wanted.filter { it !in listeners }
        val failed = mutableListOf<InetAddress>()
        if (missing.isNotEmpty()) unbound { for (address in missing) open(address)?.let { listeners[address] = it } ?: failed.add(address) }
        return failed
    }
    /** The addresses with an open port. */
    @get:Synchronized val addresses: Set<InetAddress> get() = listeners.keys.toSet()

    private fun open(address: InetAddress): ServerSocket? {
        val listener = ServerSocket()
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(address, port), 32)
        } catch (_: java.io.IOException) {
            runCatching { listener.close() }
            return null
        }
        accept(listener)
        return listener
    }

    private fun accept(listener: ServerSocket) = thread(name = "phone-host", isDaemon = true) {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (_: Exception) { if (listener.isClosed) break else continue }
            val peer = socket.inetAddress
            // One device may not use up every slot and keep the owner out.
            if ((peers[peer] ?: 0) >= 6 || !slots.tryAcquire()) { runCatching { socket.close() }; continue }
            peers.merge(peer, 1, Int::plus)
            thread(isDaemon = true) {
                try { socket.use(::handle) }
                catch (_: Exception) { /* malformed, refused or interrupted request */ }
                catch (_: StackOverflowError) { /* absurdly nested JSON must not end the app */ }
                finally {
                    peers.computeIfPresent(peer) { _, n -> if (n > 1) n - 1 else null }
                    slots.release()
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        val local = socket.localAddress as? Inet4Address ?: return
        val route = host.route(local) ?: return
        if (!route.admits(local, socket.inetAddress)) return
        host.visited()
        val secured = host.secured(local)
        val tls = greeting(socket, patience)
        if (!tls) return answer(socket, local, route, secured, tls = false)
        if (!secured) return
        val inner = host.tls(local).socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, false) as SSLSocket
        // Each read has a limit, but a handshake can be drawn out over many. This ends it for good.
        val limit = watchdog.schedule({ runCatching { socket.close() } }, patience * 2L, TimeUnit.MILLISECONDS)
        try {
            inner.useClientMode = false
            inner.soTimeout = patience
            inner.startHandshake()
            limit.cancel(false)
            answer(inner, local, route, secured, tls = true)
            inner.close()
        } finally { limit.cancel(false) }
    }

    private fun answer(socket: Socket, local: Inet4Address, route: Route, secured: Boolean, tls: Boolean) {
        val scheme = if (tls) "https" else "http"
        val authority = local.hostAddress + if (port == (if (tls) 443 else 80)) "" else ":$port"
        val input = Deadline(socket, patience).buffered()
        fun reply(status: String, type: String, body: ByteArray) {
            val headers = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; " +
                "connect-src 'self'${if (secured && !tls) " https://$authority" else ""}; media-src blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'\r\n" +
                "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray()); write(body); flush() }
        }
        fun reply(body: JSONObject, status: String = "200 OK") = reply(status, "application/json", body.toString().toByteArray())

        val line = readLine(input).split(' ')
        require(line.size == 3 && line[2].startsWith("HTTP/1."))
        val headers = HashMap<String, String>()
        var budget = 16384
        while (true) {
            val h = readLine(input)
            if (h.isEmpty()) break
            budget -= h.length
            require(budget > 0 && headers.size < 64 && ':' in h)
            require(headers.put(h.substringBefore(':').lowercase(), h.substringAfter(':').trim()) == null)
        }
        try {
            // An exact address defeats DNS rebinding. Names are not accepted.
            if (headers["host"] != authority || "transfer-encoding" in headers)
                throw Refusal("403 Forbidden", "address", "Open the address shown on the phone.")
            if (line[0] == "GET") {
                if (line[1] == "/api/hello") return reply(host.hello(secured))
                val path = line[1].substringBefore('?')
                if (path == CERTIFICATE && secured) return reply("200 OK", "application/x-x509-ca-cert", host.certificate())
                // Without encryption this address only explains how to get it. Nobody can sign in here.
                val file = (if (secured && !tls) SETUP[path] else path.takeIf { it !in SETUP.values || it in SETUP })?.let(files::get) ?: throw Refusal("404 Not Found", "missing", "Not found.")
                return reply("200 OK", file.type, file.body)
            }
            if (secured && !tls) throw Refusal("403 Forbidden", "https", "This phone needs HTTPS. Open the address again.")
            if (line[0] != "POST" || headers["origin"] != "$scheme://$authority" || headers["content-type"] != "application/json")
                throw Refusal("403 Forbidden", "origin", "Open this action from LanRemote.")
            val length = headers["content-length"]?.toIntOrNull()?.takeIf { it in 2..MAX_BODY }
                ?: throw Refusal("413 Content Too Large", "size", "Invalid request.")
            val body = JSONObject(String(ByteArray(length).also { DataInputStream(input).readFully(it) }, Charsets.UTF_8))
            val peer = checkNotNull(socket.inetAddress.hostAddress)
            when (line[1]) {
                "/api/login" -> reply(login(peer, tls, body))
                "/api/connect" -> reply(connect(peer, checkNotNull(local.hostAddress), route, tls, body))
                else -> throw Refusal("404 Not Found", "missing", "Not found.")
            }
        } catch (e: Refusal) {
            val body = JSONObject().put("error", e.message).put("code", e.code)
            if (e.code == "busy") body.put("viewer", host.viewer())
            reply(body, e.status)
        } catch (_: JSONException) {
            reply(JSONObject().put("error", "Invalid request.").put("code", "invalid"), "400 Bad Request")
        }
    }

    private fun limited() = Refusal("429 Too Many Requests", "limited", "Too many failed attempts. Try again in a minute.")

    private fun login(peer: String, secure: Boolean, body: JSONObject): JSONObject {
        if (gate.limited(peer)) throw limited()
        val device = body.optString("device").takeIf { it.isNotEmpty() }
        val nonce = body.getString("nonce")
        if (!NONCE.matches(nonce)) throw JSONException("nonce")
        val verifier = host.verifier(device, secure) ?: throw if (device != null)
            Refusal("401 Unauthorized", "forgotten", "Enter the password to connect.")
            else Refusal("403 Forbidden", "password-not-set", "Set a password in LanRemote on the phone first.")
        val phoneNonce = gate.challenge(nonce, device, peer) ?: throw limited()
        return JSONObject().put("nonce", phoneNonce).put("salt", verifier.salt).put("iterations", verifier.iterations)
    }

    private fun connect(peer: String, local: String, route: Route, secure: Boolean, body: JSONObject): JSONObject {
        if (gate.limited(peer)) throw limited()
        val nonce = body.getString("nonce")
        val sdp = body.getString("sdp")
        val challenge = gate.take(nonce, peer) ?: throw Refusal("401 Unauthorized", "expired", "That took too long. Please try again.")
        val verifier = host.verifier(challenge.device, secure)
        val message = HostAuth.message(challenge.viewerNonce, nonce, sdp)
        if (verifier == null || !HostAuth.accepts(verifier, message, body.getString("proof"))) {
            gate.failed(peer)
            throw if (challenge.device == null) Refusal("401 Unauthorized", "password", "Incorrect password.")
                else Refusal("401 Unauthorized", "forgotten", "Enter the password to connect.")
        }
        gate.succeeded(peer)
        val tab = body.optString("tab").take(64)
        if (host.viewer() != null && !body.optBoolean("takeover") && (tab.isEmpty() || tab != owner))
            throw Refusal("409 Conflict", "busy", "Another computer is using this phone.")
        val offer = try { Signal.clean(sdp) } catch (_: IllegalArgumentException) { throw JSONException("sdp") }
        val answer = host.connect(Offer(peer, local, route, secure, offer, challenge.device, verifier.stored))
            ?: throw Refusal("503 Service Unavailable", "failed", "The phone could not start. This browser must support H.264 video.")
        owner = tab
        return JSONObject().put("sdp", answer).put("proof", HostAuth.answerProof(verifier, message, answer))
    }

    /** Limits the whole request. A timeout for each read lets a slow sender stay connected forever. */
    private class Deadline(private val socket: Socket, millis: Int) : InputStream() {
        private val input = socket.getInputStream()
        private val end = System.nanoTime() + millis * 1_000_000L
        private fun arm() {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) throw SocketTimeoutException()
            socket.soTimeout = left.toInt()
        }
        override fun read(): Int { arm(); return input.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { arm(); return input.read(b, off, len) }
    }

    private fun readLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 4096) {
            val b = input.read()
            if (b == 13) {
                require(input.read() == 10)
                return out.toString("US-ASCII")
            }
            require(b in 32..126)
            out.write(b)
        }
        error("Header too long")
    }
    @Synchronized override fun close() {
        closed = true
        for (listener in listeners.values) runCatching { listener.close() }
        listeners.clear()
        watchdog.shutdownNow()
    }

    companion object {
        const val CERTIFICATE = "/lanremote-ca.crt"
        /** What an address that requires HTTPS still serves without it. */
        private val SETUP = mapOf("/" to "/setup.html", "/setup.js" to "/setup.js", "/app.css" to "/app.css", "/icon.svg" to "/icon.svg")
        private const val MAX_BODY = 96 * 1024
        private val NONCE = Regex("[0-9a-f]{32}")
    }
}

/** Answers LanRemote's LAN discovery, so the app and other tools can find this phone without typing an address. */
internal class Beacon(private val host: HostServer.Host) : Closeable {
    private val socket = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(47575)) }
    fun start() = thread(name = "phone-beacon", isDaemon = true) {
        val packet = DatagramPacket(ByteArray(256), 256)
        while (!socket.isClosed) try {
            packet.length = 256
            socket.receive(packet)
            if (!String(packet.data, 0, packet.length, Charsets.US_ASCII).startsWith("LANREMOTE_DISCOVER")) continue
            val own = reachable(packet.address) ?: continue
            val reply = host.hello(host.secured(own)).toString().toByteArray()
            socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
        } catch (_: Exception) { if (socket.isClosed) break }
    }
    /** The local address on which [HostServer] answers this device. Discovery does not extend to Mesh. */
    private fun reachable(peer: InetAddress) = NetworkInterface.getNetworkInterfaces().asSequence()
        .flatMap { it.inetAddresses.asSequence() }.filterIsInstance<Inet4Address>()
        .firstOrNull { own -> host.route(own)?.let { !it.mesh && it.admits(own, peer) } == true }
    override fun close() = socket.close()
}
