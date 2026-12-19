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
) {
    val endpoint: Endpoint get() = Endpoint(host, port, https)
    val canWake: Boolean get() = wakeTargets.isNotEmpty()
    val primaryMac: String? get() = wakeTargets.firstOrNull()?.mac
    val isLaptop: Boolean get() = deviceType.equals("laptop", ignoreCase = true)

    /** Name to show in the UI; falls back to the address when no name is known. */
    val displayName: String get() = name.ifBlank { host }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("customName", customName)
        put("host", host)
        mesh?.let { put("mesh", it.display) }
        put("https", https)
        put("port", port)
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

        fun fromJson(json: JSONObject): Computer? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val host = json.optString("host").takeIf { it.isNotBlank() } ?: return null
            val port = json.optInt("port", DEFAULT_PORT).takeIf { it in 1..65535 } ?: return null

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
                mesh = Endpoint.parse(json.optString("mesh"), port)?.takeIf { it.isMesh() },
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
