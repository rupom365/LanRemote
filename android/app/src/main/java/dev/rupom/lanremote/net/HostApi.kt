package dev.rupom.lanremote.net

import dev.rupom.lanremote.data.MacAddress
import dev.rupom.lanremote.data.optStringOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/** One network adapter of the host, from the `lan` array of `/api/hello`. */
data class LanInterface(
    val mac: String,
    val ip: String?,
    val broadcast: String?,
    val subnet: String?,
)

data class HelloInfo(
    val name: String,
    val version: String?,
    val platform: String?,
    val deviceType: String?,
    val passwordRequired: Boolean,
    val passwordSet: Boolean,
    val authenticated: Boolean,
    val lan: List<LanInterface>,
    val deviceTrust: Boolean = false,
    val meshPassword: Boolean = false,
)

sealed interface HelloResult {
    data class Ok(val info: HelloInfo, val secure: Boolean = false) : HelloResult
    data object CertificateError : HelloResult
    data object TlsError : HelloResult
    data object Denied : HelloResult

    /** Nothing answered at that address (timeout, refused, DNS failure, no route). */
    data object Unreachable : HelloResult

    /** Something answered, but it is not a LanRemote host. */
    data object NotLanRemote : HelloResult
}

sealed interface AuthResult {
    /** Login accepted; [setCookies] holds the raw `Set-Cookie` header values. */
    data class Ok(val setCookies: List<String>) : AuthResult

    data class Rejected(val reason: Reason, val message: String?) : AuthResult

    data object Unreachable : AuthResult

    enum class Reason { WRONG_PASSWORD, RATE_LIMITED, PASSWORD_NOT_SET, OTHER }
}

/**
 * Minimal client for the LanRemote host HTTP API. Uses [HttpURLConnection] directly; every
 * call runs on [Dispatchers.IO], is bounded by timeouts and closes its socket when the
 * calling coroutine is cancelled.
 */
object HostApi {

    private const val MAX_BODY_BYTES = 64 * 1024
    private const val AUTH_TIMEOUT_MS = 6000

    // Only probe the same address without credentials. Certificate errors are terminal.
    suspend fun probe(endpoint: Endpoint, timeoutMs: Int): HelloResult =
        probeAddress(endpoint) { hello(it, timeoutMs) }

    internal suspend fun probeAddress(endpoint: Endpoint, check: suspend (Endpoint) -> HelloResult): HelloResult {
        val first = check(endpoint)
        if (endpoint.https) {
            // A host switched to HTTP may reject ClientHello with a reset or a protocol error.
            if (first != HelloResult.TlsError && first != HelloResult.Unreachable) return first
            val plain = check(endpoint.copy(https = false))
            return if (plain is HelloResult.Ok && !plain.secure) plain else first
        }
        if (first is HelloResult.Ok || first == HelloResult.Denied) return first
        val tls = check(endpoint.copy(https = true))
        return if (tls == HelloResult.Unreachable) first else tls
    }

    /** `GET /api/hello`. Pass the WebView [cookie] header to learn `authenticated` and `lan`. */
    suspend fun hello(endpoint: Endpoint, timeoutMs: Int, cookie: String? = null): HelloResult =
        withContext(Dispatchers.IO) {
            try {
                val connection = open(endpoint, "/api/hello", timeoutMs)
                connection.closingOnCancel {
                    connection.requestMethod = "GET"
                    if (!cookie.isNullOrBlank()) connection.setRequestProperty("Cookie", cookie)
                    if (connection.responseCode == HttpURLConnection.HTTP_FORBIDDEN) {
                        HelloResult.Denied
                    } else if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        HelloResult.NotLanRemote
                    } else {
                        parseHello(connection.inputStream.readLimited(), endpoint.https)
                    }
                }
            } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
                HelloResult.CertificateError
            } catch (e: javax.net.ssl.SSLException) {
                if (generateSequence<Throwable>(e) { it.cause }.take(12).any {
                    it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException
                }) HelloResult.CertificateError else HelloResult.TlsError
            } catch (_: IOException) {
                HelloResult.Unreachable
            } catch (_: IllegalArgumentException) {
                HelloResult.Unreachable
            } catch (_: SecurityException) {
                HelloResult.Unreachable
            }
        }

    /** `POST /api/auth`. On success the caller must install the cookies into the WebView. */
    suspend fun auth(endpoint: Endpoint, password: String, remember: Boolean): AuthResult =
        withContext(Dispatchers.IO) {
            try {
                val connection = open(endpoint, "/api/auth", AUTH_TIMEOUT_MS)
                connection.closingOnCancel {
                    val payload = JSONObject()
                        .put("password", password)
                        .put("remember", remember)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    // The host rejects the login unless Origin matches the scheme and Host header.
                    connection.setRequestProperty("Origin", endpoint.origin)
                    connection.outputStream.use { it.write(payload) }

                    val code = connection.responseCode
                    val stream =
                        if (code in 200..299) connection.inputStream else connection.errorStream
                    val json = try {
                        JSONObject(stream?.readLimited().orEmpty())
                    } catch (_: JSONException) {
                        null
                    }
                    val message = json?.optStringOrNull("error")
                    when {
                        code == HttpURLConnection.HTTP_OK && json?.optBoolean("ok", false) == true ->
                            AuthResult.Ok(connection.setCookieHeaders())

                        code == HttpURLConnection.HTTP_UNAUTHORIZED ->
                            AuthResult.Rejected(AuthResult.Reason.WRONG_PASSWORD, message)

                        code == 429 ->
                            AuthResult.Rejected(AuthResult.Reason.RATE_LIMITED, message)

                        code == HttpURLConnection.HTTP_FORBIDDEN &&
                            json?.optString("code") == "password-not-set" ->
                            AuthResult.Rejected(AuthResult.Reason.PASSWORD_NOT_SET, message)

                        else ->
                            AuthResult.Rejected(AuthResult.Reason.OTHER, message ?: "HTTP $code")
                    }
                }
            } catch (_: IOException) {
                AuthResult.Unreachable
            } catch (_: IllegalArgumentException) {
                AuthResult.Unreachable
            } catch (_: SecurityException) {
                AuthResult.Unreachable
            }
        }

    data class TrustResult(val code: String, val cookies: List<String>)

    suspend fun trust(endpoint: Endpoint, id: String, pair: Boolean): TrustResult? =
        withContext(Dispatchers.IO) {
            try {
                val identity = DeviceIdentity.get(id, pair) ?: return@withContext null
                suspend fun send(action: String, payload: JSONObject): Pair<JSONObject, List<String>> {
                    val connection = open(endpoint, "/api/trust", AUTH_TIMEOUT_MS)
                    return connection.closingOnCancel {
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Origin", endpoint.origin)
                        connection.setRequestProperty("Content-Type", "application/json")
                        payload.put("action", action).put("key", identity.key).put("pair", pair)
                        connection.outputStream.use { it.write(payload.toString().toByteArray()) }
                        if (connection.responseCode != 200) throw IOException("Device not approved")
                        JSONObject(connection.inputStream.readLimited()) to connection.setCookieHeaders()
                    }
                }
                val nonce = send("challenge", JSONObject()).first.getString("nonce")
                val (result, cookies) = send("prove", JSONObject().put("nonce", nonce)
                    .put("signature", identity.sign(pair, nonce, endpoint.isMesh())).put("name", android.os.Build.MODEL))
                if (pair) check(result.getBoolean("pending"))
                else check(result.getBoolean("ok") && cookies.any { it.startsWith("tr_direct=") })
                TrustResult(identity.code, cookies)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    private fun open(endpoint: Endpoint, path: String, timeoutMs: Int): HttpURLConnection {
        // NO_PROXY: LAN hosts must always be contacted directly, never through a proxy.
        val url = URL(endpoint.url(path))
        val connection = if (endpoint.isMesh()) {
            if (path !in setOf("/api/trust", "/api/hello", "/api/auth")) throw IOException("Unexpected Mesh path")
            val vpn = LanNetworks.meshNetwork(endpoint) ?: throw IOException("Mesh VPN unavailable")
            vpn.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        } else {
            url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        }
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.useCaches = false
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        return connection
    }

    /**
     * Runs the blocking [block] and makes sure the socket is closed afterwards. If the calling
     * coroutine is cancelled mid-request, the connection is torn down from another thread so
     * the blocked I/O call returns promptly instead of waiting for its timeout.
     */
    private suspend fun <T> HttpURLConnection.closingOnCancel(block: () -> T): T = coroutineScope {
        val watcher = launch(Dispatchers.IO) {
            try {
                awaitCancellation()
            } finally {
                disconnect()
            }
        }
        try {
            block()
        } finally {
            watcher.cancel()
        }
    }

    private fun HttpURLConnection.setCookieHeaders(): List<String> =
        headerFields.orEmpty()
            .filterKeys { it != null && it.equals("Set-Cookie", ignoreCase = true) }
            .values
            .flatten()
            .filter { it.isNotBlank() }

    private fun parseHello(body: String, secure: Boolean): HelloResult {
        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            return HelloResult.NotLanRemote
        }
        if (json.optString("service") != "lanremote") return HelloResult.NotLanRemote
        if (json.has("https") && json.optBoolean("https") != secure) return HelloResult.NotLanRemote

        val lan = ArrayList<LanInterface>()
        val array = json.optJSONArray("lan")
        if (array != null) {
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i) ?: continue
                val mac = MacAddress.normalize(entry.optStringOrNull("mac")) ?: continue
                lan += LanInterface(
                    mac = mac,
                    ip = entry.optStringOrNull("ip"),
                    broadcast = entry.optStringOrNull("broadcast"),
                    subnet = entry.optStringOrNull("subnet"),
                )
            }
        }
        return HelloResult.Ok(
            HelloInfo(
                name = json.optString("name").trim(),
                version = json.optStringOrNull("version"),
                platform = json.optStringOrNull("platform"),
                deviceType = json.optStringOrNull("deviceType"),
                passwordRequired = json.optBoolean("passwordRequired", false),
                passwordSet = json.optBoolean("passwordSet", true),
                authenticated = json.optBoolean("authenticated", false),
                lan = lan,
                meshPassword = json.optBoolean("meshPassword"),
                deviceTrust = json.optBoolean("deviceTrust"),
            ), secure,
        )
    }

    private fun InputStream.readLimited(): String = use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (out.size() < MAX_BODY_BYTES) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        out.toString(Charsets.UTF_8.name())
    }
}
