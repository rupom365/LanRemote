package dev.rupom.lanremote.net

import android.net.Uri

/** Address of a LanRemote host on the local network. */
data class Endpoint(val host: String, val port: Int, val https: Boolean = false) {
    private val scheme get() = if (https) "https" else "http"
    private val defaultPort get() = if (https) 443 else 80

    /** Host as it must appear inside a URL (IPv6 literals are bracketed). */
    private val urlHost: String
        get() = if (':' in host && !host.startsWith("[")) "[$host]" else host

    /**
     * The exact `Host` header value HTTP clients send for this endpoint: the port is
     * omitted only when it is the scheme default.
     */
    val hostHeader: String get() = if (port == defaultPort) urlHost else "$urlHost:$port"

    /** Value for the `Origin` header: must equal the scheme and Host header for /api/auth. */
    val origin: String get() = "$scheme://$hostHeader"

    val baseUrl: String get() = "$scheme://$urlHost:$port"

    /** `host:port` for display. */
    val display: String get() = if (https) baseUrl else "$urlHost:$port"

    fun url(path: String): String = baseUrl + path

    /** True if [uri] points at this endpoint (same scheme, host and port). */
    fun matches(uri: Uri): Boolean {
        if (!uri.scheme.equals(scheme, ignoreCase = true)) return false
        val uriHost = uri.host?.trim('[', ']') ?: return false
        val uriPort = if (uri.port == -1) defaultPort else uri.port
        return uriPort == port && uriHost.equals(host.trim('[', ']'), ignoreCase = true)
    }

    companion object {
        private val HOST_NAME = Regex("^[a-z0-9]([a-z0-9._-]*[a-z0-9])?\\.?$")
        private val IPV6 = Regex("^[0-9a-f:.]+(%[a-z0-9._-]+)?$")

        /**
         * Parses what a user typed into the address field. Accepts `192.168.1.10`,
         * `my-pc.local`, `192.168.1.10:7575`, `http://192.168.1.10:7575/` and bracketed
         * IPv6 literals. The host is lower-cased. Returns null if the input is not
         * syntactically valid.
         *
         * @param fallbackPort the port to use when the input does not contain one.
         */
        fun parse(input: String, fallbackPort: Int): Endpoint? {
            var text = input.trim().lowercase()
            val https = text.startsWith("https://")
            if (!https && "://" in text && !text.startsWith("http://")) return null
            text = text.substringAfter("://")
            text = text.substringBefore('/').substringBefore('?').substringBefore('#')
            if (text.isEmpty()) return null

            var host = text
            var port = fallbackPort
            if (text.startsWith("[")) {
                val end = text.indexOf(']')
                if (end < 0) return null
                host = text.substring(1, end)
                val rest = text.substring(end + 1)
                if (rest.startsWith(":")) {
                    port = rest.substring(1).toIntOrNull() ?: return null
                } else if (rest.isNotEmpty()) {
                    return null
                }
            } else if (text.count { it == ':' } == 1) {
                host = text.substringBefore(':')
                port = text.substringAfter(':').toIntOrNull() ?: return null
            }

            if (port !in 1..65535) return null
            val valid = if (':' in host) IPV6.matches(host) else HOST_NAME.matches(host)
            if (!valid) return null
            return Endpoint(host, port, https)
        }
    }
}

fun isLanPort(port: Int) = port in 1024..65535 && port != 17591 && port != 47575

fun Endpoint.isLocal(): Boolean {
    if (!isLanPort(port)) return false
    val parts = host.split('.').map {
        val n = it.toIntOrNull() ?: return false
        if (n !in 0..255 || n.toString() != it) return false
        n
    }
    if (parts.size != 4) return false
    return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168) || (parts[0] == 169 && parts[1] == 254)
}

// Cloudflare's default device pool. This is a routing hint, never a credential.
fun Endpoint.isMesh(): Boolean {
    if (!isLanPort(port)) return false
    val octets = host.split('.')
    if (octets.size != 4 || octets[0] != "100") return false
    return octets.all {
        val value = it.toIntOrNull() ?: return false
        value in 0..255 && it == value.toString()
    } && octets[1].toInt() in 96..111
}
