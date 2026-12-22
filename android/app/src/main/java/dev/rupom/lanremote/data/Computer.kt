package dev.rupom.lanremote.data

import dev.rupom.lanremote.net.Endpoint
import dev.rupom.lanremote.net.isMesh
import org.json.JSONArray
import org.json.JSONObject

/** A network adapter of the PC that can be targeted with a Wake-on-LAN magic packet. */
data class WakeTarget(
    val mac: String,
    val broadcast: String?,
)

/** A saved LanRemote host. */
data class Computer(
    val id: String,
    val name: String,
    /** True when the user typed the name; the host-reported name then never overwrites it. */
    val customName: Boolean,
    val host: String,
    val port: Int,
    val passwordRequired: Boolean,
    /** "desktop" or "laptop" as reported by the host, or null if unknown. */
    val deviceType: String?,
    /** Epoch millis of the last successful connection, or 0 if never connected. */
    val lastConnected: Long,
    /** Wake-on-LAN targets learned from the host; the first entry is the primary adapter. */
    val wakeTargets: List<WakeTarget>,
    val mesh: Endpoint? = null,
    val https: Boolean = false,
    // port and mesh.port are resolved for networking. Only manual overrides are persisted.
    val customPort: Int? = port.takeUnless { it == DEFAULT_PORT },
    val customMeshPort: Int? = mesh?.port?.takeUnless { it == DEFAULT_PORT },
    val wakeIp: String? = null,
    val wakePort: Int? = null,
    val wakeMac: String? = null,
) {
    val endpoint: Endpoint get() = Endpoint(host, port, https)
    /** Change one route, including both fields for a Mesh-only PC. */
    fun withHttpsFor(address: Endpoint, secure: Boolean = true): Computer = copy(
        https = if (endpoint == address) secure else https,
        mesh = mesh?.let { if (it == address) it.copy(https = secure) else it }
    )

    fun resolvePorts(defaultPort: Int): Computer {
        val primary = customPort ?: defaultPort
        return copy(port = primary, mesh = mesh?.copy(port = if (endpoint.isMesh()) primary else customMeshPort ?: defaultPort))
    }

    val hasWakeIp: Boolean get() = !wakeIp.isNullOrBlank()
    val effectiveWakeTargets: List<WakeTarget> get() =
        wakeMac?.let { listOf(WakeTarget(it, null)) } ?: wakeTargets
    val canWake: Boolean get() = effectiveWakeTargets.isNotEmpty()
    val primaryMac: String? get() = wakeTargets.firstOrNull()?.mac
    val isLaptop: Boolean get() = deviceType.equals("laptop", ignoreCase = true)
    /** Another phone that LanRemote controls, not a computer. */
    val isPhone: Boolean get() = deviceType.equals("phone", ignoreCase = true)

    /** Name to show in the UI; falls back to the address when no name is known. */
    val displayName: String get() = name.ifBlank { host }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("customName", customName)
        put("host", host)
        put("portMode", "optional")
        mesh?.let {
            put("meshHost", it.host)
            put("meshHttps", it.https)
            customMeshPort?.let { value -> put("meshPort", value) }
        }
        wakeIp?.let { put("wakeIp", it) }
        wakePort?.let { put("wakePort", it) }
        wakeMac?.let { put("wakeMac", it) }
        put("https", https)
        customPort?.let { put("port", it) }
        put("passwordRequired", passwordRequired)
        put("deviceType", deviceType ?: JSONObject.NULL)
        put("lastConnected", lastConnected)
        // "mac"/"broadcast" mirror the primary wake target for readability of the stored record.
        put("mac", wakeTargets.firstOrNull()?.mac ?: JSONObject.NULL)
        put("broadcast", wakeTargets.firstOrNull()?.broadcast ?: JSONObject.NULL)
        put("wake", JSONArray().apply {
            wakeTargets.forEach { target ->
                put(JSONObject().apply {
                    put("mac", target.mac)
                    put("broadcast", target.broadcast ?: JSONObject.NULL)
                })
            }
        })
    }

    companion object {
        const val DEFAULT_PORT = 7575

        fun fromJson(json: JSONObject, defaultPort: Int = DEFAULT_PORT): Computer? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val host = json.optString("host").takeIf { it.isNotBlank() } ?: return null
            // Older versions always wrote the resolved port, even for untouched fields.
            val legacy = json.optString("portMode") != "optional"
            fun override(value: Int): Int? = value.takeIf {
                it in 1..65535 && !(legacy && (it == DEFAULT_PORT || it == defaultPort))
            }
            val custom = override(json.optInt("port", 0))
            val port = custom ?: defaultPort
            val oldMesh = if (legacy) Endpoint.parse(json.optString("mesh"), port) else null
            val remotePort = override(oldMesh?.port ?: json.optInt("meshPort", 0))
            val remoteHost = oldMesh?.host ?: json.optStringOrNull("meshHost")
            val remote = remoteHost?.let {
                Endpoint(it, if (it == host) port else remotePort ?: defaultPort,
                    oldMesh?.https ?: json.optBoolean("meshHttps"))
            }?.takeIf { it.isMesh() }

            val targets = ArrayList<WakeTarget>()
            val wake = json.optJSONArray("wake")
            if (wake != null) {
                for (i in 0 until wake.length()) {
                    val entry = wake.optJSONObject(i) ?: continue
                    val mac = MacAddress.normalize(entry.optStringOrNull("mac")) ?: continue
                    targets += WakeTarget(mac, entry.optStringOrNull("broadcast"))
                }
            }
            if (targets.isEmpty()) {
                MacAddress.normalize(json.optStringOrNull("mac"))?.let { mac ->
                    targets += WakeTarget(mac, json.optStringOrNull("broadcast"))
                }
            }

            return Computer(
                id = id,
                name = json.optString("name"),
                customName = json.optBoolean("customName", false),
                host = host,
                port = port,
                passwordRequired = json.optBoolean("passwordRequired", false),
                deviceType = json.optStringOrNull("deviceType"),
                lastConnected = json.optLong("lastConnected", 0L),
                wakeTargets = targets,
                https = json.optBoolean("https"),
                mesh = remote,
                customPort = custom,
                customMeshPort = remotePort?.takeUnless { remoteHost == host },
                wakeIp = json.optStringOrNull("wakeIp"),
                wakePort = json.optInt("wakePort", 0).takeIf { it in 1..65535 },
                wakeMac = MacAddress.normalize(json.optStringOrNull("wakeMac")),
            )
        }
    }
}

/** `optString` that maps JSON null / missing / blank to a Kotlin null. */
fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).takeIf { it.isNotBlank() }
}

object MacAddress {
    private val HEX_ONLY = Regex("^[0-9A-Fa-f]{12}$")

    /** Returns the MAC as `AA:BB:CC:DD:EE:FF`, or null if [raw] is not a valid 48-bit MAC. */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        val hex = raw.trim().replace(":", "").replace("-", "").replace(".", "")
        if (!HEX_ONLY.matches(hex)) return null
        return hex.uppercase().chunked(2).joinToString(":")
    }

    fun toBytes(mac: String): ByteArray? {
        val normalized = normalize(mac) ?: return null
        return normalized.split(":").map { it.toInt(16).toByte() }.toByteArray()
    }
}
