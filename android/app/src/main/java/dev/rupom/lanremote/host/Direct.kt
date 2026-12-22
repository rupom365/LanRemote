package dev.rupom.lanremote.host

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import dev.rupom.lanremote.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The app's end of direct control. See [Pilot] for the helper. */
internal object Direct {
    enum class State { OFF, /** Shows the screen, but this phone blocks injected input. */ VIEW, READY }
    private const val TAG = "DirectControl"
    val state = MutableStateFlow(State.OFF)
    @Volatile var pilot: IPilot? = null
        private set
    val injects get() = state.value == State.READY
    private val starting = Mutex()
    /** Asks the service to look for the helper again now instead of at the end of its pause. */
    val retry = Channel<Unit>(Channel.CONFLATED)

    /** Called on a binder thread while the helper waits for the answer. */
    fun attach(context: Context, binder: IBinder) {
        val next = IPilot.Stub.asInterface(binder)
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        if (next.version() != installed) {
            Log.i(TAG, "Replacing the helper of the previous version")
            return next.replace()
        }
        if (pilot?.asBinder()?.let { it !== binder && it.pingBinder() } == true) {
            Log.i(TAG, "One helper is enough")
            refresh()
            return next.quit()
        }
        binder.linkToDeath({
            synchronized(this) {
                if (pilot?.asBinder() !== binder) return@synchronized
                Log.w(TAG, "The helper stopped")
                pilot = null
                state.value = State.OFF
                retry.trySend(Unit)
            }
        }, 0)
        synchronized(this) {
            pilot = next
            state.value = if (next.canInject()) State.READY else State.VIEW
        }
        Log.i(TAG, "Attached: ${state.value}")
    }

    /** The owner may have allowed input in Developer options since the helper started. */
    fun refresh() = synchronized(this) {
        pilot?.let { p -> runCatching { state.value = if (p.canInject()) State.READY else State.VIEW } }
        Unit
    }

    /** What phone-setup.ps1 runs from the computer, and this app runs through [Adb]. */
    fun command(context: Context) =
        "CLASSPATH='${context.applicationInfo.sourceDir}' nohup setsid app_process / ${Pilot::class.java.name} </dev/null >/dev/null 2>&1 & sleep 1"

    /** True once this app may switch on Wireless debugging and Android has accepted its ADB key. */
    fun canStartItself(context: Context) = Build.VERSION.SDK_INT >= 30 && HostConfig.get(context).adbTrusted &&
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * Starts the helper through the phone's own ADB service, so nothing has to be plugged in after a
     * restart. Wireless debugging is on only for the few seconds this takes.
     */
    suspend fun start(context: Context): Boolean = starting.withLock {
        if (pilot != null) return true
        // Until the key is accepted, every attempt would put a question on the phone.
        if (!HostConfig.get(context).adbTrusted) return false
        withContext(Dispatchers.IO) {
            if (runCatching { launch(context, LOCAL_PORT, 1500, tls = false) }.isSuccess && attached()) return@withContext true
            canStartItself(context) && wirelessly(context, 12_000) { launch(context, it, 5000, tls = true) } && attached()
        }
    }
    /** Switches Wireless debugging on for as long as [use] takes. */
    private suspend fun wirelessly(context: Context, patience: Long, use: (port: Int) -> Unit): Boolean {
        val resolver = context.contentResolver
        val config = HostConfig.get(context)
        val ours = config.wirelessOn || Settings.Global.getInt(resolver, WIRELESS, 0) == 0
        var port: Int? = null
        return try {
            // Without USB debugging, switching Wireless debugging off again would stop ADB and the helper with it.
            if (ours && !debugging(context)) {
                Log.w(TAG, "USB debugging is off")
                return false
            }
            if (ours) config.wirelessOn = true
            Settings.Global.putInt(resolver, WIRELESS, 1)
            port = withTimeoutOrNull(patience) { findWirelessPort(context) }
            if (port == null) Log.w(TAG, "Wireless debugging is not available on this network")
            port?.let(use) != null
        } catch (e: Exception) {
            Log.w(TAG, "Wireless debugging failed", e)
            false
        } finally {
            // Without a port the owner may still answer Android's question later, which switches it on again.
            if (ours) runCatching { Settings.Global.putInt(resolver, WIRELESS, 0); config.wirelessOn = port == null }
        }
    }
    fun debugging(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) != 0

    private suspend fun attached() = withTimeoutOrNull(8000) { state.first { it != State.OFF } } != null

    /**
     * Waits for the owner to answer Android's two questions with "Always allow": debugging by this app,
     * and Wireless debugging on this network. Later starts then need nobody. Needs `adb tcpip 5555`.
     */
    suspend fun authorize(context: Context): Boolean = starting.withLock {
        withContext(Dispatchers.IO) {
            val known = runCatching { Adb.connect(LOCAL_PORT, 60_000, tls = false).use { it.shell("id") } }
                .onFailure { Log.w(TAG, "The ADB key was not accepted", it) }.isSuccess
            val ready = known && wirelessly(context, 60_000) { port -> Adb.connect(port, 5000, tls = true).use { it.shell("id") } }
            HostConfig.get(context).adbTrusted = ready
            if (ready) { keepApproval(context); retry.trySend(Unit) }
            ready
        }
    }
    /**
     * Android forgets debugging approvals after seven days without a USB connection, which would quietly end the
     * self-start. The setup dialog tells the owner that this changes it for every approved computer.
     */
    private fun keepApproval(context: Context) {
        val resolver = context.contentResolver
        val config = HostConfig.get(context)
        if (config.approvalTime < 0) config.approvalTime = Settings.Global.getLong(resolver, APPROVAL_TIME, 604_800_000)
        runCatching { Settings.Global.putLong(resolver, APPROVAL_TIME, 0) }.onFailure { Log.w(TAG, "Approvals still expire", it) }
    }
    /** Undoes [authorize], except for the approved key, which only Developer options can remove. */
    fun stopStartingItself(context: Context) {
        val config = HostConfig.get(context)
        config.adbTrusted = false
        if (config.approvalTime >= 0) runCatching { Settings.Global.putLong(context.contentResolver, APPROVAL_TIME, config.approvalTime); config.approvalTime = -1 }
    }

    private fun launch(context: Context, port: Int, patience: Int, tls: Boolean) = Adb.connect(port, patience, tls).use {
        val output = it.shell(command(context)).trim()
        if (output.isNotEmpty()) Log.w(TAG, "The helper said: $output")
    }

    /** Android announces the port of Wireless debugging over mDNS. It changes each time. */
    private suspend fun findWirelessPort(context: Context): Int? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val found = CompletableDeferred<Int>()
        // Other devices announce themselves too, and older versions of Android look up only one at a time.
        val waiting = ArrayDeque<NsdServiceInfo>()
        var busy = false
        val later = Handler(Looper.getMainLooper())
        fun next() {
            val info = synchronized(waiting) {
                if (busy || found.isCompleted) return
                waiting.removeFirstOrNull()?.also { busy = true }
            } ?: return
            @Suppress("DEPRECATION") nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                    val again = code == NsdManager.FAILURE_ALREADY_ACTIVE
                    synchronized(waiting) { busy = false; if (again) waiting.addLast(info) }
                    later.postDelayed(::next, if (again) 200 else 0)
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    synchronized(waiting) { busy = false }
                    val host = info.host
                    if (host != null && java.net.NetworkInterface.getByInetAddress(host) != null) found.complete(info.port) else next()
                }
            })
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { synchronized(waiting) { waiting.addLast(info) }; next() }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        }
        nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        try { return found.await() } finally { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    private const val LOCAL_PORT = 5555
    private const val WIRELESS = "adb_wifi_enabled"
    private const val APPROVAL_TIME = "adb_allowed_connection_time"

    class Screen(private val pilot: IPilot) : ScreenEncoder.Screen {
        override fun show(surface: Surface, width: Int, height: Int, density: Int) =
            check(pilot.show(surface, width, height)) { "The helper could not mirror the display" }
        override fun hide() = pilot.hide()
    }
}

/** Where the helper leaves its binder. Only the shell user may call it. */
class PilotProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val caller = Binder.getCallingUid()
        if (caller != Process.SHELL_UID && caller != 0) throw SecurityException("Not allowed")
        val context = context?.applicationContext ?: return null
        val binder = extras?.getBinder("pilot") ?: return null
        val identity = Binder.clearCallingIdentity()
        try { Direct.attach(context, binder) } finally { Binder.restoreCallingIdentity(identity) }
        return Bundle().apply { putBinder("app", life) }
    }
    override fun onCreate() = true
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun getType(u: Uri) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    private companion object { val life = Binder() }
}

/** Builds Android's multi-touch events from single finger changes. Not thread safe. */
internal class Fingers(private val send: (action: Int, ids: IntArray, x: FloatArray, y: FloatArray) -> Unit) {
    private class Finger(val id: Int, var x: Float, var y: Float)
    private val down = ArrayList<Finger>()

    fun down(id: Int, x: Float, y: Float) {
        if (down.any { it.id == id } || down.size >= 10) return
        down.add(Finger(id, x, y))
        emit(if (down.size == 1) 0 else 5 or ((down.size - 1) shl 8))
    }
    fun move(id: Int, x: Float, y: Float) {
        val finger = down.find { it.id == id } ?: return
        if (finger.x == x && finger.y == y) return
        finger.x = x; finger.y = y
        emit(2)
    }
    fun up(id: Int, x: Float, y: Float) {
        val index = down.indexOfFirst { it.id == id }
        if (index < 0) return
        down[index].x = x; down[index].y = y
        emit(if (down.size == 1) 1 else 6 or (index shl 8))
        down.removeAt(index)
    }
    fun release() { while (down.isNotEmpty()) down.last().let { up(it.id, it.x, it.y) } }
    private fun emit(action: Int) =
        send(action, IntArray(down.size) { down[it].id }, FloatArray(down.size) { down[it].x }, FloatArray(down.size) { down[it].y })
}
