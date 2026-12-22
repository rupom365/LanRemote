package dev.rupom.lanremote.host

import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/** Settings of this phone as a host. Passwords and device keys are stored only as [HostAuth.Verifier]. */
internal class HostConfig private constructor(private val context: Context) {
    /** [secure] when its key was handed out over HTTPS. Without that, somebody on the network may have seen the page that keeps it. */
    class Device(val id: String, val name: String, val since: Long, val verifier: HostAuth.Verifier, val secure: Boolean)

    private val prefs = context.getSharedPreferences("phone_host", Context.MODE_PRIVATE)
    private fun flag(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) = flag("enabled", v)
    var allowControl: Boolean
        get() = prefs.getBoolean("control", true)
        set(v) = flag("control", v)
    /** The screen does not turn off by itself while a computer is connected. */
    var stayAwake: Boolean
        get() = prefs.getBoolean("awake", true)
        set(v) = flag("awake", v)
    var startOnBoot: Boolean
        get() = prefs.getBoolean("boot", true)
        set(v) = flag("boot", v)
    /** Reachable on the local network: Wi-Fi, Ethernet, the phone's own hotspot and USB tethering. */
    var lan: Boolean
        get() = prefs.getBoolean("lan", true)
        set(v) = flag("lan", v)
    /** Reachable through the owner's Cloudflare Mesh as well. Off until the owner wants it. */
    var mesh: Boolean
        get() = prefs.getBoolean("mesh", false)
        set(v) = flag("mesh", v)
    /** Like the Windows host, each kind of address speaks either HTTP or HTTPS. */
    var lanHttps: Boolean
        get() = prefs.getBoolean("https", false)
        set(v) = flag("https", v)
    var meshHttps: Boolean
        get() = prefs.getBoolean("mesh_https", false)
        set(v) = flag("mesh_https", v)
    /** The public certificate that signs this phone's server certificates, as Base64. */
    var authority: String?
        get() = prefs.getString("authority", null)
        set(v) = prefs.edit().putString("authority", v).apply()
    /** Android accepted this app's ADB key with "Always allow". */
    var adbTrusted: Boolean
        get() = prefs.getBoolean("adb", false)
        set(v) = flag("adb", v)
    /** Android's own value for how long debugging approvals last, kept to put it back. Negative when unchanged. */
    var approvalTime: Long
        get() = prefs.getLong("approvals", -1)
        set(v) = prefs.edit().putLong("approvals", v).apply()
    /** This app switched Wireless debugging on and still has to switch it off, even if it was killed meanwhile. */
    var wirelessOn: Boolean
        get() = prefs.getBoolean("wireless", false)
        set(v) { prefs.edit().putBoolean("wireless", v).commit() }

    val port: Int get() = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("port", 7575)
    val name: String get() = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        ?.trim()?.takeIf { it.isNotEmpty() }?.take(60) ?: Build.MODEL

    @get:Synchronized val password: HostAuth.Verifier? get() = prefs.getString("password", null)?.let { read(JSONObject(it)) }
    /** Also signs out every remembered computer, like a new password on the Windows host. */
    @Synchronized fun setPassword(value: String) {
        prefs.edit().putString("password", write(HostAuth.forPassword(value)).toString()).remove("devices").apply()
    }

    @get:Synchronized val devices: List<Device> get() {
        val all = JSONArray(prefs.getString("devices", "[]"))
        return List(all.length()) { i ->
            val d = all.getJSONObject(i)
            Device(d.getString("id"), d.getString("name"), d.getLong("since"), read(d), d.optBoolean("secure"))
        }
    }
    /** Returns the new computer's id and key. This is the only time the key exists on the phone. */
    @Synchronized fun remember(name: String, secure: Boolean): Pair<String, String> {
        val id = HostAuth.random(8)
        val secret = HostAuth.random(32)
        save(devices.takeLast(31) + Device(id, name, System.currentTimeMillis(), HostAuth.forSecret(secret), secure))
        return id to secret
    }
    @Synchronized fun forget(id: String) = save(devices.filter { it.id != id })
    private fun save(devices: List<Device>) {
        val all = JSONArray()
        for (d in devices) all.put(write(d.verifier).put("id", d.id).put("name", d.name).put("since", d.since).put("secure", d.secure))
        prefs.edit().putString("devices", all.toString()).apply()
    }

    private fun write(v: HostAuth.Verifier) =
        JSONObject().put("salt", v.salt).put("iterations", v.iterations).put("stored", v.stored).put("server", v.server)
    private fun read(o: JSONObject) =
        HostAuth.Verifier(o.getString("salt"), o.getInt("iterations"), o.getString("stored"), o.getString("server"))

    /** Who can reach the phone while hosting is on, for the hosting page and the notification. */
    enum class Reach {
        NOBODY, NETWORK, MESH, WAITING_FOR_NETWORK, WAITING_FOR_MESH;
        companion object {
            /** [lan] and [mesh] are the switches. [onNetwork] and [onMesh] say whether such an address is served right now. */
            fun of(lan: Boolean, mesh: Boolean, onNetwork: Boolean, onMesh: Boolean) = when {
                !lan && !mesh -> NOBODY
                lan && onNetwork -> NETWORK
                mesh && onMesh -> MESH
                lan -> WAITING_FOR_NETWORK
                else -> WAITING_FOR_MESH
            }
        }
    }

    companion object {
        const val MIN_PASSWORD = 8
        /** Somebody who records a sign-in can try passwords against it, and digits alone run out in seconds. */
        fun tooWeak(password: String) = password.length < MIN_PASSWORD || password.all(Char::isDigit)
        @Volatile private var instance: HostConfig? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: HostConfig(context.applicationContext).also { instance = it }
        }
    }
}
