package dev.rupom.lanremote.host

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class HostTest {
    private val fingerprint = "a=fingerprint:sha-256 " + List(32) { "AB" }.joinToString(":")
    private val sdp = "v=0\r\nm=video 9 test\r\n$fingerprint\r\na=candidate:test\r\nm=application 9 test\r\n$fingerprint\r\n"

    /** The viewer's half of the sign-in, written independently of [HostAuth]. */
    private class Viewer(password: String?, secret: String?, challenge: JSONObject) {
        private val root = if (secret != null) bytes(secret) else SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password!!.toCharArray(), bytes(challenge.getString("salt")), challenge.getInt("iterations"), 256)).encoded
        fun proof(message: String): String {
            val key = hmac(root, "Client Key")
            val mask = hmac(sha(key), message)
            return hex(ByteArray(32) { (key[it].toInt() xor mask[it].toInt()).toByte() })
        }
        fun expected(message: String, answer: String) = hex(hmac(hmac(root, "Server Key"), message + "\n" + hex(sha(answer.toByteArray()))))
        companion object {
            fun hmac(key: ByteArray, text: String) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.toByteArray()) }
            fun sha(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
            fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
            fun bytes(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
    }
    private class FakeHost : HostServer.Host {
        val password = HostAuth.forPassword("correct horse", 1000)
        val secret = HostAuth.random(32)
        var viewer: String? = null
        val offers = mutableListOf<Offer>()
        var secure = false
        val key: java.security.KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val authority = Certificates.authority("LanRemote test", key.public, System.currentTimeMillis(), ::sign)
        fun sign(data: ByteArray): ByteArray = java.security.Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(data); sign() }
        override fun route(local: Inet4Address) = Route(7, 8)
        override fun visited() = Unit
        override fun secured(local: Inet4Address) = secure
        override fun tls(local: Inet4Address) = key.let {
            HostTls.context(it, arrayOf(Certificates.server("phone", listOf("127.0.0.1", "10.1.2.3"), it.public, authority, System.currentTimeMillis(), ::sign), authority))
        }
        override fun certificate(): ByteArray = authority.encoded
        override fun hello(secure: Boolean): JSONObject = JSONObject().put("service", "lanremote").put("https", secure)
        override fun verifier(device: String?, secure: Boolean) = when (device) { null -> password; "known" -> HostAuth.forSecret(secret).takeIf { !secure }; else -> null }
        override fun viewer() = viewer
        override fun connect(offer: Offer): String { offers += offer; return "v=0 answer" }
    }
    private fun <T> serving(host: FakeHost = FakeHost(), patience: Int = 5000, tls: Boolean = false, block: (Int, FakeHost) -> T): T {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val files = listOf("/", "/app.js", "/setup.html", "/setup.js", "/app.css", "/icon.svg").associateWith { PageFile("text/html", (if (it == "/") "page" else it).toByteArray()) }
        return HostServer(port, files, host, patience, { _, _ -> tls }).use { assertTrue(it.listen(listOf(ip("127.0.0.1"))).isEmpty()); block(port, host) }
    }
    private fun ip(s: String) = java.net.InetAddress.getByName(s) as Inet4Address
    private fun page(address: String, port: Int) = URL("http://$address:$port/").readText()
    /** One request as a browser that trusts exactly this phone would send it. */
    private fun secureGet(port: Int, path: String, host: FakeHost): String {
        val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("phone", host.authority) }
        val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val context = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        return context.socketFactory.createSocket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
            String(s.getInputStream().readBytes())
        }
    }
    private fun post(port: Int, path: String, body: JSONObject, origin: String = "http://127.0.0.1:$port"): Pair<Int, JSONObject> {
        // HttpURLConnection silently drops the Origin header, so speak HTTP directly.
        Socket("127.0.0.1", port).use { s ->
            val data = body.toString().toByteArray()
            s.getOutputStream().write(("POST $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: $origin\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\n\r\n").toByteArray() + data)
            val reply = String(s.getInputStream().readBytes())
            return reply.substringAfter(' ').take(3).toInt() to JSONObject(reply.substringAfter("\r\n\r\n"))
        }
    }
    private val nonce = "0123456789abcdef0123456789abcdef"
    private fun signIn(port: Int, password: String? = null, device: String? = null, secret: String? = null, offer: String = sdp,
                       sent: String = offer, takeover: Boolean = false): Triple<Int, JSONObject, String> {
        val (status, challenge) = post(port, "/api/login", JSONObject().put("nonce", nonce).apply { if (device != null) put("device", device) })
        if (status != 200) return Triple(status, challenge, "")
        val message = "LanRemote-phone-v1\n$nonce\n${challenge.getString("nonce")}\n" + Viewer.hex(Viewer.sha(offer.toByteArray()))
        val viewer = Viewer(password, secret, challenge)
        val (code, reply) = post(port, "/api/connect", JSONObject().put("nonce", challenge.getString("nonce"))
            .put("proof", viewer.proof(message)).put("sdp", sent).put("takeover", takeover))
        return Triple(code, reply, if (code == 200) viewer.expected(message, reply.getString("sdp")) else "")
    }

    @Test fun passwordSignInProvesBothSides() = serving { port, host ->
        val (status, reply, expected) = signIn(port, "correct horse")
        assertEquals(200, status)
        assertEquals("The phone proves it knows the password too", expected, reply.getString("proof"))
        assertEquals(7L, host.offers.single().route.network)
        assertFalse(host.offers.single().secure)
        assertFalse("Addresses in the offer are never used", "candidate" in host.offers.single().sdp)
        assertNull(host.offers.single().device)
    }
    @Test fun wrongPasswordIsRefusedAndLimited() = serving { port, host ->
        repeat(5) { assertEquals(401, signIn(port, "wrong").first) }
        assertEquals("limited", signIn(port, "correct horse").second.getString("code"))
        assertTrue(host.offers.isEmpty())
    }
    @Test fun offerCannotBeSwappedInTransit() = serving { port, host ->
        assertEquals(401, signIn(port, "correct horse", sent = sdp.replace("AB", "CD")).first)
        assertTrue(host.offers.isEmpty())
    }
    @Test fun challengeWorksOnce() = serving { port, _ ->
        val (_, challenge) = post(port, "/api/login", JSONObject().put("nonce", nonce))
        val message = "LanRemote-phone-v1\n$nonce\n${challenge.getString("nonce")}\n" + Viewer.hex(Viewer.sha(sdp.toByteArray()))
        val body = JSONObject().put("nonce", challenge.getString("nonce")).put("proof", Viewer("correct horse", null, challenge).proof(message)).put("sdp", sdp)
        assertEquals(200, post(port, "/api/connect", body).first)
        assertEquals("expired", post(port, "/api/connect", body).second.getString("code"))
    }
    @Test fun rememberedComputerNeedsNoPassword() = serving { port, host ->
        assertEquals(200, signIn(port, device = "known", secret = host.secret).first)
        assertEquals("known", host.offers.single().device)
        assertEquals("forgotten", signIn(port, device = "removed", secret = host.secret).second.getString("code"))
        assertEquals("forgotten", signIn(port, device = "known", secret = HostAuth.random(32)).second.getString("code"))
    }
    @Test fun busyPhoneIsOnlyRevealedAfterSignIn() = serving { port, host ->
        host.viewer = "Office PC"
        assertFalse(signIn(port, "wrong").second.has("viewer"))
        val (status, reply) = signIn(port, "correct horse")
        assertEquals(409, status)
        assertEquals("Office PC", reply.getString("viewer"))
        assertEquals(200, signIn(port, "correct horse", takeover = true).first)
    }
    @Test fun aTabMayOnlyReplaceItsOwnSession() = serving { port, host ->
        fun connect(tab: String): Int {
            val (_, challenge) = post(port, "/api/login", JSONObject().put("nonce", nonce))
            val message = "LanRemote-phone-v1\n$nonce\n${challenge.getString("nonce")}\n" + Viewer.hex(Viewer.sha(sdp.toByteArray()))
            return post(port, "/api/connect", JSONObject().put("nonce", challenge.getString("nonce"))
                .put("proof", Viewer("correct horse", null, challenge).proof(message)).put("sdp", sdp).put("tab", tab)).first
        }
        assertEquals(200, connect("one"))
        host.viewer = "One"
        assertEquals(409, connect("two"))
        assertEquals(409, connect(""))
        assertEquals(200, connect("one"))
    }
    @Test fun hostileJsonDoesNotEndTheApp() = serving { port, _ ->
        var escaped: Throwable? = null
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> escaped = e }
        try {
            for (body in listOf("{\"nonce\":" + "[".repeat(95_000), "[".repeat(95_000), "{\"nonce\":" + "[".repeat(40_000) + "]".repeat(40_000) + "}")) Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write(("POST /api/login HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: http://127.0.0.1:$port\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body").toByteArray())
                runCatching { s.getInputStream().readBytes() }
            }
            assertEquals("page", URL("http://127.0.0.1:$port/").readText())
            assertNull(escaped)
        } finally { Thread.setDefaultUncaughtExceptionHandler(before) }
    }
    @Test fun weakPasswordsAreRefused() {
        for (weak in listOf("", "short1", "1234567890")) assertTrue(weak, HostConfig.tooWeak(weak))
        for (fine in listOf("correct horse", "p4ssword9")) assertFalse(fine, HostConfig.tooWeak(fine))
    }
    @Test fun foreignPagesAndNamesAreRefused() = serving { port, _ ->
        assertEquals(403, post(port, "/api/login", JSONObject().put("nonce", nonce), "http://evil.invalid").first)
        val named = URL("http://localhost:$port/").openConnection() as HttpURLConnection
        assertEquals("A rebound DNS name is not an address", 403, named.responseCode)
        assertEquals("page", URL("http://127.0.0.1:$port/").readText())
        val hello = URL("http://127.0.0.1:$port/api/hello").openConnection()
        assertEquals("lanremote", JSONObject(hello.getInputStream().readBytes().decodeToString()).getString("service"))
        assertTrue(hello.getHeaderField("Content-Security-Policy").contains("script-src 'self'"))
        assertEquals(400, post(port, "/api/login", JSONObject().put("nonce", "short")).first)
    }
    @Test fun httpsServesThePageToTrustingComputers() = serving(FakeHost().apply { secure = true }, tls = true) { port, host ->
        assertTrue(secureGet(port, "/", host).endsWith("page"))
        assertTrue(secureGet(port, "/api/hello", host).contains("\"https\":true"))
        assertTrue("Only for visitors without TLS", secureGet(port, "/setup.html", host).startsWith("HTTP/1.1 404"))
        assertThrows("Another phone's certificate is not accepted", java.io.IOException::class.java) { secureGet(port, "/", FakeHost()) }
        Unit
    }
    @Test fun withoutTlsAnHttpsAddressOnlyExplains() = serving(FakeHost().apply { secure = true }) { port, host ->
        fun get(path: String) = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection)
        assertEquals("/setup.html", get("/").inputStream.readBytes().decodeToString())
        assertArrayEquals(host.authority.encoded, get(HostServer.CERTIFICATE).inputStream.readBytes())
        assertEquals("The real page needs TLS", 404, get("/app.js").responseCode)
        assertEquals("https", post(port, "/api/login", JSONObject().put("nonce", nonce)).second.getString("code"))
        assertEquals("https", signIn(port, "correct horse").second.getString("code"))
        assertTrue(host.offers.isEmpty())
    }
    @Test fun httpAddressRefusesTlsAndHidesTheCertificate() {
        serving(tls = true) { port, host -> assertThrows(java.io.IOException::class.java) { secureGet(port, "/", host) } }
        serving { port, _ -> assertEquals(404, (URL("http://127.0.0.1:$port${HostServer.CERTIFICATE}").openConnection() as HttpURLConnection).responseCode) }
    }
    @Test fun certificatesAreLimitedToPrivateAddresses() {
        val host = FakeHost()
        val leaf = Certificates.server("phone", listOf("192.168.1.5", "100.96.0.7"), host.key.public, host.authority, System.currentTimeMillis(), host::sign)
        leaf.verify(host.authority.publicKey)
        host.authority.verify(host.authority.publicKey)
        assertEquals(listOf("192.168.1.5", "100.96.0.7"), leaf.subjectAlternativeNames.map { it[1] })
        assertEquals(0, host.authority.basicConstraints)
        assertEquals("A server certificate signs nothing", -1, leaf.basicConstraints)
        assertTrue("2.5.29.30" in host.authority.criticalExtensionOIDs)
        leaf.checkValidity(java.util.Date(System.currentTimeMillis() + Certificates.LIFETIME - 60_000))
        assertEquals(95, Certificates.fingerprint(leaf).length)
    }
    @Test fun meshAddressesAnswerOnlyMesh() {
        val mesh = Route(1, 32, mesh = true)
        val lan = Route(1, 24)
        assertTrue(mesh.admits(ip("100.96.0.2"), ip("100.111.255.1")))
        for (other in listOf("100.112.0.1", "100.95.0.1", "192.168.1.9", "8.8.8.8")) assertFalse(other, mesh.admits(ip("100.96.0.2"), ip(other)))
        assertTrue(lan.admits(ip("192.168.1.2"), ip("192.168.1.9")))
        assertFalse(lan.admits(ip("192.168.1.2"), ip("100.96.0.9")))
    }
    @Test fun switchesDecideWhichAddressesAreServed() {
        for (lan in listOf("192.168.1.2", "10.0.0.5", "172.20.1.1", "169.254.3.4")) {
            assertTrue(lan, Route.allowed(ip(lan), lan = true, mesh = false))
            assertFalse("Network access off closes $lan, also for the hotspot and tethering", Route.allowed(ip(lan), lan = false, mesh = true))
        }
        assertTrue(Route.allowed(ip("100.96.0.2"), lan = false, mesh = true))
        assertFalse("Mesh stays off unless it is on", Route.allowed(ip("100.96.0.2"), lan = true, mesh = false))
        for (never in listOf("100.64.0.1", "8.8.8.8", "127.0.0.1", "100.112.0.1")) assertFalse(never, Route.allowed(ip(never), lan = true, mesh = true))
    }
    @Test fun statusSaysWhoCanConnect() {
        assertEquals(HostConfig.Reach.NOBODY, HostConfig.Reach.of(lan = false, mesh = false, onNetwork = true, onMesh = true))
        assertEquals(HostConfig.Reach.NETWORK, HostConfig.Reach.of(lan = true, mesh = true, onNetwork = true, onMesh = true))
        assertEquals(HostConfig.Reach.MESH, HostConfig.Reach.of(lan = true, mesh = true, onNetwork = false, onMesh = true))
        assertEquals(HostConfig.Reach.MESH, HostConfig.Reach.of(lan = false, mesh = true, onNetwork = true, onMesh = true))
        assertEquals(HostConfig.Reach.WAITING_FOR_NETWORK, HostConfig.Reach.of(lan = true, mesh = true, onNetwork = false, onMesh = false))
        assertEquals(HostConfig.Reach.WAITING_FOR_MESH, HostConfig.Reach.of(lan = false, mesh = true, onNetwork = false, onMesh = false))
    }
    @Test fun aClosedServerOpensNothing() {
        val server = HostServer(java.net.ServerSocket(0).use { it.localPort }, emptyMap(), FakeHost())
        server.close()
        assertTrue(server.listen(listOf(ip("127.0.0.2"))).isEmpty())
        assertTrue(server.addresses.isEmpty())
    }
    @Test fun listenersFollowTheAddresses() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val files = mapOf("/" to PageFile("text/html", "page".toByteArray()))
        HostServer(port, files, FakeHost()).use { server ->
            assertTrue(server.listen(listOf(ip("127.0.0.1"), ip("127.0.0.2"))).isEmpty())
            assertEquals("page", page("127.0.0.1", port))
            assertEquals("Either listener answers", "page", page("127.0.0.2", port))
            // A request that is already under way when its address is switched off still gets its answer.
            Socket("127.0.0.1", port).use { open ->
                Thread.sleep(200)
                assertTrue(server.listen(listOf(ip("127.0.0.2"))).isEmpty())
                assertEquals(setOf(ip("127.0.0.2")), server.addresses)
                assertClosedSoon("127.0.0.1", port)
                open.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                assertTrue(String(open.getInputStream().readBytes()).endsWith("page"))
            }
            assertEquals("page", page("127.0.0.2", port))
            assertTrue(server.listen(listOf(ip("127.0.0.1"), ip("127.0.0.2"))).isEmpty())
            assertEquals("Back when the switch comes back", "page", page("127.0.0.1", port))
            server.listen(emptyList())
            for (address in listOf("127.0.0.1", "127.0.0.2")) assertClosedSoon(address, port)
        }
    }
    /** The port is closed, not refusing. Linux lets go of a listener a moment after close(), once its waiting thread wakes. */
    private fun assertClosedSoon(address: String, port: Int) {
        repeat(20) {
            try { Socket(address, port).close() } catch (_: java.net.ConnectException) { return }
            Thread.sleep(50)
        }
        throw AssertionError("$address:$port still accepts connections")
    }
    @Test fun slotsAreSharedByEveryListener() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        HostServer(port, emptyMap(), FakeHost(), patience = 4000).use { server ->
            server.listen(listOf(ip("127.0.0.1"), ip("127.0.0.2")))
            fun stall(from: String, to: String) = Socket().apply { bind(InetSocketAddress(from, 0)); connect(InetSocketAddress(to, port), 2000) }
            val stalled = List(6) { stall("127.0.0.3", "127.0.0.1") } + List(6) { stall("127.0.0.4", "127.0.0.2") } + List(4) { stall("127.0.0.5", "127.0.0.1") }
            Thread.sleep(500)
            val start = System.nanoTime()
            stall("127.0.0.6", "127.0.0.2").use { extra ->
                extra.soTimeout = 4000
                assertEquals("Sixteen in all, not sixteen per address", -1, extra.getInputStream().read())
            }
            assertTrue(System.nanoTime() - start < 2_000_000_000)
            stalled.forEach { it.close() }
        }
    }
    @Test fun offersWithTwoIdentitiesAreRefused() {
        assertTrue(Signal.clean(sdp).contains("m=video"))
        assertTrue(Signal.clean(sdp.replace("m=application", "m=audio 9 test\r\nm=application")).contains("m=audio"))
        assertThrows(IllegalArgumentException::class.java) { Signal.clean(sdp.replace("m=application", "m=audio 9 test\r\nm=audio 9 test\r\nm=application")) }
        assertThrows(IllegalArgumentException::class.java) { Signal.clean(sdp.replaceFirst("AB", "CD")) }
        assertThrows(IllegalArgumentException::class.java) { Signal.clean(sdp.replace("video", "audio")) }
    }
    @Test fun subnet() {
        val ip = byteArrayOf(10, 0, 0, 7)
        assertTrue(Signal.sameSubnet(ip, byteArrayOf(10, 0, 0, 10), 25))
        assertFalse(Signal.sameSubnet(ip, byteArrayOf(10, 0, 0, -10), 25))
        assertFalse(Signal.sameSubnet(ip, ip, 0))
    }
    @Test fun slowDeviceCannotBlockTheOwner() = serving(patience = 400) { port, _ ->
        val stalled = List(20) {
            Socket().apply { bind(InetSocketAddress("127.0.0.2", 0)); connect(InetSocketAddress("127.0.0.1", port), 2000) }
        }
        assertEquals("page", URL("http://127.0.0.1:$port/").readText())
        val start = System.nanoTime()
        stalled.forEach { it.soTimeout = 5000; assertEquals(-1, runCatching { it.getInputStream().read() }.getOrDefault(-1)) }
        assertTrue("Closed at the deadline", System.nanoTime() - start < 3_000_000_000)
        stalled.forEach { it.close() }
    }
    @Test fun challengesExpireAndAreBoundToTheAddress() {
        var now = 0L
        val gate = HostAuth.Gate { now }
        val a = gate.challenge(nonce, null, "10.0.0.2")!!
        assertNull(gate.take(a, "10.0.0.3"))
        val b = gate.challenge(nonce, null, "10.0.0.2")!!
        now = 60_001
        assertNull(gate.take(b, "10.0.0.2"))
        repeat(8) { assertNotNull(gate.challenge(nonce, null, "10.0.0.9")) }
        assertNull("One address cannot fill the table", gate.challenge(nonce, null, "10.0.0.9"))
        assertNotNull(gate.challenge(nonce, null, "10.0.0.2"))
    }

    private val sent = mutableListOf<String>()
    private val fingers = Fingers { action, ids, x, _ -> sent += "${action and 255}/${action shr 8} ${ids.joinToString(",")} ${x.joinToString(",") { it.toInt().toString() }}" }
    @Test fun fingersBecomeConsistentAndroidEvents() {
        fingers.down(8, 1f, 1f); fingers.down(9, 2f, 2f); fingers.down(8, 5f, 5f)
        fingers.move(9, 3f, 2f); fingers.move(9, 3f, 2f); fingers.move(4, 9f, 9f)
        fingers.up(8, 4f, 1f); fingers.up(8, 4f, 1f); fingers.up(9, 3f, 2f)
        assertEquals(listOf("0/0 8 1", "5/1 8,9 1,2", "2/0 8,9 1,3", "6/0 8,9 4,3", "1/0 9 3"), sent)
    }
    @Test fun releaseLiftsEveryFinger() {
        for (id in 0..11) fingers.down(id, id.toFloat(), 0f)
        sent.clear()
        fingers.release(); fingers.release()
        assertEquals(10, sent.size)
        assertEquals("1/0 0 0", sent.last())
    }

    @Test fun adbKeyHasAndroidsLayout() {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        val raw = Base64.getDecoder().decode(encode(key))
        assertEquals(524, raw.size)
        fun number(from: Int, size: Int) = java.math.BigInteger(1, raw.copyOfRange(from, from + size).reversedArray())
        assertEquals(64, number(0, 4).toInt())
        assertEquals(key.modulus, number(8, 256))
        assertEquals(java.math.BigInteger.ONE.shiftLeft(4096).mod(key.modulus), number(264, 256))
        assertEquals(key.publicExponent, number(520, 4))
        val word = java.math.BigInteger.ONE.shiftLeft(32)
        assertEquals("n0inv * n = -1 mod 2^32", word.dec(), number(4, 4).multiply(key.modulus).mod(word))
    }
}
